package com.njydsz.userinfo.server.auth;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import com.njydsz.common.exception.custom.BusinessException;
import com.njydsz.userinfo.domain.enums.UserInfoExceptionCode;
import com.njydsz.userinfo.server.auth.LdapOrgSyncService.SyncResult;
import com.njydsz.userinfo.server.auth.LdapSyncCoordinator.SyncResultVO;
import com.njydsz.userinfo.server.auth.LdapSyncCoordinator.SyncStatusVO;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * {@link LdapSyncCoordinator} 单元测试。
 *
 * <p>覆盖同步状态机（IDLE/RUNNING/COMPLETED/FAILED）、审计历史写入与上限淘汰、
 * 失败原样抛出、以及历史视图的防御性拷贝。
 *
 * @author ydsz-team
 * @since 26.12.21
 */
class LdapSyncCoordinatorTest {

  private LdapOrgSyncService ldapOrgSyncService;

  private LdapSyncCoordinator coordinator;

  @BeforeEach
  void setUp() {
    ldapOrgSyncService = Mockito.mock(LdapOrgSyncService.class);
    coordinator = new LdapSyncCoordinator(ldapOrgSyncService);
  }

  @Test
  @DisplayName("初始状态应为 IDLE")
  void should_start_idle() {
    SyncStatusVO status = coordinator.getStatus();

    assertThat(status.status()).isEqualTo("IDLE");
    assertThat(status.startTime()).isNull();
    assertThat(status.endTime()).isNull();
  }

  @Test
  @DisplayName("同步成功应记录 COMPLETED 与 SUCCESS 历史并透出结果")
  void should_record_success() {
    Mockito.when(ldapOrgSyncService.syncAll())
        .thenReturn(new SyncResult(7, 2, 3, 1, 1, List.of("dup")));

    SyncResultVO result = coordinator.trigger();

    assertThat(result.totalProcessed()).isEqualTo(7);
    assertThat(result.created()).isEqualTo(2);
    assertThat(result.updated()).isEqualTo(3);
    assertThat(result.deactivated()).isEqualTo(1);
    assertThat(result.failed()).isEqualTo(1);
    assertThat(result.errors()).containsExactly("dup");

    SyncStatusVO status = coordinator.getStatus();
    assertThat(status.status()).isEqualTo("COMPLETED");
    assertThat(status.startTime()).isNotNull();
    assertThat(status.endTime()).isNotNull();

    assertThat(coordinator.getHistory()).hasSize(1);
    assertThat(coordinator.getHistory().get(0).status()).isEqualTo("SUCCESS");
    assertThat(coordinator.getHistory().get(0).result()).isSameAs(result);
  }

  @Test
  @DisplayName("同步失败应记录 FAILED 历史并原样抛出异常")
  void should_record_failure_and_rethrow() {
    BusinessException failure =
        new BusinessException(UserInfoExceptionCode.LDAP_SYNC_FAILED);
    Mockito.when(ldapOrgSyncService.syncAll()).thenThrow(failure);

    Throwable thrown = catchThrowable(coordinator::trigger);

    assertThat(thrown).isSameAs(failure);
    assertThat(coordinator.getStatus().status()).isEqualTo("FAILED");
    assertThat(coordinator.getHistory()).hasSize(1);
    assertThat(coordinator.getHistory().get(0).status()).isEqualTo("FAILED");
    assertThat(coordinator.getHistory().get(0).result()).isNull();
  }

  @Test
  @DisplayName("历史记录应按时间倒序并限制在上限内")
  void should_cap_history_size() {
    Mockito.when(ldapOrgSyncService.syncAll())
        .thenReturn(new SyncResult(1, 0, 0, 0, 0, List.of()));

    for (int i = 0; i < 55; i++) {
      coordinator.trigger();
    }

    assertThat(coordinator.getHistory()).hasSize(50);
    // 最新一次在最前：末条时间戳不晚于首条
    assertThat(coordinator.getHistory().get(0).timestamp())
        .isAfterOrEqualTo(coordinator.getHistory().get(49).timestamp());
  }

  @Test
  @DisplayName("历史视图应为防御性拷贝，外部修改不影响内部状态")
  void should_return_defensive_copy_of_history() {
    Mockito.when(ldapOrgSyncService.syncAll())
        .thenReturn(new SyncResult(1, 0, 0, 0, 0, List.of()));
    coordinator.trigger();

    List<?> view = coordinator.getHistory();
    view.clear();

    assertThat(coordinator.getHistory()).hasSize(1);
  }
}
