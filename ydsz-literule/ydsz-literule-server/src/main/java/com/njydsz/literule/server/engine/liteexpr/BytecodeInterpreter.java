package com.njydsz.literule.server.engine.liteexpr;

import java.lang.reflect.Field;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.Map;

import lombok.extern.slf4j.Slf4j;

import com.njydsz.common.exception.custom.SysException;
import com.njydsz.common.locales.util.I18n;

/**
 * LiteExpr 字节码解释器 — 栈式虚拟机执行引擎
 *
 * <p>执行 {@link BytecodeCompiler} 输出的字节码程序。核心特性：
 *
 * <ul>
 *   <li>纯栈式架构：操作数栈 + 指令指针，实现简单高效
 *   <li>类型自动转换：int/long + BigDecimal → BigDecimal（与 {@link TreeInterpreter} 行为一致）
 *   <li>空值安全：null.x 返回 null，null == x 返回布尔值
 *   <li>函数调用委托：通过 {@link FunctionRegistry} 执行内置/自定义函数
 *   <li>安全限制：节点访问预算 + 递归深度，防止病态表达式耗尽 CPU/栈
 * </ul>
 *
 * @since 26.10.01
 * @author ydsz-team
 */
@Slf4j
public class BytecodeInterpreter {

  /** 默认单次求值节点访问预算 */
  private static final long DEFAULT_MAX_STEPS = 1_000_000L;

  /** 默认墙上时钟超时（毫秒），0 表示无限制 */
  private static final long DEFAULT_TIMEOUT_MS = 5_000L;

  /** 墙上时钟超时检查采样间隔 */
  private static final long DEADLINE_CHECK_INTERVAL = 0xFF;

  /** 操作数栈最小初始容量 */
  private static final int MIN_STACK_CAPACITY = 16;

  /** 每毫秒对应的纳秒数 */
  private static final long NANOS_PER_MILLI = 1_000_000L;

  /**
   * P1-P3（26.09.23）：ThreadLocal 复用栈帧，避免每次 execute 都 new Object[]
   *
   * <p>栈按需扩容，最大容量不设上界但受 maxSteps 限制栈深度。在多线程场景下每个线程独立持有自己的栈副本。
   */
  // CHECKSTYLE.OFF: RegexpSinglelineJava - 该 ThreadLocal 已在 execute() 的 finally 块中 remove()，
  // 正则仅匹配字段声明行，无法识别跨方法清理，故按规范 15.1 节本意豁免
  private static final ThreadLocal<Object[]> STACK_HOLDER = new ThreadLocal<>();

  private final FunctionRegistry functionRegistry;
  private final long maxSteps;
  private final long timeoutMs;

  /**
   * 创建字节码解释器
   *
   * @param functionRegistry 函数注册表
   */
  public BytecodeInterpreter(FunctionRegistry functionRegistry) {
    this(functionRegistry, DEFAULT_MAX_STEPS, DEFAULT_TIMEOUT_MS);
  }

  /**
   * 创建字节码解释器（带预算限制）
   *
   * @param functionRegistry 函数注册表
   * @param maxSteps 单次求值节点访问预算
   */
  public BytecodeInterpreter(FunctionRegistry functionRegistry, long maxSteps) {
    this(functionRegistry, maxSteps, DEFAULT_TIMEOUT_MS);
  }

  /**
   * 创建字节码解释器（带预算限制和超时）
   *
   * <p>P0-F2（26.09.23）：增加 wall-clock timeout 参数，避免病态表达式通过高步数消耗 CPU 而不被中断。
   *
   * @param functionRegistry 函数注册表
   * @param maxSteps 单次求值节点访问预算
   * @param timeoutMs 墙上时钟超时（毫秒），&le; 0 表示无限制
   * @since 26.09.23
   */
  public BytecodeInterpreter(FunctionRegistry functionRegistry, long maxSteps, long timeoutMs) {
    this.functionRegistry = functionRegistry;
    this.maxSteps = maxSteps;
    this.timeoutMs = timeoutMs;
  }

