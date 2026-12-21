package com.njydsz.userinfo.server.auth;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import com.njydsz.userinfo.server.auth.LdapOrgSyncService.SyncResult;

/**
 * LDAP 同步状态协调器（ydsz-userinfo-server）。
 *
 * <p>承担 LDAP 手动/定时同步的<b>状态机与审计</b>职责：维护当前同步状态（IDLE/RUNNING/COMPLETED/FAILED）、
 * 最近若干次同步历史，并在同步失败时记录失败状态后原样抛出异常。
 *
 * <p><b>分层说明</b>：此前状态与审计逻辑内嵌在 web 层 {@code LdapSyncController} 中，导致 Controller
 * 必须以 try-catch 记录失败审计（违反「Controller 不写错误处理」红线）。本协调器将该职责下沉到
 * server 层，使 Controller 仅做委托，异常统一交全局 advice 处理。
 *
 * <p><b>启用条件：</b>{@code ydsz.userinfo.ldap.sync.enabled=true}。
 *
 * @author ydsz-team
 * @since 26.12.21
 */
@Slf4j
@Service
@ConditionalOnProperty(prefix = "ydsz.userinfo.ldap.sync", name = "enabled", havingValue = "true")
@RequiredArgsConstructor
public class LdapSyncCoordinator {

  /** 最大保留的同步历史记录数。 */
  private static final int MAX_HISTORY_SIZE = 50;

  /** 状态：空闲。 */
  private static final String STATUS_IDLE = "IDLE";

  /** 状态：运行中。 */
  private static final String STATUS_RUNNING = "RUNNING";

  /** 状态：已完成。 */
  private static final String STATUS_COMPLETED = "COMPLETED";

  /** 状态：失败。 */
  private static final String STATUS_FAILED = "FAILED";

  /** 历史记录状态：成功。 */
  private static final String LOG_SUCCESS = "SUCCESS";

  /** 历史记录状态：失败。 */
  private static final String LOG_FAILED = "FAILED";

  private final LdapOrgSyncService ldapOrgSyncService;

  /** 同步历史记录（线程安全）。 */
  private final List<SyncLogVO> syncHistory = new CopyOnWriteArrayList<>();

  /** 当前同步状态。 */
  private volatile SyncStatusVO currentStatus = new SyncStatusVO(STATUS_IDLE, null, null);

  /**
   * 触发一次完整 LDAP 同步并记录审计。
   *
   * <p>流程：置 RUNNING → 执行同步 → 成功则记录 SUCCESS 历史并置 COMPLETED；
   * 失败则记录错误日志、记录 FAILED 历史并置 FAILED 后原样抛出，交由全局异常处理器统一响应。
   *
   * @return 同步结果视图
   */
  public SyncResultVO trigger() {
    LocalDateTime startTime = LocalDateTime.now();
    currentStatus = new SyncStatusVO(STATUS_RUNNING, startTime, null);
    try {
      SyncResult result = ldapOrgSyncService.syncAll();
      SyncResultVO resultVO =
          new SyncResultVO(
              result.totalProcessed(),
              result.created(),
              result.updated(),
              result.deactivated(),
              result.failed(),
              result.errors());

      addSyncLog(LOG_SUCCESS, resultVO);
      currentStatus = new SyncStatusVO(STATUS_COMPLETED, startTime, LocalDateTime.now());
      return resultVO;
    } catch (RuntimeException e) {
      log.error("LDAP sync failed: {}", e.getMessage(), e);
      currentStatus = new SyncStatusVO(STATUS_FAILED, startTime, LocalDateTime.now());
      addSyncLog(LOG_FAILED, null);
      throw e;
    }
  }

  /**
   * 查询当前同步状态。
   *
   * @return 当前状态（含起止时间戳）
   */
  public SyncStatusVO getStatus() {
    return currentStatus;
  }

  /**
   * 查询同步历史记录。
   *
   * @return 最近 {@value #MAX_HISTORY_SIZE} 次同步记录，按时间倒序
   */
  public List<SyncLogVO> getHistory() {
    return new ArrayList<>(syncHistory);
  }

  /**
   * 添加一条同步历史记录，超出上限时淘汰最早记录。
   *
   * @param status 同步状态
   * @param result 同步结果（失败时可为 {@code null}）
   */
  private void addSyncLog(String status, SyncResultVO result) {
    syncHistory.add(0, new SyncLogVO(LocalDateTime.now(), status, result));
    if (syncHistory.size() > MAX_HISTORY_SIZE) {
      syncHistory.remove(syncHistory.size() - 1);
    }
  }

  /**
   * 同步状态视图。
   *
   * @param status 状态：IDLE/RUNNING/COMPLETED/FAILED
   * @param startTime 开始时间
   * @param endTime 结束时间
   */
  public record SyncStatusVO(String status, LocalDateTime startTime, LocalDateTime endTime) {}

  /**
   * 同步结果视图。
   *
   * @param totalProcessed 处理总数
   * @param created 新增数
   * @param updated 更新数
   * @param deactivated 停用数
   * @param failed 失败数
   * @param errors 错误详情
   */
  public record SyncResultVO(
      int totalProcessed,
      int created,
      int updated,
      int deactivated,
      int failed,
      List<String> errors) {}

  /**
   * 同步历史记录视图。
   *
   * @param timestamp 执行时间
   * @param status 同步状态
   * @param result 同步结果
   */
  public record SyncLogVO(LocalDateTime timestamp, String status, SyncResultVO result) {}
}
