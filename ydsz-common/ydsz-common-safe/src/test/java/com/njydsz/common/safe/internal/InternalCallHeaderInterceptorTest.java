package com.njydsz.common.safe.internal;

import feign.RequestTemplate;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.njydsz.common.core.constant.HeaderConstants;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * {@link InternalCallHeaderInterceptor} 单元测试。
 *
 * <p>验证内部调用标记头（{@code X-Internal-Call}）的注入与去重语义：
 * 缺头时补齐、已存在时不覆盖、空模板不抛异常。
 *
 * @author ydsz-team
 * @since 26.11.07
 */
@DisplayName("InternalCallHeaderInterceptor — 内部调用标记头注入")
class InternalCallHeaderInterceptorTest {

  /** 期望的内部调用标记值 */
  private static final String EXPECTED_FLAG = "true";

  /**
   * 默认配置的头名称应与会话常量一致，避免网关剥离集合与实际注入头各说各话。
   */
  @Test
  @DisplayName("默认头名称复用 HeaderConstants.X_INTERNAL_CALL")
  void shouldUseSharedHeaderConstantByDefault() {
    assertThat(new InternalCallProperties().getHeaderName())
        .isEqualTo(HeaderConstants.X_INTERNAL_CALL);
  }

  /**
   * 目标头不存在时应写入期望值。
   */
  @Test
  @DisplayName("缺少标记头时注入 X-Internal-Call")
  void shouldInjectHeaderWhenAbsent() {
    InternalCallProperties properties = new InternalCallProperties();
    InternalCallHeaderInterceptor interceptor = new InternalCallHeaderInterceptor(properties);
    RequestTemplate template = new RequestTemplate();

    interceptor.apply(template);

    assertThat(template.headers()).containsKey(HeaderConstants.X_INTERNAL_CALL);
    assertThat(template.headers().get(HeaderConstants.X_INTERNAL_CALL))
        .containsExactly(EXPECTED_FLAG);
  }

  /**
   * 目标头已存在时不得覆盖（允许上游显式指定）。
   */
  @Test
  @DisplayName("已存在标记头时不覆盖")
  void shouldNotOverrideExistingHeader() {
    InternalCallProperties properties = new InternalCallProperties();
    InternalCallHeaderInterceptor interceptor = new InternalCallHeaderInterceptor(properties);
    RequestTemplate template = new RequestTemplate();
    template.header(HeaderConstants.X_INTERNAL_CALL, "custom");

    interceptor.apply(template);

    assertThat(template.headers().get(HeaderConstants.X_INTERNAL_CALL))
        .containsExactly("custom");
  }

  /**
   * 空请求模板不得抛异常（拦截器由 Feign 生命周期调用，防御性处理）。
   */
  @Test
  @DisplayName("空模板不抛异常")
  void shouldTolerateNullTemplate() {
    InternalCallProperties properties = new InternalCallProperties();
    InternalCallHeaderInterceptor interceptor = new InternalCallHeaderInterceptor(properties);

    assertThatCode(() -> interceptor.apply(null)).doesNotThrowAnyException();
  }
}
