package com.njydsz.common.excel.core.reader;

import java.lang.invoke.VarHandle;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Date;
import java.util.concurrent.ConcurrentHashMap;

import com.njydsz.common.excel.core.reader.sax.ExcelCellType;
import com.njydsz.common.excel.support.mh.MHFieldAccessor.FieldSetter;

/**
 * 高性能列元数据 — 预计算的列信息。
 *
 * <p>将列索引、字段、Setter 访问器、目标类型等信息预先计算并缓存，避免在每行每列的解析过程中
 * 重复查找和反射调用。类型转换策略接收零 POI 依赖的 {@link ICell} 接口。
 *
 * @author ydsz-team
 * @since 26.10.01
 */
public final class ColumnMetadata {

  /** 类型转换 ID：字符串。 */
  public static final int TYPE_STRING = 0;

  /** 类型转换 ID：整数（Integer / int）。 */
  public static final int TYPE_INT = 1;

  /** 类型转换 ID：长整数（Long / long）。 */
  public static final int TYPE_LONG = 2;

  /** 类型转换 ID：双精度浮点（Double / double）。 */
  public static final int TYPE_DOUBLE = 3;

  /** 类型转换 ID：单精度浮点（Float / float）。 */
  public static final int TYPE_FLOAT = 4;

  /** 类型转换 ID：短整数（Short / short）。 */
  public static final int TYPE_SHORT = 5;

  /** 类型转换 ID：字节（Byte / byte）。 */
  public static final int TYPE_BYTE = 6;

  /** 类型转换 ID：布尔（Boolean / boolean）。 */
  public static final int TYPE_BOOLEAN = 7;

  /** 类型转换 ID：java.util.Date。 */
  public static final int TYPE_DATE = 8;

  /** 类型转换 ID：java.time.LocalDateTime。 */
  public static final int TYPE_LOCAL_DATE_TIME = 9;

  /** 类型转换 ID：java.time.LocalDate。 */
  public static final int TYPE_LOCAL_DATE = 10;

  /** 类型转换 ID：java.sql.Timestamp。 */
  public static final int TYPE_TIMESTAMP = 11;

  /** 类型转换 ID：java.util.Date 的子类（java.sql.Date / java.sql.Time 等）。 */
  public static final int TYPE_SQL_DATE = 12;

  /** 类型转换 ID：java.math.BigDecimal。 */
  public static final int TYPE_BIG_DECIMAL = 13;

  /** 类型转换 ID：未匹配的兜底类型。 */
  public static final int TYPE_DEFAULT = 14;

  /** 列索引（对应工作表中的列位置，从 0 开始）。 */
  public final int columnIndex;

  /** 字段 Setter 访问器（ASM 优化版本，避免反射开销）。 */
  public final FieldSetter setter;

  /**
   * P0-VarHandle：VarHandle Setter（替代 MethodHandle.invoke 实现直接字段赋值）。
   *
   * <p>Java 21 下 VarHandle.set 为 intrinsic 操作（编译为直接字段访问），
   * 比 MethodHandle.invoke() 快 20~40%。由 {@code SuperFastExcelReader} 在分析阶段
   * 通过 {@code MHFieldAccessor.getVarHandleSetter} 创建并赋值。
   */
  public final VarHandle varHandle;

  /** 目标字段类型（预计算，避免重复调用 {@code field.getType()}）。 */
  public final Class<?> targetType;

  /** 日期格式（仅日期字段非 null）。 */
  public final String dateFormat;

  /** 预计算的类型转换 ID，用于 fast-switch 分支选择，避免虚方法分发开销。 */
  public final int typeId;

  /** 预计算的类型转换策略，避免运行时逐行判断目标类型。 */
  public final TypeConvertStrategy convertStrategy;

  /** 是否自动 trim 字符串类型单元格值。 */
  public final boolean automaticTrim;

  /** 日期格式化器缓存，按 dateFormat 字符串索引，避免重复创建 {@link DateTimeFormatter} 实例。 */
  private static final ConcurrentHashMap<String, DateTimeFormatter> FORMATTER_CACHE =
      new ConcurrentHashMap<>();

