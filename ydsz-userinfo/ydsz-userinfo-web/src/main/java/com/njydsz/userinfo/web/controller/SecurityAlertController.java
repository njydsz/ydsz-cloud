package com.njydsz.userinfo.web.controller;

import java.util.List;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.RequiredArgsConstructor;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.njydsz.common.auth.annotation.AuthApiPermission;
import com.njydsz.common.base.api.ApiVersion;
import com.njydsz.common.core.response.PageResponse;
import com.njydsz.common.core.response.YdszResponse;
import com.njydsz.common.locales.util.I18n;
import com.njydsz.common.web.support.ControllerFallbackSupport;
import com.njydsz.userinfo.domain.alert.SecurityAlert;
import com.njydsz.userinfo.domain.query.SecurityAlertPageQuery;
import com.njydsz.userinfo.server.alert.SecurityAlertService;

/**
 * 安全告警管理 Controller。
 *
 * <p>为管理员提供安全告警的查询和处理接口，包括：
 *
 * <ul>
 *   <li>分页查询告警列表（支持按状态、风险等级、时间范围过滤）</li>
 *   <li>确认/忽略告警</li>
 *   <li>获取待处理告警数量统计</li>
 * </ul>
 *
 * <p><b>接口路径：</b>{@code /api/admin/security/alerts}
 *
 * <p><b>权限要求：</b>所有接口需 {@code admin:security:alert} 权限。
 *
 * @author ydsz-team
 * @since 26.10.01
 */
@ApiVersion("26.10.01")
@RestController
@RequestMapping("/admin/security/alerts")
@RequiredArgsConstructor
@Tag(name = "安全告警管理", description = "安全告警查询与处理")
@Validated
public class SecurityAlertController {

  /** 分页查询每页大小上限 */
  private static final int MAX_PAGE_SIZE = 100;

  private final SecurityAlertService alertService;
  private final ControllerFallbackSupport fallbackSupport;

  /**
   * 分页查询安全告警列表。
   *
   * @param query 分页查询参数（status / riskLevel / start / end / pageNum / pageSize）
   * @return 分页告警列表
   */
  @GetMapping
  @AuthApiPermission(apiCodes = "admin:security:alert")
  @Operation(summary = "分页查询安全告警")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public YdszResponse<PageResponse<List<SecurityAlert>>> pageAlerts(
      @Valid SecurityAlertPageQuery query) {
    // 限制每页大小上限
    if (query.getPageSize() > MAX_PAGE_SIZE) {
      query.setPageSize(MAX_PAGE_SIZE);
    }
    return YdszResponse.success(alertService.pageAlerts(query));
  }

  /**
   * 获取待处理的告警列表。
   *
   * @param riskLevel 风险等级过滤（可为空）
   * @param limit 数量限制（默认 50，上限 {@link #MAX_PAGE_SIZE}）
   * @return 待处理告警列表
   */
  @GetMapping("/pending")
  @AuthApiPermission(apiCodes = "admin:security:alert")
  @Operation(summary = "获取待处理告警")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public YdszResponse<List<SecurityAlert>> getPendingAlerts(
      @RequestParam(required = false) String riskLevel,
      @RequestParam(defaultValue = "50") @Min(1) @Max(MAX_PAGE_SIZE) int limit) {
    SecurityAlert.RiskLevel riskLevelEnum = null;
    if (riskLevel != null && !riskLevel.isBlank()) {
      // 忽略无效的风险等级值
      riskLevelEnum = fallbackSupport.orNull(
          () -> SecurityAlert.RiskLevel.valueOf(riskLevel.toUpperCase()),
          I18n.message(
              "userinfo.SecurityAlert.忽略无效的风险等级值.riskLevel=", new Object[]{riskLevel}));
    }
    return YdszResponse.success(alertService.findPendingAlerts(riskLevelEnum, limit));
  }

  /**
   * 确认告警（将状态更新为 ACKNOWLEDGED）。
   *
   * @param id 告警 ID
   * @param note 处理备注（可选）
   * @return 操作结果
   */
  @PutMapping("/{id}/acknowledge")
  @AuthApiPermission(apiCodes = "admin:security:alert")
  @Operation(summary = "确认告警")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public YdszResponse<Boolean> acknowledgeAlert(
      @PathVariable String id,
      @RequestParam(required = false) String note) {
    return YdszResponse.success(
        alertService.updateStatus(id, SecurityAlert.AlertStatus.ACKNOWLEDGED, note));
  }

  /**
   * 处理完成告警（将状态更新为 RESOLVED）。
   *
   * @param id 告警 ID
   * @param note 处理备注（可选）
   * @return 操作结果
   */
  @PutMapping("/{id}/resolve")
  @AuthApiPermission(apiCodes = "admin:security:alert")
  @Operation(summary = "处理完成告警")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public YdszResponse<Boolean> resolveAlert(
      @PathVariable String id,
      @RequestParam(required = false) String note) {
    return YdszResponse.success(
        alertService.updateStatus(id, SecurityAlert.AlertStatus.RESOLVED, note));
  }

  /**
   * 忽略告警（将状态更新为 IGNORED）。
   *
   * @param id 告警 ID
   * @param note 忽略原因（可选）
   * @return 操作结果
   */
  @PutMapping("/{id}/ignore")
  @AuthApiPermission(apiCodes = "admin:security:alert")
  @Operation(summary = "忽略告警")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public YdszResponse<Boolean> ignoreAlert(
      @PathVariable String id,
      @RequestParam(required = false) String note) {
    return YdszResponse.success(
        alertService.updateStatus(id, SecurityAlert.AlertStatus.IGNORED, note));
  }
}
