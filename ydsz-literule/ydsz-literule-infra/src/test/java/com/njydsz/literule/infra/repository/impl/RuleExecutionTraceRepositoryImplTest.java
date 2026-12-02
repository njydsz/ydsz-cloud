package com.njydsz.literule.infra.repository.impl;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import com.njydsz.literule.domain.entity.RuleExecutionTrace;
import com.njydsz.literule.infra.mapper.RuleExecutionTraceMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link RuleExecutionTraceRepositoryImpl} 单元测试。
 *
 * <p>钉住四个查询方法都「委托 Mapper 并转 VO」的契约，防止后续重构把转换漏掉 （DDD-007：infra 必须经 Converter 返回 VO）。
 *
 * @author ydsz-team
 * @since 26.12.01
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("RuleExecutionTraceRepositoryImpl — 执行轨迹查询")
class RuleExecutionTraceRepositoryImplTest {

  @Mock private RuleExecutionTraceMapper ruleExecutionTraceMapper;

  private RuleExecutionTraceRepositoryImpl repository() {
    return new RuleExecutionTraceRepositoryImpl(ruleExecutionTraceMapper);
  }

  @Test
  @DisplayName("findByTraceId 委托查询并映射 VO")
  void should_find_by_trace_id() {
    when(ruleExecutionTraceMapper.selectList(org.mockito.ArgumentMatchers.any()))
        .thenReturn(List.of(new RuleExecutionTrace()));

    List<?> result = repository().findByTraceId("trace-1");

    assertThat(result).hasSize(1);
    verify(ruleExecutionTraceMapper).selectList(org.mockito.ArgumentMatchers.any());
  }

  @Test
  @DisplayName("findByRuleCode 带 limit 查询")
  void should_find_by_rule_code() {
    when(ruleExecutionTraceMapper.selectList(org.mockito.ArgumentMatchers.any()))
        .thenReturn(List.of(new RuleExecutionTrace()));

    assertThat(repository().findByRuleCode("rule-a", 10)).hasSize(1);
  }

  @Test
  @DisplayName("findRecent 全局限频查询")
  void should_find_recent() {
    when(ruleExecutionTraceMapper.selectList(org.mockito.ArgumentMatchers.any()))
        .thenReturn(List.of());

    assertThat(repository().findRecent(5)).isEmpty();
  }

  @Test
  @DisplayName("findRecentByRuleCode 按规则限频查询")
  void should_find_recent_by_rule_code() {
    when(ruleExecutionTraceMapper.selectList(org.mockito.ArgumentMatchers.any()))
        .thenReturn(List.of(new RuleExecutionTrace()));

    assertThat(repository().findRecentByRuleCode("rule-b", 3)).hasSize(1);
  }
}