  /**
   * 构造列元数据。
   *
   * @param columnIndex 列索引
   * @param setter 字段 Setter 访问器
   * @param varHandle VarHandle Setter（直接字段赋值，可为 null 兼容旧路径）
   * @param targetType 目标类型
   * @param dateFormat 日期格式
   * @param automaticTrim 是否自动修剪字符串
   */
  public ColumnMetadata(
      int columnIndex,
      FieldSetter setter,
      VarHandle varHandle,
      Class<?> targetType,
      String dateFormat,
      boolean automaticTrim) {
    this.columnIndex = columnIndex;
    this.setter = setter;
    this.varHandle = varHandle;
    this.targetType = targetType;
    this.dateFormat = dateFormat;
    this.automaticTrim = automaticTrim;
    this.typeId = resolveTypeId(targetType);
    this.convertStrategy = TypeConvertStrategy.create(targetType, automaticTrim, dateFormat);
  }

  /**
   * 解析目标类型的 typeId。
   *
   * @param targetType 目标类型
   * @return 类型 ID 常量
   */
  private static int resolveTypeId(Class<?> targetType) {
    if (targetType == String.class) {
      return TYPE_STRING;
    }
    if (targetType == Integer.class || targetType == int.class) {
      return TYPE_INT;
    }
    if (targetType == Long.class || targetType == long.class) {
      return TYPE_LONG;
    }
    if (targetType == Double.class || targetType == double.class) {
      return TYPE_DOUBLE;
    }
    if (targetType == Float.class || targetType == float.class) {
      return TYPE_FLOAT;
    }
    if (targetType == Short.class || targetType == short.class) {
      return TYPE_SHORT;
    }
    if (targetType == Byte.class || targetType == byte.class) {
      return TYPE_BYTE;
    }
    if (targetType == Boolean.class || targetType == boolean.class) {
      return TYPE_BOOLEAN;
    }
    if (targetType == Date.class) {
      return TYPE_DATE;
    }
    if (targetType == LocalDateTime.class) {
      return TYPE_LOCAL_DATE_TIME;
    }
    if (targetType == LocalDate.class) {
      return TYPE_LOCAL_DATE;
    }
    if (targetType == Timestamp.class) {
      return TYPE_TIMESTAMP;
    }
    if (isUtilDateSubclass(targetType)) {
      return TYPE_SQL_DATE;
    }
    if (targetType == BigDecimal.class) {
      return TYPE_BIG_DECIMAL;
    }
    return TYPE_DEFAULT;
  }

  /**
   * 判断目标类型是否为 java.util.Date 的子类（如 java.sql.Date / java.sql.Time），
   * 但不包括 java.util.Date 本身。
   *
   * @param targetType 目标类型
   * @return 是子类返回 true
   */
  private static boolean isUtilDateSubclass(Class<?> targetType) {
    return targetType != null
        && Date.class != targetType
        && Date.class.isAssignableFrom(targetType);
  }

  /**
   * 类型转换策略接口。
   *
   * <p>将 {@link ICell} 的值转换为目标字段类型。通过预计算策略对象，避免每行每列的 {@code
   * instanceof} 判断，使 switch 分支直接进入对应的高速转换路径。
   */
  public interface TypeConvertStrategy {

    /**
     * 将单元格值转换为目标字段类型。
     *
     * @param cell 单元格对象（零 POI 依赖的 {@link ICell}）
     * @param forcedType 强制类型提示（fast 路径样式判定提供；可为 null 让策略自行判定）
     * @return 转换后的目标字段值
     */
    Object convert(ICell cell, ExcelCellType forcedType);

    /**
     * 创建默认的类型转换策略。
     *
     * @param targetType 目标字段类型
     * @param automaticTrim 是否自动 trim 字符串
     * @param dateFormat 日期格式
     * @return 预计算的策略实例
     */
    static TypeConvertStrategy create(
        Class<?> targetType, boolean automaticTrim, String dateFormat) {
      return (cell, forcedType) ->
          convertCellValue(cell, forcedType, targetType, automaticTrim, dateFormat);
    }

