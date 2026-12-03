package com.njydsz.literule.web.controller;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.njydsz.common.audit.enums.AuditAction;
import com.njydsz.common.auth.annotation.AuthApiPermission;
import com.njydsz.common.base.api.ApiVersion;
import com.njydsz.common.core.code.YdszResultCode;
import com.njydsz.common.core.response.YdszResponse;
import com.njydsz.common.exception.custom.BusinessException;
import com.njydsz.common.locales.util.I18n;
import com.njydsz.common.util.date.DateUtils;
import com.njydsz.common.util.diff.FieldDiff;
import com.njydsz.common.web.support.ControllerFallbackSupport;
import com.njydsz.literule.domain.vo.AuditLogEntryVO;
import com.njydsz.literule.server.audit.RuleAuditLogService;

/**
 * 规则审计日志查询接口（P3-5）
 *
 * <p>暴露 {@link RuleAuditLogService} 的多维查询能力，支持按规则编码、操作人、 操作类型、时间范围查询审计日志，以及查询最近审计记录。
 *
 * <h3>接口列表</h3>
 *
 * <ul>
 *   <li>{@code GET /ruleEngine/audit/recent} - 查询最近审计日志
 *   <li>{@code GET /ruleEngine/audit/byRule/{ruleCode}} - 按规则编码查询
 *   <li>{@code GET /ruleEngine/audit/byOperator} - 按操作人查询
 *   <li>{@code GET /ruleEngine/audit/byAction} - 按操作类型查询
 *   <li>{@code GET /ruleEngine/audit/byTimeRange} - 按时间范围查询
 * </ul>
 *
 * @author ydsz-team
 * @since 26.10.01
 */
@ApiVersion("26.10.01")
@Slf4j
@RestController
@RequestMapping("/literule/audit")
@RequiredArgsConstructor
@ConditionalOnBean(RuleAuditLogService.class)
@Tag(name = "规则审计日志", description = "P3-5 规则操作审计日志查询 API")
@AuthApiPermission(apiCodes = "rule:audit-log:list")
public class RuleAuditLogController {
    /** 集合初始容量 */
    private static final int COLLECTION_CAPACITY = 16;
    private static final int CHANGE_MAP_INITIAL_CAPACITY = 4;


    /** 审计日志查询默认条数 */
  private static final int DEFAULT_LIMIT = 50;

  /** 审计日志查询条数上限（常规接口） */
  private static final int MAX_LIMIT_200 = 200;

  /** 审计日志查询条数上限（明细接口） */
  private static final int MAX_LIMIT_500 = 500;

  private final RuleAuditLogService auditLogService;

  /** Controller 降级与参数解析支持 */
  private final ControllerFallbackSupport fallbackSupport;

  /**
   * 查询最近的审计日志
   *
   * @param limit 返回条数（默认 50，最大 200）
   * @return 审计日志列表（按时间倒序）
   */
  @GetMapping("/recent")
  @Operation(summary = "查询最近审计日志", description = "返回最近 N 条审计日志，按时间倒序排列")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public YdszResponse<List<AuditLogEntryVO>> recent(
      @RequestParam(value = "limit", defaultValue = "50") int limit) {
    if (limit <= 0 || limit > MAX_LIMIT_200) {
      limit = DEFAULT_LIMIT;
    }
    return YdszResponse.success(
        auditLogService.queryRecent(limit).stream().map(this::toAuditLogVO).toList());
  }

  /**
   * 按规则编码查询审计日志
   *
   * @param ruleCode 规则编码
   * @param limit 返回条数（默认 50，最大 200）
   * @return 审计日志列表
   */
  @GetMapping("/by-rule/{ruleCode}")
  @Operation(summary = "按规则编码查询审计日志", description = "返回指定规则的全生命周期操作记录")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public YdszResponse<List<AuditLogEntryVO>> byRuleCode(
      @PathVariable String ruleCode,
      @RequestParam(value = "limit", defaultValue = "50") int limit) {
    if (limit <= 0 || limit > MAX_LIMIT_200) {
      limit = DEFAULT_LIMIT;
    }
    return YdszResponse.success(
        auditLogService.queryByRuleCode(ruleCode, limit).stream().map(this::toAuditLogVO).toList());
  }

  /**
   * 按操作人查询审计日志
   *
   * @param operator 操作人（工号/SSO 用户名）
   * @param limit 返回条数（默认 50，最大 200）
   * @return 审计日志列表
   */
  @GetMapping("/by-operator")
  @Operation(summary = "按操作人查询审计日志", description = "返回指定操作人的审计日志")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public YdszResponse<List<AuditLogEntryVO>> byOperator(
      @RequestParam("operator") String operator,
      @RequestParam(value = "limit", defaultValue = "50") int limit) {
    if (limit <= 0 || limit > MAX_LIMIT_200) {
      limit = DEFAULT_LIMIT;
    }
    return YdszResponse.success(
        auditLogService.queryByOperator(operator, limit).stream().map(this::toAuditLogVO).toList());
  }

