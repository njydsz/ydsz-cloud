package com.njydsz.common.web.support;

import java.util.concurrent.Callable;
import java.util.function.Supplier;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * Controller 层降级与参数解析支持。
 *
 * <p>把「预期内的解析失败返回默认值」「局部失败不影响主流程」等容错逻辑收敛到统一组件， 使 Controller 只表达编排意图，不再各自编写
 * try-catch（符合分层规范：异常处理交给全局 advice，Controller 不写错误分支）。
 *
 * @author ydsz-team
 * @since 26.11.07
 */
@Slf4j
@Component
public class ControllerFallbackSupport {

  /**
   * 执行动作，异常时记录告警并返回兜底值。
   *
   * @param action 正常动作
   * @param fallback 异常时的兜底取值
   * @param warnMessage 已本地化的告警文案（可含占位符由异常消息替换）
   * @param <T> 结果类型
   * @return 动作结果；异常时返回兜底值
   */
  public <T> T orDefault(Supplier<T> action, Supplier<T> fallback, String warnMessage) {
    try {
      return action.get();
    } catch (Exception e) {
      log.warn(warnMessage + " reason={}", e.getMessage());
      return fallback.get();
    }
  }

  /**
   * 执行无返回值动作，异常时记录告警且不向外抛出（用于审计/通知等旁路逻辑）。
   *
   * @param action 正常动作
   * @param warnMessage 已本地化的告警文案
   */
  public void runQuietly(Runnable action, String warnMessage) {
    try {
      action.run();
    } catch (Exception e) {
      log.warn(warnMessage + " reason={}", e.getMessage());
    }
  }

  /**
   * 执行可能抛出受检异常的动作，异常时记录告警并返回 null。
   *
   * @param action 正常动作（可抛受检异常）
   * @param warnMessage 已本地化的告警文案
   * @param <T> 结果类型
   * @return 动作结果；异常时返回 null
   */
  public <T> T orNull(Callable<T> action, String warnMessage) {
    try {
      return action.call();
    } catch (Exception e) {
      log.warn(warnMessage + " reason={}", e.getMessage());
      return null;
    }
  }

  /**
   * 安全解析 long，非法输入返回默认值。
   *
   * @param value 原始字符串
   * @param defaultValue 解析失败时的默认值
   * @return 解析结果或默认值
   */
  public long parseLong(String value, long defaultValue) {
    if (value == null || value.isBlank()) {
      return defaultValue;
    }
    try {
      return Long.parseLong(value);
    } catch (NumberFormatException e) {
      log.debug("数值解析失败，返回默认值: value={} default={}", value, defaultValue);
      return defaultValue;
    }
  }

  /**
   * 安全解析 int，非法输入返回默认值。
   *
   * @param value 原始字符串
   * @param defaultValue 解析失败时的默认值
   * @return 解析结果或默认值
   */
  public int parseInt(String value, int defaultValue) {
    if (value == null || value.isBlank()) {
      return defaultValue;
    }
    try {
      return Integer.parseInt(value);
    } catch (NumberFormatException e) {
      log.debug("数值解析失败，返回默认值: value={} default={}", value, defaultValue);
      return defaultValue;
    }
  }
}
