package com.njydsz.common.safe.internal;

import feign.RequestInterceptor;
import feign.RequestTemplate;
import lombok.RequiredArgsConstructor;

/**
 * 内部调用标记头注入拦截器（Feign 侧）。
 *
 * <p>服务间通过 Feign 调用 {@code @RequireInternal} 标注的内部接口时，本拦截器统一写入
 * {@link InternalCallProperties#getHeaderName()}（默认 {@code X-Internal-Call}）与期望值，
 * 使下游 {@link RequireInternalAspect} 的标记头校验能够通过。
 *
 * <p><b>为什么必须由框架注入</b>：标记头属于“服务端可信凭据”，不能依赖各业务调用方自行添加；
 * 同时网关会把客户端传入的同名头剥离（见 {@code PathGuard#internalHeaders()}），
 * 因此外部请求无法伪造该头绕过内部接口校验。
 *
 * <p><b>去重</b>：目标头已存在时不覆盖，允许调用方或更上游拦截器显式指定。
 *
 * @author ydsz-team
 * @since 26.11.07
 * @see InternalCallProperties 内部调用配置
 * @see RequireInternalAspect 服务端校验切面
 */
@RequiredArgsConstructor
public class InternalCallHeaderInterceptor implements RequestInterceptor {

  /** 内部调用配置（提供头名称与期望值） */
  private final InternalCallProperties properties;

  /**
   * 写入内部调用标记头。
   *
   * @param requestTemplate Feign 请求模板
   */
  @Override
  public void apply(RequestTemplate requestTemplate) {
    if (requestTemplate == null) {
      return;
    }
    String headerName = properties.getHeaderName();
    if (requestTemplate.headers().containsKey(headerName)) {
      return;
    }
    requestTemplate.header(headerName, properties.getHeaderValue());
  }
}