  /**
   * 按操作类型查询审计日志
   *
   * @param action 操作类型（CREATE / UPDATE / DELETE / IMPORT / EXPORT / ENABLE / DISABLE / APPROVE /
   *     REJECT / RESTORE / OTHER 等）
   * @param limit 返回条数（默认 50，最大 200）
   * @return 审计日志列表
   */
  @GetMapping("/by-action")
  @Operation(summary = "按操作类型查询审计日志", description = "返回指定操作类型的审计日志")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public YdszResponse<List<AuditLogEntryVO>> byAction(
      @RequestParam("action") String action,
      @RequestParam(value = "limit", defaultValue = "50") int limit) {
    if (limit <= 0 || limit > MAX_LIMIT_200) {
      limit = DEFAULT_LIMIT;
    }
    AuditAction auditAction =
        fallbackSupport.orNull(
            () -> AuditAction.valueOf(action.toUpperCase()), "参数非法, 返回校验失败");
    if (auditAction == null) {
      throw BusinessException.builder()
          .resultCode(YdszResultCode.VALIDATION_FAILED)
          .message(
              "Invalid action type: "
                  + action
                  + ", valid values: CREATE / UPDATE / DELETE / IMPORT / EXPORT / ENABLE / DISABLE / APPROVE / "
                  + "REJECT / RESET / LOCK / UNLOCK / BACKUP / RESTORE / SYNC / CLEAN / OTHER")
          .build();
    }
    return YdszResponse.success(
        auditLogService.queryByAction(auditAction, limit).stream()
            .map(this::toAuditLogVO)
            .toList());
  }

  /**
   * 按时间范围查询审计日志
   *
   * @param startTime 开始时间（ISO 格式，如 2026-07-01T00:00:00）
   * @param endTime 结束时间（ISO 格式）
   * @param limit 返回条数（默认 50，最大 500）
   * @return 审计日志列表
   */
  @GetMapping("/by-time-range")
  @Operation(summary = "按时间范围查询审计日志", description = "返回指定时间范围内的审计日志")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public YdszResponse<List<AuditLogEntryVO>> byTimeRange(
      @RequestParam("startTime") String startTime,
      @RequestParam("endTime") String endTime,
      @RequestParam(value = "limit", defaultValue = "50") int limit) {
    if (limit <= 0 || limit > MAX_LIMIT_500) {
      limit = DEFAULT_LIMIT;
    }
    final int queryLimit = limit;
    List<AuditLogEntryVO> entries =
        fallbackSupport.orNull(
            () -> {
              LocalDateTime start = DateUtils.parseIso(startTime);
              LocalDateTime end = DateUtils.parseIso(endTime);
              return auditLogService.queryByTimeRange(start, end, queryLimit).stream()
                  .map(this::toAuditLogVO)
                  .toList();
            },
            "[LiteRule] 审计日志查询失败: startTime=" + startTime + ", endTime=" + endTime);
    if (entries == null) {
      // 不把异常消息返回给客户端：可能含内部解析细节
      throw BusinessException.builder()
          .resultCode(YdszResultCode.VALIDATION_FAILED)
          .message(I18n.message("literule.audit.log.time.format.invalid"))
          .build();
    }
    return YdszResponse.success(entries);
  }

  /** AuditLogEntry → AuditLogEntryVO 转换 */
  private AuditLogEntryVO toAuditLogVO(RuleAuditLogService.AuditLogEntry e) {
    AuditLogEntryVO vo = new AuditLogEntryVO();
    vo.setId(e.getId());
    vo.setRuleCode(e.getRuleCode());
    vo.setRuleName(e.getRuleName());
    vo.setAction(e.getAction() != null ? e.getAction().name() : null);
    vo.setOperator(e.getOperator());
    vo.setSource(e.getSource());
    vo.setChangeDesc(e.getChangeDesc());
    vo.setBeforeSnapshot(e.getBeforeSnapshot());
    vo.setAfterSnapshot(e.getAfterSnapshot());
    if (e.getDiffReport() != null && e.getDiffReport().hasChanges()) {
      Map<String, Object> diffs = new LinkedHashMap<>(COLLECTION_CAPACITY);
      for (FieldDiff fd : e.getDiffReport().getDiffs()) {
        Map<String, String> change = new LinkedHashMap<>(CHANGE_MAP_INITIAL_CAPACITY);
        change.put("old", fd.getOldValue());
        change.put("new", fd.getNewValue());
        diffs.put(fd.getFieldLabel(), change);
      }
      vo.setFieldDiffs(diffs);
    }
    vo.setResult(e.getResult() != null ? e.getResult().name() : null);
    vo.setErrorMessage(e.getErrorMessage());
    vo.setCreatedAt(e.getCreatedAt());
    return vo;
  }
}