  /**
   * 执行字节码程序（P0-F2：增加 wall-clock timeout 检查）
   *
   * @param program 编译后的字节码程序
   * @param variables 变量上下文（facts）
   * @return 执行结果
   * @since 26.10.01（26.09.23 增加超时检查）
   */
  public Object execute(CompiledProgram program, Map<String, Object> variables) {
    byte[] code = program.getBytecode();
    List<Object> constants = program.getConstantPool();
    int ip = 0; // 指令指针
    int stepCount = 0;

    // P0-F2：计算墙上时钟截止时间（与 TreeInterpreter 行为一致）
    long deadlineNanos = timeoutMs > 0 ? System.nanoTime() + timeoutMs * NANOS_PER_MILLI : 0L;

    // 操作数栈（使用数组 + 栈指针实现，避免 ArrayList 扩容开销）
    // P1-P3：从 ThreadLocal 获取栈帧（按需创建/扩容），减少 GC 压力
    Object[] stack = acquireStack(constants);
    int sp = 0; // 栈指针

    try {
      return executeBytecode(program, code, constants, stack, variables, deadlineNanos);
    } finally {
      // ThreadLocal 必须清理：规则引擎运行在线程池中，线程复用会导致栈数组常驻内存
      STACK_HOLDER.remove();
    }
  }

