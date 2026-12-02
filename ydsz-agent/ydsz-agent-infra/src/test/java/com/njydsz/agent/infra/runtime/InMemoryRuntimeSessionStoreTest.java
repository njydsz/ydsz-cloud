package com.njydsz.agent.infra.runtime;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.njydsz.agent.domain.runtime.RuntimeSession;
import com.njydsz.agent.domain.runtime.RuntimeSessionStatus;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link InMemoryRuntimeSessionStore} 内存会话存储行为测试。
 *
 * @author ydsz-team
 * @since 26.12.01
 */
@DisplayName("InMemoryRuntimeSessionStore：会话存取与过滤")
class InMemoryRuntimeSessionStoreTest {

  private final InMemoryRuntimeSessionStore store = new InMemoryRuntimeSessionStore();

  private RuntimeSession session(String executionId, String tenantId, boolean active,
      LocalDateTime startTime) {
    return RuntimeSession.builder()
        .executionId(executionId)
        .conversationId("conv-" + executionId)
        .agentCode("agent-1")
        .agentType("workflow")
        .tenantId(tenantId)
        .userId("user-1")
        .model("gpt-4o")
        .status(active ? RuntimeSessionStatus.RUNNING.getCode() : "COMPLETED")
        .currentStep("step-1")
        .currentIteration(1)
        .maxIterations(5)
        .totalTokens(10)
        .costUsd(new BigDecimal("0.01"))
        .startTime(startTime)
        .lastActiveTime(startTime)
        .source("api")
        .errorMessage(null)
        .build();
  }

  @Test
  @DisplayName("save/find/remove 基本语义；空会话短路")
  void should_save_find_remove() {
    store.save(null);
    store.save(RuntimeSession.builder().executionId(null).build());

    RuntimeSession session = session("exec-1", "t1", true, LocalDateTime.now());
    store.save(session);

    Optional<RuntimeSession> found = store.findByExecutionId("exec-1");
    assertThat(found).containsSame(session);

    store.remove("exec-1");
    assertThat(store.findByExecutionId("exec-1")).isEmpty();
  }

  @Test
  @DisplayName("findActiveSessions 只返回活跃会话，按开始时间倒序")
  void should_list_active_sorted_desc() {
    LocalDateTime now = LocalDateTime.now();
    store.save(session("old", "t1", true, now.minusHours(2)));
    store.save(session("new", "t1", true, now));
    store.save(session("done", "t1", false, now.plusHours(1)));

    List<RuntimeSession> active = store.findActiveSessions();

    assertThat(active).hasSize(2);
    assertThat(active.get(0).getExecutionId()).isEqualTo("new");
  }

  @Test
  @DisplayName("findActiveSessionsByTenant 按租户过滤，null 租户返回空")
  void should_filter_by_tenant() {
    LocalDateTime now = LocalDateTime.now();
    store.save(session("a", "t1", true, now));
    store.save(session("b", "t2", true, now));

    assertThat(store.findActiveSessionsByTenant("t1"))
        .extracting(RuntimeSession::getExecutionId)
        .containsExactly("a");
    assertThat(store.findActiveSessionsByTenant(null)).isEmpty();
  }

  @Test
  @DisplayName("findAll 限制条数；countActive 只统计活跃")
  void should_limit_and_count() {
    LocalDateTime now = LocalDateTime.now();
    store.save(session("s1", "t1", true, now));
    store.save(session("s2", "t1", false, now));
    store.save(session("s3", "t1", true, now));

    assertThat(store.findAll(2)).hasSize(2);
    assertThat(store.countActive()).isEqualTo(2);
  }
}
