package com.njydsz.agent.web.controller;

import java.util.List;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.njydsz.agent.domain.enums.AgentExceptionCode;
import com.njydsz.agent.server.agent.AgentFacade;
import com.njydsz.agent.server.agent.HumanApprovalService;
import com.njydsz.agent.server.agent.HumanApprovalService.ApprovalRequest;
import com.njydsz.common.audit.annotation.Audit;
import com.njydsz.common.audit.enums.AuditAction;
import com.njydsz.common.audit.enums.AuditType;
import com.njydsz.common.auth.annotation.AuthApiPermission;
import com.njydsz.common.auth.constant.PermissionCodes;
import com.njydsz.common.base.api.ApiVersion;
import com.njydsz.common.core.response.YdszResponse;
import com.njydsz.common.safe.idempotent.annotation.Idempotent;

/**
 * Human-in-the-Loop 人工审批 REST API Controller。
 *
 * <p>提供 Agent 执行过程中"高风险操作需人工审批"场景下的审批管理接口，是 Agent 安全合规的关键环节：
 *
 * <ul>
 *   <li>{@code GET /agent/approvals/pending} - 列出所有待审批请求
 *   <li>{@code GET /agent/approvals/{id}} - 获取审批请求详情
 *   <li>{@code POST /agent/approvals/{id}/approve} - 审批通过
 *   <li>{@code POST /agent/approvals/{id}/reject} - 审批拒绝
 * </ul>
 *
 * <h3>典型场景</h3>
 *
 * <ul>
 *   <li>Agent 准备执行"删除线上数据"等高危操作时，触发人工审批
 *   <li>Agent 准备调用"对外发送通知"等敏感工具时，需管理员确认
 *   <li>Agent 生成的对外内容（如公告/合同）需人工 review 后才能发出
 * </ul>
 *
 * <h3>核心能力</h3>
 *
 * <ul>
 *   <li>待审批列表查询：供审批人工作台展示
 *   <li>审批通过/拒绝：触发 {@link HumanApprovalService} 通知 Agent 继续/中止执行
 *   <li>审批意见记录：审批人可填写 comment 留痕
 * </ul>
 *
 * <h3>安全与稳定性</h3>
 *
 * <ul>
 *   <li>所有写操作均加 {@link Idempotent} 防重（5s TTL）
 *   <li>所有写操作均加 {@link Audit} 异步落库审计日志（操作人 + 审批结果留痕）
 *   <li>已审批/已拒绝的请求二次调用会返回 error（{@code Approval not found or already resolved}）
 * </ul>
 *
 * @author ydsz-team
 * @since 26.10.01
 */
@Slf4j
@ApiVersion("26.10.01")
@RestController
@RequestMapping("/agent/approvals")
@RequiredArgsConstructor
public class HumanApprovalController {

  /** 人工审批服务（封装审批请求的增删改查 + Agent 通知） */
  private final HumanApprovalService approvalService;

  /** Agent 应用门面（用于暂停模式下恢复执行） */
  private final AgentFacade agentFacade;

  /**
   * 列出所有待审批请求。
   *
   * <p>返回状态为 PENDING 的所有审批请求（按创建时间倒序），供审批人工作台展示。 已审批/已拒绝的请求不在此接口返回。
   *
   * @return 统一响应结果，data 为 {@link ApprovalRequest} 列表
   */
  @AuthApiPermission(apiCodes = PermissionCodes.AGENT_APPROVAL_VIEW)
  @Audit(
      module = "人工审批",
      type = AuditType.OPERATION,
      action = AuditAction.QUERY,
      content = "'listPending'")
  @Operation(summary = "列出待审批请求")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @GetMapping("/pending")
  public YdszResponse<List<ApprovalRequest>> listPending() {
    return YdszResponse.success(approvalService.listPending());
  }