  /**
   * 执行字节码主循环。
   *
   * <p>从 {@link #execute} 中抽出，使栈帧的获取与释放（ThreadLocal 清理）形成明确的作用域，
   * 避免异常路径绕过 {@code STACK_HOLDER.remove()}。
   *
   * @param program 编译后的字节码程序
   * @param code 字节码指令序列
   * @param constants 常量池
   * @param stack 操作数栈
   * @param variables 变量表
   * @param deadlineNanos 墙上时钟截止时间（0 表示不限时）
   * @return 表达式求值结果
   */
  private Object executeBytecode(
      CompiledProgram program,
      byte[] code,
      List<Object> constants,
      Object[] stack,
      Map<String, Object> variables,
      long deadlineNanos) {
    int ip = 0; // 指令指针
    int stepCount = 0;
    int sp = 0; // 栈指针

    while (ip < code.length) {
      // 安全检查：节点访问预算
      if (++stepCount > maxSteps) {
        throw new LiteExprException(
            "表达式执行超出节点预算限制（" + maxSteps + " 步）: " + program.getSourceExpression(),
            0, 0);
      }

      // P0-F2：wall-clock 超时检查（采样：每 256 步检查一次，减少 System.nanoTime() 开销）
      if (deadlineNanos > 0 && (stepCount & DEADLINE_CHECK_INTERVAL) == 0
          && System.nanoTime() > deadlineNanos) {
        throw new LiteExprException(
            "表达式执行超时（" + timeoutMs + "ms）: " + program.getSourceExpression(), 0, 0);
      }

      int opcodeByte = code[ip++] & BytecodeCompiler.BYTE_MASK;
      BytecodeOpcode opcode;
      try {
        opcode = BytecodeOpcode.fromCode(opcodeByte);
      } catch (IllegalArgumentException e) {
        throw new LiteExprException(
            "未知字节码操作码: 0x" + Integer.toHexString(opcodeByte), 0, 0);
      }
      switch (opcode) {
        case LOAD_NULL -> push(stack, sp++, null);
        case LOAD_CONST -> {
          int constIdx = readU16(code, ip);
          ip += 2;
          push(stack, sp++, constants.get(constIdx));
        }
        case LOAD_VAR -> {
          int nameIdx = readU16(code, ip);
          ip += 2;
          Object varNameObj = constants.get(nameIdx);
          String varName = (String) varNameObj;
          push(stack, sp++, variables.get(varName));
        }
        case ADD -> {
          Object b = pop(stack, --sp);
          Object a = pop(stack, --sp);
          push(stack, sp++, add(a, b));
        }
        case SUB -> {
          Object b = pop(stack, --sp);
          Object a = pop(stack, --sp);
          push(stack, sp++, subtract(a, b));
        }
        case MUL -> {
          Object b = pop(stack, --sp);
          Object a = pop(stack, --sp);
          push(stack, sp++, multiply(a, b));
        }
        case DIV -> {
          Object b = pop(stack, --sp);
          Object a = pop(stack, --sp);
          push(stack, sp++, divide(a, b));
        }
        case MOD -> {
          Object b = pop(stack, --sp);
          Object a = pop(stack, --sp);
          push(stack, sp++, modulo(a, b));
        }
        case NEG -> {
          Object a = pop(stack, --sp);
          push(stack, sp++, negate(a));
        }
        case DUP -> { // 栈顶复制，用于短路求值保留操作数结果；直接读取数组以保留原槽位值
          Object top = stack[sp - 1];
          push(stack, sp++, top);
        }
        case POP -> // 弹出并丢弃栈顶值，用于短路求值的栈平衡
            pop(stack, --sp);
        case CMP_GT -> {
          Object b = pop(stack, --sp);
          Object a = pop(stack, --sp);
          push(stack, sp++, compare(a, b) > 0);
        }
        case CMP_GE -> {
          Object b = pop(stack, --sp);
          Object a = pop(stack, --sp);
          push(stack, sp++, compare(a, b) >= 0);
        }
        case CMP_LT -> {
          Object b = pop(stack, --sp);
          Object a = pop(stack, --sp);
          push(stack, sp++, compare(a, b) < 0);
        }
        case CMP_LE -> {
          Object b = pop(stack, --sp);
          Object a = pop(stack, --sp);
          push(stack, sp++, compare(a, b) <= 0);
        }
        case CMP_EQ -> {
          Object b = pop(stack, --sp);
          Object a = pop(stack, --sp);
          push(stack, sp++, isEqual(a, b));
        }
        case CMP_NE -> {
          Object b = pop(stack, --sp);
          Object a = pop(stack, --sp);
          push(stack, sp++, !isEqual(a, b));
        }
        case JUMP -> {
          int offset = readU16(code, ip);
          ip += 2;
          ip += offset;
        }
        case JUMP_IF_FALSE -> {
          int offset = readU16(code, ip);
          ip += 2;
          Object cond = pop(stack, --sp);
          if (!isTruthy(cond)) {
            ip += offset;
          }
        }
        case JUMP_IF_TRUE -> {
          int offset = readU16(code, ip);
          ip += 2;
          Object cond = pop(stack, --sp);
          if (isTruthy(cond)) {
            ip += offset;
          }
        }
        case JUMP_IF_NULL -> {
          int offset = readU16(code, ip);
          ip += 2;
          Object ref = pop(stack, --sp);
          if (ref == null) {
            ip += offset;
          }
        }
        case LOGIC_AND, LOGIC_OR -> // 已通过 JUMP_IF_FALSE/TRUE 实现短路，此处不应到达
            throw new LiteExprException(
                "逻辑运算操作码不应直接执行: 0x" + Integer.toHexString(opcode.code()), 0, 0);
        case LOGIC_NOT -> {
          Object a = pop(stack, --sp);
          push(stack, sp++, !isTruthy(a));
        }
        case CALL_FUNCTION -> {
          int nameIdx = readU16(code, ip);
          ip += 2;
          int argCount = code[ip++] & BytecodeCompiler.BYTE_MASK;
          String funcName = (String) constants.get(nameIdx);
          Object[] args = new Object[argCount];
          for (int i = argCount - 1; i >= 0; i--) {
            args[i] = pop(stack, --sp);
          }
          push(stack, sp++, callFunction(funcName, args));
        }
        case GET_MEMBER -> {
          int nameIdx = readU16(code, ip);
          ip += 2;
          Object obj = pop(stack, --sp);
          String member = (String) constants.get(nameIdx);
          push(stack, sp++, getMember(obj, member));
        }
        case GET_INDEX -> {
          Object key = pop(stack, --sp);
          Object coll = pop(stack, --sp);
          push(stack, sp++, getIndex(coll, key));
        }
        case RETURN -> {
          return pop(stack, --sp);
        }
        default -> throw new LiteExprException(
            "未知字节码操作码: 0x" + Integer.toHexString(opcode.code()), 0, 0);
      }
    }

    // 无 RETURN 指令时返回栈顶（或 null）
    return sp > 0 ? pop(stack, --sp) : null;
  }

  // ===== 栈操作辅助方法 =====

  private void push(Object[] stack, int sp, Object value) {
    // 栈溢出防护：栈容量按常量池大小估算，深度嵌套的表达式可能超出，
    // 缺少防护会抛出 ArrayIndexOutOfBoundsException 而非业务异常。
    if (sp < 0 || sp >= stack.length) {
      throw new LiteExprException(
          "字节码操作数栈溢出（表达式嵌套过深或编译产物异常）", 0, 0);
    }
    stack[sp] = value;
  }

