package com.njydsz.common.excel.annotation;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 数据验证注解 — 在 Excel 中生成 DataValidation（数据有效性校验）。
 *
 * <p>支持的验证类型：
 *
 * <ul>
 *   <li>{@link ValidationType#LIST} — 下拉列表（公式引用或内联值）</li>
 *   <li>{@link ValidationType#INTEGER} / {@link ValidationType#DECIMAL} — 数值范围</li>
 *   <li>{@link ValidationType#DATE} / {@link ValidationType#TIME} — 日期/时间范围</li>
 *   <li>{@link ValidationType#LENGTH} — 文本长度限制</li>
 *   <li>{@link ValidationType#CUSTOM} — 自定义公式</li>
 * </ul>
 *
 * <pre>{@code
 * public class UserInputDto {
 *     @ExcelDataValidation(type = ValidationType.LIST, formula = "\"男,女\"", showDropdown = true)
 *     @ExcelProperty(value = "性别", index = 2)
 *     String gender;
 *
 *     @ExcelDataValidation(type = ValidationType.INTEGER, operator = ValidationOperator.BETWEEN,
 *         formula1 = "0", formula2 = "150", errorMessage = "年龄必须在 0-150 之间")
 *     @ExcelProperty(value = "年龄", index = 3)
 *     Integer age;
 * }
 * }</pre>
 *
 * @author ydsz-team
 * @since 26.09.25
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.FIELD)
public @interface ExcelDataValidation {

  /**
   * 验证类型。
   *
   * @return 验证类型
   */
  ValidationType type() default ValidationType.ANY;

  /**
   * 验证操作符（用于 INTEGER / DECIMAL / DATE 的范围）。
   *
   * @return 验证操作符
   */
  ValidationOperator operator() default ValidationOperator.NONE;

  /**
   * 公式 / 值 1（列表内联值用引号包围的字符串如 {@code "\"A,B,C\""}，范围起始值）。
   *
   * @return 公式 / 值 1
   */
  String formula1() default "";

  /**
   * 公式 / 值 2（范围结束值）。
   *
   * @return 公式 / 值 2
   */
  String formula2() default "";

  /**
   * 是否忽略空白单元格。
   *
   * @return 是否忽略空白单元格
   */
  boolean ignoreBlank() default true;

  /**
   * 是否下拉列表（仅 LIST 类型有效）。
   *
   * @return 是否显示下拉列表
   */
  boolean showDropdown() default true;

  /**
   * 输入提示标题。
   *
   * @return 输入提示标题
   */
  String promptTitle() default "";

  /**
   * 输入提示内容。
   *
   * @return 输入提示内容
   */
  String promptContent() default "";

  /**
   * 错误提示标题。
   *
   * @return 错误提示标题
   */
  String errorTitle() default "输入错误";

  /**
   * 错误提示内容。
   *
   * @return 错误提示内容
   */
  String errorMessage() default "输入值无效";

  /**
   * 错误提示样式（stop / warning / information）。
   *
   * @return 错误提示样式
   */
  ErrorStyle errorStyle() default ErrorStyle.STOP;

  /** 验证类型枚举 */
  enum ValidationType {
    /** 任意类型。 */
    ANY(""),
    /** 整数。 */
    INTEGER("whole"),
    /** 小数。 */
    DECIMAL("decimal"),
    /** 下拉列表。 */
    LIST("list"),
    /** 日期。 */
    DATE("date"),
    /** 时间。 */
    TIME("time"),
    /** 文本长度。 */
    LENGTH("textLength"),
    /** 自定义公式。 */
    CUSTOM("custom");

    /** OOXML 验证类型标识。 */
    public final String ooxmlType;

    ValidationType(String ooxmlType) {
      this.ooxmlType = ooxmlType;
    }
  }

  /** 验证操作符 */
  enum ValidationOperator {
    /** 无操作符。 */
    NONE(""),
    /** 介于两值之间。 */
    BETWEEN("between"),
    /** 不介于两值之间。 */
    NOT_BETWEEN("notBetween"),
    /** 等于。 */
    EQUAL("equal"),
    /** 不等于。 */
    NOT_EQUAL("notEqual"),
    /** 大于。 */
    GREATER_THAN("greaterThan"),
    /** 大于等于。 */
    GREATER_EQUAL("greaterOrEqual"),
    /** 小于。 */
    LESS_THAN("lessThan"),
    /** 小于等于。 */
    LESS_EQUAL("lessOrEqual");

    /** OOXML 操作符标识。 */
    public final String ooxmlOperator;

    ValidationOperator(String ooxmlOperator) {
      this.ooxmlOperator = ooxmlOperator;
    }
  }

  /** 错误提示样式 */
  enum ErrorStyle {
    /** 阻止输入。 */
    STOP("stop"),
    /** 警告但允许输入。 */
    WARNING("warning"),
    /** 仅提示信息。 */
    INFORMATION("information");

    /** OOXML 样式标识。 */
    public final String value;

    ErrorStyle(String value) {
      this.value = value;
    }
  }
}
