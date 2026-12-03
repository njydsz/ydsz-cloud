package com.njydsz.common.socket.admin;

import java.util.HashMap;
import java.util.Map;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.njydsz.common.auth.annotation.AuthApiPermission;
import com.njydsz.common.auth.constant.PermissionCodes;
import com.njydsz.common.core.response.YdszResponse;
import com.njydsz.common.locales.util.I18n;
import com.njydsz.common.socket.handler.WebSocketMessageDispatcher;
import com.njydsz.common.socket.metric.WebSocketMetrics;
import com.njydsz.common.socket.push.PushResult;
import com.njydsz.common.socket.push.RealtimePushTemplate;
import com.njydsz.common.socket.session.LocalSessionRegistry;

/**
 * WebSocket 运维诊断 REST Admin API（UX-002）。
 *
 * <p>提供运行时 Session 管理与推送诊断能力：
 *
 * <ul>
 *   <li>GET /admin/ws/stats — 模块实时统计（在线 Session 数、分发器注册数、推送漏斗快照）
 *   <li>GET /admin/ws/sessions?userId={userId} — 查询指定用户的本地 Session 列表
 *   <li>DELETE /admin/ws/sessions/{sessionId} — 强制断开指定 Session
 *   <li>POST /admin/ws/push/direct — 管理端强制推送到指定用户（运维抢救通道，绕过常规业务过滤）
 *   <li>GET /admin/ws/ping — 简易健康检查
 * </ul>
 *
 * <p>鉴权：本 Controller 端点仅应在内网/运维网关后暴露；生产部署建议在外层网关加 BA 鉴权或限流。
 *
 * <p>条件装配：仅在 classpath 存在 Spring Web（{@code RestController} 可见）时装配，避免引入无 web
 * 能力的模块时出错。
 *
 * @author ydsz-team
 * @since 26.09.20
 */
@Slf4j
@RestController
@RequestMapping("/admin/ws")
@Data
@Tag(name = "ws-admin", description = "WebSocket 运维诊断 API（Session 管理/推送诊断）")
public class WebSocketAdminController {

  @Autowired
  private RealtimePushTemplate pushTemplate;

  @Autowired
  private LocalSessionRegistry sessionRegistry;

  /** C→S 消息分发器（可选，仅在 ydsz.websocket.c2s.enabled=true 时可用） */
  @Autowired(required = false)
  private WebSocketMessageDispatcher messageDispatcher;

  @Autowired
  private WebSocketMetrics webSocketMetrics;

  /**
   * 模块实时统计（UX-002 /admin/ws/stats）。
   *
   * @return Map 形式统计数据，直接序列化为 JSON 返回
   */
    @AuthApiPermission(apiCodes = PermissionCodes.SOCKET_ADMIN_VIEW)
  @GetMapping("/stats")
  @Operation(summary = "模块实时统计")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public YdszResponse<Map<String, Object>> stats() {
    Map<String, Object> result = new HashMap<>(16);
    result.put("sessionCount", sessionRegistry.getTotalSessionCount());
    result.put("handlerCount", messageDispatcher != null ? messageDispatcher.getHandlerCount() : 0);
    if (webSocketMetrics != null) {
      Map<String, Long> funnel = new HashMap<>(16);
      funnel.put("pushedTotal", webSocketMetrics.getFunnelPushedTotal());
      funnel.put("filterDrop", webSocketMetrics.getFunnelFilterDrop());
      funnel.put("dedupHit", webSocketMetrics.getFunnelDedupHit());
      funnel.put("backoff", webSocketMetrics.getFunnelBackoff());
      funnel.put("retryEnqueued", webSocketMetrics.getFunnelRetryEnqueued());
      funnel.put("retryFlushed", webSocketMetrics.getFunnelRetryFlushed());
      funnel.put("deadLetter", webSocketMetrics.getFunnelDeadLetter());
      funnel.put("ackReceived", webSocketMetrics.getAckReceived());
      funnel.put("ackTimeout", webSocketMetrics.getAckTimeout());
      result.put("funnel", funnel);
    }
    return YdszResponse.success(result);
  }

  /**
   * 查询指定用户本地 Session（UX-002 /admin/ws/sessions?userId={userId}）。
   *
   * @param userId 目标用户 ID
   * @return 本地 Session 快照映射
   */
    @AuthApiPermission(apiCodes = PermissionCodes.SOCKET_ADMIN_VIEW)
  @GetMapping("/sessions")
  @Operation(summary = "查询指定用户本地 Session")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public YdszResponse<Map<String, Object>> sessions(@RequestParam String userId) {
    Map<String, Object> result = new HashMap<>(8);
    result.put("userId", userId);
    result.put("sessions", sessionRegistry.getAllSessions());
    return YdszResponse.success(result);
  }

  /**
   * 强制断开指定 Session（UX-002 /admin/ws/sessions/{sessionId}）。
   *
   * @param sessionId STOMP Session ID
   * @return 操作结果
   */
    @AuthApiPermission(apiCodes = PermissionCodes.SOCKET_ADMIN_CONTROL)
  @DeleteMapping("/sessions/{sessionId}")
  @Operation(summary = "强制断开指定 Session")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public YdszResponse<Map<String, Object>> killSession(@PathVariable String sessionId) {
    Map<String, Object> result = new HashMap<>(8);
    try {
      boolean unregistered = sessionRegistry.unregisterSession(sessionId);
      if (unregistered) {
        result.put("success", true);
        result.put("sessionId", sessionId);
        result.put("message", I18n.message("common.ws.session.disconnected"));
      } else {
        result.put("success", false);
        result.put("error", I18n.message("common.ws.session.not.found"));
      }
    } catch (Exception e) {
      log.error("[WS-Admin] 断开会话失败 sessionId={}", sessionId, e);
      result.put("success", false);
      // 不把 e.getMessage() 返回给管理端：可能含内部类名/路径
      result.put("error", I18n.message("common.ws.session.disconnect.failed"));
    }
    return YdszResponse.success(result);
  }

  /**
   * 管理端强制推送到指定用户（UX-002 /admin/ws/push/direct）。 绕过业务过滤链，便于紧急通知。
   *
   * @param userId 目标用户 ID
   * @param type 消息类型
   * @param payload 消息体（JSON 字符串）
   * @return 推送结果
   */
    @AuthApiPermission(apiCodes = PermissionCodes.SOCKET_ADMIN_CONTROL)
  @PostMapping("/push/direct")
  @Operation(summary = "管理端强制推送到指定用户")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public YdszResponse<Map<String, Object>> directPush(
      @RequestParam String userId,
      @RequestParam String type,
      @RequestParam String payload) {
    Map<String, Object> result = new HashMap<>(8);
    try {
      PushResult pr = pushTemplate.pushToUserWithResult(userId, type, payload);
      result.put("success", pr.success());
      result.put("messageId", pr.messageId());
      if (!pr.success()) {
        result.put("errorCode", pr.errorCode());
        result.put("errorMessage", pr.errorMessage());
      }
    } catch (Exception e) {
      result.put("success", false);
      log.error("[WS-Admin] 强制推送失败 userId={}", userId, e);
      // 不把 e.getMessage() 返回给管理端：可能含内部类名/路径
      result.put("error", I18n.message("common.ws.push.direct.failed"));
    }
    return YdszResponse.success(result);
  }

  /**
   * 健康检查端点（与 Spring Actuator 兼容的简易 ping）。
   *
   * @return HTTP 200 + 简易状态
   */
  @GetMapping("/ping")
  @Operation(summary = "健康检查")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public ResponseEntity<String> ping() {
    return ResponseEntity.ok("pong");
  }
}