  private Object pop(Object[] stack, int sp) {
    // 栈下溢防护：表达式由租户自定义，字节码可能来自损坏的编译产物，
    // 缺少防护会抛出 ArrayIndexOutOfBoundsException 而非业务异常。
    if (sp < 0 || sp >= stack.length) {
      throw new LiteExprException(
          "字节码栈下溢（操作码与栈状态不匹配，疑似损坏的编译产物）", 0, 0);
    }
    Object value = stack[sp];
    stack[sp] = null; // 帮助 GC
    return value;
  }

  private static int readU16(byte[] code, int offset) {
    return ((code[offset] & BytecodeCompiler.BYTE_MASK) << BytecodeCompiler.BYTE_SHIFT)
        | (code[offset + 1] & BytecodeCompiler.BYTE_MASK);
  }

  /**
   * P1-P3：从 ThreadLocal 获取/创建栈帧
   *
   * <p>如果当前线程的栈为 null 或容量不足，创建新数组；否则复用现有栈。
   *
   * @param constants 常量池（用于估算初始容量）
   * @return 操作数栈数组
   */
  private static Object[] acquireStack(List<Object> constants) {
    int required = Math.max(MIN_STACK_CAPACITY, constants.size() * 2 + MIN_STACK_CAPACITY);
    Object[] stack = STACK_HOLDER.get();
    if (stack == null || stack.length < required) {
      stack = new Object[required];
      STACK_HOLDER.set(stack);
    }
    return stack;
  }

  // ===== 算术运算 =====

  private Object add(Object a, Object b) {
    if (a == null || b == null) {
      return null;
    }
    // 字符串拼接
    if (a instanceof String || b instanceof String) {
      return String.valueOf(a) + b;
    }
    // 智能算术：两个整数返回 Long，否则返回 BigDecimal（与 TreeInterpreter 行为一致）
    if (isIntegerLike(a) && isIntegerLike(b)) {
      return toLong(a) + toLong(b);
    }
    BigDecimal da = toBigDecimal(a);
    BigDecimal db = toBigDecimal(b);
    return da != null && db != null ? da.add(db) : null;
  }

  private Object subtract(Object a, Object b) {
    if (a == null || b == null) {
      return null;
    }
    if (isIntegerLike(a) && isIntegerLike(b)) {
      return toLong(a) - toLong(b);
    }
    BigDecimal da = toBigDecimal(a);
    BigDecimal db = toBigDecimal(b);
    return da != null && db != null ? da.subtract(db) : null;
  }

  private Object multiply(Object a, Object b) {
    if (a == null || b == null) {
      return null;
    }
    if (isIntegerLike(a) && isIntegerLike(b)) {
      return toLong(a) * toLong(b);
    }
    BigDecimal da = toBigDecimal(a);
    BigDecimal db = toBigDecimal(b);
    return da != null && db != null ? da.multiply(db) : null;
  }

  private Object divide(Object a, Object b) {
    if (a == null || b == null) {
      return null;
    }
    // 整数相除且整除时返回 Long
    if (isIntegerLike(a) && isIntegerLike(b)) {
      long la = toLong(a);
      long lb = toLong(b);
      if (lb != 0 && la % lb == 0) {
        return la / lb;
      }
    }
    BigDecimal da = toBigDecimal(a);
    BigDecimal db = toBigDecimal(b);
    if (da == null || db == null) {
      return null;
    }
    BigDecimal result = da.divide(db, 10, RoundingMode.HALF_UP);
    return result.stripTrailingZeros();
  }

  private Object modulo(Object a, Object b) {
    if (a == null || b == null) {
      return null;
    }
    if (isIntegerLike(a) && isIntegerLike(b)) {
      return toLong(a) % toLong(b);
    }
    BigDecimal da = toBigDecimal(a);
    BigDecimal db = toBigDecimal(b);
    return da != null && db != null ? da.remainder(db) : null;
  }

  private Object negate(Object a) {
    if (a == null) {
      return null;
    }
    if (isIntegerLike(a)) {
      return -toLong(a);
    }
    BigDecimal da = toBigDecimal(a);
    return da != null ? da.negate() : null;
  }

  /** 判断是否为整数类型（与 BuiltinFunctions.isIntegerLike 行为一致） */
  private static boolean isIntegerLike(Object v) {
    if (v instanceof Integer || v instanceof Long) {
      return true;
    }
    if (v instanceof BigDecimal bd) {
      return bd.scale() <= 0;
    }
    return false;
  }

