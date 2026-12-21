package com.njydsz.userinfo.web.controller;

import java.util.List;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.njydsz.common.auth.annotation.AuthApiPermission;
import com.njydsz.common.auth.constant.PermissionCodes;
import com.njydsz.common.base.api.ApiVersion;
import com.njydsz.common.core.response.YdszResponse;
import com.njydsz.userinfo.server.auth.LdapSyncCoordinator;
import com.njydsz.userinfo.server.auth.LdapSyncCoordinator.SyncLogVO;
import com.njydsz.userinfo.server.auth.LdapSyncCoordinator.SyncResultVO;
import com.njydsz.userinfo.server.auth.LdapSyncCoordinator.SyncStatusVO;

/**
 * LDAP/AD 组织架构同步管理端 API。
 *
 * <p>提供手动触发同步、查询同步状态、查询同步历史的能力，供管理员在后台管理系统中使用。
 *
 * <p><b>接口路径：</b>{@code /api/admin/ldap/sync}
 *
 * <p><b>启用条件：</b>{@code ydsz.userinfo.ldap.sync.enabled=true}。
 *
 * <p><b>职责边界</b>：同步状态机与审计由 server 层 {@link LdapSyncCoordinator} 承担，
 * 本控制器仅做委托；异常统一交全局 advice 处理。
 *
 * @author ydsz-team
 * @since 26.10.01
 */
@Slf4j
@ApiVersion("26.10.01")
@RestController
@RequestMapping("/admin/ldap/sync")
@ConditionalOnProperty(prefix = "ydsz.userinfo.ldap.sync", name = "enabled", havingValue = "true")
@RequiredArgsConstructor
@Tag(name = "LDAP 同步管理", description = "LDAP/AD 组织架构同步触发、状态查询、历史记录")
public class LdapSyncController {

  private final LdapSyncCoordinator ldapSyncCoordinator;

  /**
   * 手动触发 LDAP 同步。
   *
   * <p>执行完整的部门 + 用户同步流程。同步过程中会通过分布式锁防止并发执行。
   *
   * @return 同步结果（包含处理总数、新增、更新、停用、失败数）
   */
  @AuthApiPermission(apiCodes = PermissionCodes.USERINFO_ADMIN_LDAP)
  @PostMapping
  @Operation(summary = "手动触发 LDAP 同步")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public YdszResponse<SyncResultVO> triggerSync() {
    log.info("Manual LDAP sync triggered via API");
    return YdszResponse.success(ldapSyncCoordinator.trigger());
  }

  /**
   * 查询当前同步状态。
   *
   * @return 同步状态（IDLE/RUNNING/COMPLETED/FAILED + 时间戳）
   */
  @AuthApiPermission(apiCodes = PermissionCodes.USERINFO_ADMIN_LDAP)
  @GetMapping("/status")
  @Operation(summary = "查询同步状态")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public YdszResponse<SyncStatusVO> getStatus() {
    return YdszResponse.success(ldapSyncCoordinator.getStatus());
  }

  /**
   * 查询同步历史记录。
   *
   * <p>返回最近若干次同步的记录，按时间倒序排列。
   *
   * @return 同步历史列表
   */
  @AuthApiPermission(apiCodes = PermissionCodes.USERINFO_ADMIN_LDAP)
  @GetMapping("/logs")
  @Operation(summary = "查询同步历史")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public YdszResponse<List<SyncLogVO>> getLogs() {
    return YdszResponse.success(ldapSyncCoordinator.getHistory());
  }
}
