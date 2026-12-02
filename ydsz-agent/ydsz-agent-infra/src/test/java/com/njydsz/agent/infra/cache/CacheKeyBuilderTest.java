package com.njydsz.agent.infra.cache;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link CacheKeyBuilder} 键格式契约测试。
 *
 * <p>统一格式 {@code ydsz:{tenantId}:{module}:{entity}:{id}}（无租户上下文时为 default）。
 *
 * @author ydsz-team
 * @since 26.12.01
 */
@DisplayName("CacheKeyBuilder：Agent 模块缓存键")
class CacheKeyBuilderTest {

  private final CacheKeyBuilder builder = new CacheKeyBuilder();

  @Test
  @DisplayName("各业务键使用统一前缀与模块标识")
  void should_use_unified_format() {
    assertThat(builder.conversationMemory("conv-1"))
        .matches("ydsz:.*:agent:memory:conv-1");
    assertThat(builder.summaryConversation("conv-1"))
        .matches("ydsz:.*:agent:summary:conv-1");
    assertThat(builder.semanticLlm("abc"))
        .matches("ydsz:.*:agent:llm:cache:abc");
    assertThat(builder.llmDedup("fp")).matches("ydsz:.*:agent:llm:dedup:fp");
    assertThat(builder.jwtInvalidateChannel()).contains(":agent:jwt:invalidate");
    assertThat(builder.healthCheck()).contains(":agent:memory:health-check");
  }

  @Test
  @DisplayName("记忆与摘要键互不冲突")
  void should_not_collide() {
    assertThat(builder.conversationMemory("c1"))
        .isNotEqualTo(builder.summaryConversation("c1"));
  }
}
