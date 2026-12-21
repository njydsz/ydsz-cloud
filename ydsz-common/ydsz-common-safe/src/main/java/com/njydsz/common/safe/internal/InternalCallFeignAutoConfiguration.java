package com.njydsz.common.safe.internal;

import feign.RequestInterceptor;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;

/**
 * 内部调用标记头的 Feign 注入自动配置。
 *
 * <p>与 {@link InternalCallAutoConfiguration} 成对：后者在<b>服务端</b>校验内部调用凭据，
 * 本类在<b>客户端</b>（Feign）注入同一凭据，二者共用 {@link InternalCallProperties}，
 * 避免出现「校验已开启但没有任何调用方注入标记头」导致全部内部接口不可用的断链。
 *
 * <p><b>生效条件</b>（三者同时满足）：
 *
 * <ol>
 *   <li>classpath 存在 {@link RequestInterceptor}（{@code @ConditionalOnClass}，未引入 Feign 时整类跳过）；</li>
 *   <li>{@code ydsz.internal-call.enabled=true}（默认关闭，开启即双侧同时生效，无灰度期断链）；</li>
 *   <li>容器中不存在同名 Bean。</li>
 * </ol>
 *
 * <p><b>未覆盖场景</b>：通过 {@code RestTemplate} / {@code RestClient} 发起的服务间调用不会经过
 * Feign 拦截器，这类调用需依赖 {@code ydsz.security.internal-sign} 签名校验放行，
 * 或改由 Feign 调用。内部接口应避免对非 Feign 通道开放。
 *
 * @author ydsz-team
 * @since 26.11.07
 * @see InternalCallHeaderInterceptor 标记头注入实现
 */
@AutoConfiguration
@ConditionalOnClass(RequestInterceptor.class)
@ConditionalOnProperty(prefix = "ydsz.internal-call", name = "enabled", havingValue = "true")
public class InternalCallFeignAutoConfiguration {

  /**
   * 注册内部调用标记头注入拦截器。
   *
   * @param properties 内部调用配置
   * @return Feign 请求拦截器
   */
  @Bean
  @ConditionalOnMissingBean(InternalCallHeaderInterceptor.class)
  public InternalCallHeaderInterceptor internalCallHeaderInterceptor(
      InternalCallProperties properties) {
    return new InternalCallHeaderInterceptor(properties);
  }
}