    /**
     * 核心转换逻辑。
     *
     * <p>处理路径：
     *
     * <ul>
     *   <li>优先使用 {@code forcedType}（fast 路径样式判定提供）</li>
     *   <li>回退到 cell 自身的 {@link ICell#getExcelCellType()}</li>
     *   <li>日期单元格（fast 路径预转换的 LocalDateTime）优先交付</li>
     * </ul>
     *
     * @param cell 单元格对象
     * @param forcedType 强制类型（可为 null）
     * @param targetType 目标字段类型
     * @param automaticTrim 自动 trim
     * @param dateFormat 日期格式
     * @return 转换后的值
     */
    private static Object convertCellValue(
        ICell cell,
        ExcelCellType forcedType,
        Class<?> targetType,
        boolean automaticTrim,
        String dateFormat) {
      if (cell == null) {
        return null;
      }

      ExcelCellType cellType = (forcedType != null) ? forcedType : cell.getExcelCellType();

      switch (cellType) {
        case STRING:
          String str = cell.getStringCellValue();
          if (str != null && automaticTrim) {
            str = str.trim();
          }
          return convertStringToTarget(str, targetType, dateFormat);

        case NUMERIC:
          // 深度完善·方案 B：fast 路径 SimpleCell 预转换的日期优先
          // （其 isDateFormatted() == true 表示样式的数值已转 LocalDateTime）。
          if (cell.isDateFormatted()) {
            LocalDateTime fastLdt = cell.getLocalDateTimeCellValue();
            if (fastLdt != null) {
              return convertDateToTarget(fastLdt, targetType);
            }
          }
          double num = cell.getNumericCellValue();
          return convertNumberToTarget(num, targetType);

        case BOOLEAN:
          boolean bool = cell.getBooleanCellValue();
          return convertBooleanToTarget(bool, targetType);

        case FORMULA:
          return convertCellValue(
              cell, cell.getExcelCellType(), targetType, automaticTrim, dateFormat);

        case BLANK:
          return null;

        default:
          return null;
      }
    }

    private static Object convertStringToTarget(
        String str, Class<?> targetType, String dateFormat) {
      if (str == null || str.isEmpty()) {
        return null;
      }

      if (targetType == String.class) {
        return str;
      }
      if (targetType == Integer.class || targetType == int.class) {
        return Integer.valueOf(str);
      }
      if (targetType == Long.class || targetType == long.class) {
        return Long.valueOf(str);
      }
      if (targetType == Double.class || targetType == double.class) {
        return Double.valueOf(str);
      }
      if (targetType == Float.class || targetType == float.class) {
        return Float.valueOf(str);
      }
      if (targetType == Short.class || targetType == short.class) {
        return Short.valueOf(str);
      }
      if (targetType == Byte.class || targetType == byte.class) {
        return Byte.valueOf(str);
      }
      if (targetType == Boolean.class || targetType == boolean.class) {
        return Boolean.valueOf(str);
      }
      if (targetType == BigDecimal.class) {
        return new BigDecimal(str);
      }

      if (dateFormat != null && !dateFormat.isEmpty()) {
        DateTimeFormatter formatter =
            FORMATTER_CACHE.computeIfAbsent(
                dateFormat, k -> DateTimeFormatter.ofPattern(dateFormat));

        if (targetType == LocalDateTime.class) {
          return LocalDateTime.parse(str, formatter);
        }
        if (targetType == LocalDate.class) {
          return LocalDate.parse(str, formatter);
        }
      }

      return str;
    }

    private static Object convertNumberToTarget(double num, Class<?> targetType) {
      if (targetType == Integer.class || targetType == int.class) {
        return (int) num;
      }
      if (targetType == Long.class || targetType == long.class) {
        return (long) num;
      }
      if (targetType == Double.class || targetType == double.class) {
        return num;
      }
      if (targetType == Float.class || targetType == float.class) {
        return (float) num;
      }
      if (targetType == Short.class || targetType == short.class) {
        return (short) num;
      }
      if (targetType == Byte.class || targetType == byte.class) {
        return (byte) num;
      }
      if (targetType == BigDecimal.class) {
        return BigDecimal.valueOf(num);
      }
      return num;
    }

    /**
     * 判断目标类型是否为 java.util.Date 的子类（如 java.sql.Date / java.sql.Time），
     * 但不包括 java.util.Date 本身。
     *
     * @param targetType 目标类型
     * @return 是子类返回 true
     */
    private static boolean isUtilDateSubclass(Class<?> targetType) {
      return targetType != null
          && Date.class != targetType
          && Date.class.isAssignableFrom(targetType);
    }

    private static Object convertDateToTarget(LocalDateTime ldt, Class<?> targetType) {
      if (ldt == null) {
        return null;
      }
      if (targetType == Date.class) {
        // 桥接：目标字段类型为 java.util.Date 时，将 LocalDateTime 转回 Date
        return Date.from(ldt.atZone(ZoneId.systemDefault()).toInstant());
      }
      if (targetType == LocalDateTime.class) {
        return ldt;
      }
      if (targetType == LocalDate.class) {
        return ldt.toLocalDate();
      }
      // 默认：返回 LocalDateTime（调用方可按需转换）
      return ldt;
    }

    private static Object convertBooleanToTarget(boolean bool, Class<?> targetType) {
      if (targetType == Boolean.class || targetType == boolean.class) {
        return bool;
      }
      return bool;
    }
  }
}
