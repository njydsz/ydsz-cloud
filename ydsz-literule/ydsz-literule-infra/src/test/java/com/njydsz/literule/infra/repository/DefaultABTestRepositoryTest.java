package com.njydsz.literule.infra.repository;

import java.time.LocalDateTime;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.njydsz.literule.domain.vo.RuleABPolicyVO;
import com.njydsz.literule.domain.vo.RuleABRollbackVO;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link DefaultABTestRepository} 内存实现行为测试。
 *
 * <p>覆盖空值短路、字段归一（null→默认）、回滚历史「新记录在前且按时间倒序」等契约。
 *
 * @author ydsz-team
 * @since 26.12.01
 */
@DisplayName("DefaultABTestRepository — A/B 策略与回滚历史")
class DefaultABTestRepositoryTest {

  private final DefaultABTestRepository repository = new DefaultABTestRepository();

  private RuleABPolicyVO policy(String ruleCode) {
    RuleABPolicyVO vo = new RuleABPolicyVO();
    vo.setRuleCode(ruleCode);
    vo.setIsAutoRollbackEnabled(true);
    vo.setErrorRateThreshold(new java.math.BigDecimal("5.0"));
    vo.setMinSampleSize(1000);
    return vo;
  }

  @Test
  @DisplayName("findPolicy：null 入参返回 null，未知名返回 null")
  void should_return_null_for_missing_policy() {
    assertThat(repository.findPolicy(null)).isNull();
    assertThat(repository.findPolicy("ghost")).isNull();
  }

  @Test
  @DisplayName("savePolicy：null 入参短路；正常保存后可查，操作者缺省回填")
  void should_save_and_find_policy() {
    repository.savePolicy(null, "op-1");
    repository.savePolicy(new RuleABPolicyVO(), "op-1");

    repository.savePolicy(policy("rule-x"), "op-1");

    RuleABPolicyVO loaded = repository.findPolicy("rule-x");
    assertThat(loaded).isNotNull();
    assertThat(loaded.getCreatedBy()).isEqualTo("op-1");
    assertThat(loaded.getUpdatedBy()).isEqualTo("op-1");
    assertThat(loaded.getIsAutoRollbackEnabled()).isTrue();
  }

  @Test
  @DisplayName("listRollbacks：无记录返回空列表（非 null）")
  void should_return_empty_for_unknown_rule() {
    assertThat(repository.listRollbacks("ghost")).isEmpty();
  }

  @Test
  @DisplayName("saveRollback：null 短路；多条按 createdAt 倒序（新在前）")
  void should_keep_rollbacks_sorted_desc() {
    repository.saveRollback(null);
    RuleABRollbackVO noCode = new RuleABRollbackVO();
    repository.saveRollback(noCode);

    RuleABRollbackVO older = new RuleABRollbackVO();
    older.setRuleCode("rule-r");
    older.setCreatedAt(LocalDateTime.now().minusDays(1));
    RuleABRollbackVO newer = new RuleABRollbackVO();
    newer.setRuleCode("rule-r");
    newer.setCreatedAt(LocalDateTime.now());

    repository.saveRollback(older);
    repository.saveRollback(newer);

    List<RuleABRollbackVO> list = repository.listRollbacks("rule-r");
    assertThat(list).hasSize(2);
    assertThat(list.get(0).getCreatedAt()).isAfterOrEqualTo(list.get(1).getCreatedAt());
  }
}