  /**
   * 获取审批请求详情。
   *
   * @param id 审批请求 ID
   * @return 统一响应结果，data 为审批请求详情；不存在时返回 error 响应
   */
  @AuthApiPermission(apiCodes = PermissionCodes.AGENT_APPROVAL_VIEW)
  @Audit(
      module = "人工审批",
      type = AuditType.OPERATION,
      action = AuditAction.QUERY,
      content = "'getApproval: ' + #id")
  @Operation(summary = "获取审批请求详情")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @GetMapping("/{id}")
  public YdszResponse<ApprovalRequest> getApproval(@PathVariable String id) {
    ApprovalRequest request = approvalService.getApproval(id);
    if (request == null) {
      return YdszResponse.error(AgentExceptionCode.AGENT_NOT_FOUND, "Approval not found: " + id);
    }
    return YdszResponse.success(request);
  }

  /**
   * 审批通过。
   *
   * <p>将指定 ID 的审批请求标记为 APPROVED，并通过 {@link HumanApprovalService} 通知对应的 Agent 继续执行。已审批/已拒绝的请求二次调用会返回
   * error。
   *
   * @param id 审批请求 ID
   * @param approver 审批人标识（可选，建议从当前用户上下文获取）
   * @param comment 审批意见（可选）
   * @return 统一响应结果，data 为 true 表示审批成功；false 表示请求不存在或已处理
   */
  @AuthApiPermission(apiCodes = PermissionCodes.AGENT_APPROVAL_ACT)
  @Audit(
      module = "人工审批",
      type = AuditType.OPERATION,
      action = AuditAction.APPROVE,
      content = "'approve'")
  @Idempotent(key = "ydsz:agent:HumanApprovalController:approve:lock", ttlSeconds = 5)
  @Operation(summary = "审批通过")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @PostMapping("/{id}/approve")
  public YdszResponse<Boolean> approve(
      @PathVariable String id,
      @RequestParam(required = false) String approver,
      @RequestParam(required = false) String comment) {
    log.info("[HumanApproval] 审批通过: id={}, approver={}", id, approver);
    boolean result = approvalService.approve(id, approver, comment);
    if (!result) {
      return YdszResponse.error(
          AgentExceptionCode.AGENT_NOT_FOUND, "Approval not found or already resolved: " + id);
    }
    // 暂停模式：触发执行器恢复（非暂停模式下检查点不存在，resume 返回 null 为正常降级）
    agentFacade.resume(id, true);
    return YdszResponse.success(true);
  }

  /**
   * 审批拒绝。
   *
   * <p>将指定 ID 的审批请求标记为 REJECTED，并通过 {@link HumanApprovalService} 通知对应的 Agent
   * 中止执行或走预设的拒绝分支。已审批/已拒绝的请求二次调用会返回 error。
   *
   * @param id 审批请求 ID
   * @param approver 审批人标识（可选）
   * @param comment 拒绝原因/意见（可选，建议必填便于审计追溯）
   * @return 统一响应结果，data 为 true 表示拒绝成功；false 表示请求不存在或已处理
   */
  @AuthApiPermission(apiCodes = PermissionCodes.AGENT_APPROVAL_ACT)
  @Audit(
      module = "人工审批",
      type = AuditType.OPERATION,
      action = AuditAction.REJECT,
      content = "'reject'")
  @Idempotent(key = "ydsz:agent:HumanApprovalController:reject:lock", ttlSeconds = 5)
  @Operation(summary = "审批拒绝")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @PostMapping("/{id}/reject")
  public YdszResponse<Boolean> reject(
      @PathVariable String id,
      @RequestParam(required = false) String approver,
      @RequestParam(required = false) String comment) {
    log.info("[HumanApproval] 审批拒绝: id={}, approver={}, reason={}", id, approver, comment);
    boolean result = approvalService.reject(id, approver, comment);
    if (!result) {
      return YdszResponse.error(
          AgentExceptionCode.AGENT_NOT_FOUND, "Approval not found or already resolved: " + id);
    }
    // 暂停模式：触发执行器中止（非暂停模式下检查点不存在，resume 返回 null 为正常降级）
    agentFacade.resume(id, false);
    return YdszResponse.success(true);
  }
}