  /** 将对象转为 long（支持 Integer/Long/BigDecimal） */
  private static long toLong(Object v) {
    if (v instanceof Number n) {
      return n.longValue();
    }
    if (v instanceof String s) {
      return Long.parseLong(s);
    }
      throw new SysException(I18n.message("literule.engine.cannot_convert_long", new Object[]{v}));
  }

  // ===== 比较运算 =====

  private int compare(Object a, Object b) {
    if (a == null && b == null) {
      return 0;
    }
    if (a == null) {
      return -1;
    }
    if (b == null) {
      return 1;
    }
    // 数值比较（统一转为 BigDecimal，确保整数/浮点/BigDecimal 全类型可比）
    if (a instanceof Number na && b instanceof Number nb) {
      return toBigDecimal(na).compareTo(toBigDecimal(nb));
    }
    // 布尔比较（true > false，符合算术惯例）
    if (a instanceof Boolean ba && b instanceof Boolean bb) {
      return Boolean.compare(ba, bb);
    }
    // 字符串比较
    if (a instanceof String sa && b instanceof String sb) {
      return sa.compareTo(sb);
    }
    // 跨类型回退到字符串字典序（保证全序关系）
    return a.toString().compareTo(b.toString());
  }

  private boolean isEqual(Object a, Object b) {
    if (a == null && b == null) {
      return true;
    }
    if (a == null || b == null) {
      return false;
    }
    if (a instanceof BigDecimal && b instanceof BigDecimal) {
      return ((BigDecimal) a).compareTo((BigDecimal) b) == 0;
    }
    return a.equals(b);
  }

  // ===== 类型判断 =====

  private boolean isTruthy(Object value) {
    if (value == null) {
      return false;
    }
    if (value instanceof Boolean b) {
      return b;
    }
    if (value instanceof BigDecimal n) {
      return n.compareTo(BigDecimal.ZERO) != 0;
    }
    if (value instanceof Number n) {
      return n.doubleValue() != 0;
    }
    if (value instanceof String s) {
      return !s.isEmpty();
    }
    return true;
  }

  // ===== 类型转换 =====

  private BigDecimal toBigDecimal(Object value) {
    if (value == null) {
      return null;
    }
    if (value instanceof BigDecimal bd) {
      return bd;
    }
    if (value instanceof Integer i) {
      return BigDecimal.valueOf(i);
    }
    if (value instanceof Long l) {
      return BigDecimal.valueOf(l);
    }
    if (value instanceof Double d) {
      return BigDecimal.valueOf(d);
    }
    if (value instanceof Float f) {
      return BigDecimal.valueOf(f);
    }
    if (value instanceof Number n) {
      return BigDecimal.valueOf(n.doubleValue());
    }
    if (value instanceof String s) {
      try {
        return new BigDecimal(s);
      } catch (NumberFormatException e) {
        return null;
      }
    }
    return null;
  }

  // ===== 数据访问 =====

  private Object getMember(Object obj, String member) {
    if (obj == null) {
      return null;
    }
    if (obj instanceof Map<?, ?> map) {
      return map.get(member);
    }
    // 反射访问属性
    try {
      Field field = obj.getClass().getDeclaredField(member);
      field.setAccessible(true);
      return field.get(obj);
    } catch (Exception e) {
      log.debug("[LiteExpr] 属性访问失败: {}.{}, 原因: {}", obj.getClass().getSimpleName(), member, e.getMessage());
      return null;
    }
  }

  private Object getIndex(Object coll, Object key) {
    if (coll == null || key == null) {
      return null;
    }
    if (coll instanceof List<?> list && key instanceof Number n) {
      int idx = n.intValue();
      return idx >= 0 && idx < list.size() ? list.get(idx) : null;
    }
    if (coll instanceof Map<?, ?> map) {
      return map.get(key);
    }
    return null;
  }

  // ===== 函数调用 =====

  private Object callFunction(String funcName, Object[] args) {
    LiteExprFunction function = functionRegistry.lookup(funcName);
    if (function == null) {
      throw new LiteExprException(I18n.message("literule.engine.unregistered_function", new Object[]{funcName}), 0, 0);
    }
    try {
      return function.call(args);
    } catch (Exception e) {
      throw new LiteExprException(
          "函数执行异常: " + funcName + " - " + e.getMessage(), 0, 0, e);
    }
  }
}
