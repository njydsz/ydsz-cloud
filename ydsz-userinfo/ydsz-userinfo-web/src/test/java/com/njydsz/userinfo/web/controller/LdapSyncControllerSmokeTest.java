package com.njydsz.userinfo.web.controller;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.test.web.servlet.MockMvc;

import com.njydsz.common.test.BaseControllerMockTest;
import com.njydsz.userinfo.server.auth.LdapOrgSyncService;
import com.njydsz.userinfo.server.auth.LdapOrgSyncService.SyncResult;
import com.njydsz.userinfo.server.auth.LdapSyncCoordinator;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * {@link LdapSyncController} Smoke Test。
 *
 * <p>验证 LDAP 同步触发 / 状态查询 / 历史查询端点可正确返回 HTTP 200 + YdszResponse 信封结构，
 * 且同步结果经 server 层 {@link LdapSyncCoordinator} 正常透出。
 *
 * @author ydsz-smoke-test
 * @since 26.10.09
 */
class LdapSyncControllerSmokeTest extends BaseControllerMockTest {

  private MockMvc mockMvc;

  private LdapOrgSyncService ldapOrgSyncService;

  @BeforeEach
  void setUp() {
    ldapOrgSyncService = Mockito.mock(LdapOrgSyncService.class);
    LdapSyncCoordinator coordinator = new LdapSyncCoordinator(ldapOrgSyncService);
    LdapSyncController controller = new LdapSyncController(coordinator);
    mockMvc = standaloneSetup(controller);
  }

  @Nested
  @DisplayName("POST /admin/ldap/sync")
  class TriggerSync {

    @Test
    @DisplayName("should return 200 and echo sync result when sync succeeds")
    void should_return_200_when_sync_succeeds() throws Exception {
      Mockito.when(ldapOrgSyncService.syncAll())
          .thenReturn(new SyncResult(10, 3, 5, 1, 1, List.of("dup")));

      mockMvc.perform(post("/admin/ldap/sync"))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.code").value(SUCCESS_CODE))
          .andExpect(jsonPath("$.data.totalProcessed").value(10))
          .andExpect(jsonPath("$.data.created").value(3));
    }
  }

  @Nested
  @DisplayName("GET /admin/ldap/sync/status")
  class GetStatus {

    @Test
    @DisplayName("should return 200 when status query succeeds")
    void should_return_200_when_status_query_succeeds() throws Exception {
      mockMvc.perform(get("/admin/ldap/sync/status"))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.code").value(SUCCESS_CODE))
          .andExpect(jsonPath("$.data.status").value("IDLE"));
    }
  }

  @Nested
  @DisplayName("GET /admin/ldap/sync/logs")
  class GetLogs {

    @Test
    @DisplayName("should return 200 with empty history initially")
    void should_return_200_with_empty_history_initially() throws Exception {
      mockMvc.perform(get("/admin/ldap/sync/logs"))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.code").value(SUCCESS_CODE))
          .andExpect(jsonPath("$.data").isArray());
    }
  }
}
