package com.njydsz.gateway.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;

import com.njydsz.common.core.constant.HeaderConstants;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link PathGuard#internalHeaders()} 剥离集合的安全性回归测试。
 *
 * <p>核心断言：内部调用标记头 {@code X-Internal-Call} 必须同时满足两个条件 ——
 *
 * <ol>
 *   <li>在网关的“客户端可伪造内部头”剥离集合中（否则外部请求可自带该头）；</li>
 *   <li>与下游 {@code @RequireInternal} 校验使用的头名称同源（{@link HeaderConstants}）。</li>
 * </ol>
 *
 * <p>二者缺一，内部接口的服务端二次校验就会退化为可绕过或不可用。
 *
 * @author ydsz-team
 * @since 26.11.07
 */
@DisplayName("PathGuard — 内部调用标记头必须在剥离集合内")
class PathGuardInternalHeadersTest {

  /**
   * 常量同源：网关注入名与 common 常量必须一致，避免各写各的字面量。
   */
  @Test
  @DisplayName("HEADER_INTERNAL_CALL 复用 HeaderConstants.X_INTERNAL_CALL")
  void shouldReuseSharedHeaderConstant() {
    assertThat(GatewayConstants.HEADER_INTERNAL_CALL).isEqualTo(HeaderConstants.X_INTERNAL_CALL);
  }

  /**
   * 剥离集合必须包含内部调用标记头。
   */
  @Test
  @DisplayName("internalHeaders 含 X-Internal-Call")
  void shouldContainInternalCallHeader() {
    assertThat(PathGuard.internalHeaders()).contains(GatewayConstants.HEADER_INTERNAL_CALL);
  }

  /**
   * 行为验证：客户端伪造的 {@code X-Internal-Call} 在网关转发前被实际移除。
   */
  @Test
  @DisplayName("stripInternalHeaders 移除客户端传入的 X-Internal-Call")
  void shouldRemoveForgedHeaderFromForwardedRequest() {
    MockServerHttpRequest request =
        MockServerHttpRequest.get("/nextwiki/internal/anything")
            .header(GatewayConstants.HEADER_INTERNAL_CALL, "true")
            .build();
    ServerHttpRequest.Builder builder = request.mutate();

    GatewayFilterUtils.stripInternalHeaders(builder);

    assertThat(
            builder.build().getHeaders().getFirst(GatewayConstants.HEADER_INTERNAL_CALL))
        .isNull();
  }
}
