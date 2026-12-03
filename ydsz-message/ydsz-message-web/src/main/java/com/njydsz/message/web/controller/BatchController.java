package com.njydsz.message.web.controller.batch;


import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import com.njydsz.common.audit.annotation.Audit;
import com.njydsz.common.audit.enums.AuditAction;
import com.njydsz.common.audit.enums.AuditType;
import com.njydsz.common.auth.annotation.AuthApiPermission;
import com.njydsz.common.auth.constant.PermissionCodes;
import com.njydsz.common.base.api.ApiVersion;
import com.njydsz.common.core.code.YdszResultCode;
import com.njydsz.common.core.response.YdszResponse;
import com.njydsz.common.locales.util.I18n;
import com.njydsz.common.locales.util.I18nMessages;
import com.njydsz.common.safe.idempotent.annotation.Idempotent;
import com.njydsz.common.safe.ratelimit.annotation.RateLimit;
import com.njydsz.common.web.support.ControllerFallbackSupport;
import com.njydsz.message.domain.dto.BatchProgressDTO;
import com.njydsz.message.domain.dto.BatchSendRequestDTO;
import com.njydsz.message.domain.vo.MsgBatchVO;
import com.njydsz.message.server.service.SseEmitterService;
import com.njydsz.message.server.service.batch.BatchService;

/**
 * 批量发送（Batch Send）Controller。
 *
 * <p>提供<b>异步批量发送</b>的 HTTP API，是 ydsz-message 处理大量通知的核心入口。 与 {@code
 * MessageController.send}（单条同步发送）不同，批量发送使用独立线程池逐条处理， 适合大批量、低延迟要求的场景（如全员通知、活动推送）。
 *
 * <p><b>接口路径：</b>{@code /api/message/batch/**}
 *
 * <p><b>核心能力：</b>
 *
 * <ul>
 *   <li><b>提交批量任务</b>：{@code POST /send} — 提交 (templateCode + receiverList) 的批量任务，立即返回 batchId
 *   <li><b>查询进度</b>：{@code GET /progress/{batchId}} — 轮询批量任务进度（total / success / failed / skipped /
 *       progressPercent）
 * </ul>
 *
 * <p><b>同步 vs 异步：</b>由 {@code BatchSendRequestDTO.isAsync} 控制（默认 true 异步）：
 *
 * <ul>
 *   <li><b>异步</b>（推荐）：立即返回 batchId，由 {@code BatchSendExecutor} 线程池逐条处理；适合大批量
 *   <li><b>同步</b>：阻塞等待全部完成后返回；适合小批量（≤ 50 条）且要求严格一致性的场景
 * </ul>
 *
 * <p><b>receiverList 模式：</b>所有接收人共享同一模板（同一 content / subject / vars）， 系统按 (userId, contact)
 * 解析每个接收人的发送地址，逐条生成 {@code ydsz_msg_log} 后批量提交到 MQ。
 *
 * <p><b>批次状态机：</b>{@code PENDING → RUNNING → COMPLETED / PARTIAL_FAILED / FAILED}， 由 {@code
 * BatchSendExecutor} 在执行过程中更新。
 *
 * <p><b>典型场景：</b>
 *
 * <ul>
 *   <li>系统维护通知：向全量用户推送维护公告
 *   <li>活动推送：向某标签用户群发活动通知
 *   <li>工资条通知：批量发送工资条详情（敏感数据）
 * </ul>
 *
 * <p><b>多租户隔离：</b>所有批量任务按 {@code tenantId} 隔离，跨租户批次不可见。
 *
 * <p><b>安全特性：</b>
 *
 * <ul>
 *   <li>写接口（submit）启用 {@link Idempotent} 5s 防重（避免重复提交同一批）
 *   <li>写接口（submit）启用 {@link RateLimit} 50 QPS 限流
 *   <li>写接口（submit）启用 {@link Audit} 审计日志（异步持久化）
 *   <li>权限模型：通过 {@code @AuthApiPermission} 校验 {@link PermissionCodes#NOTIF_MESSAGE_SEND} 权限码
 *   <li>大批量发送（receiverList &gt; 10000）建议走异步模式 + 进度轮询，避免 HTTP 超时
 * </ul>
 *
 * @author ydsz-team
 * @since 26.10.01
 * @see com.njydsz.message.server.service.batch.BatchService 批量发送服务
 * @see com.njydsz.message.domain.entity.batch.MsgBatch 批次实体
 */
@Slf4j
@Tag(name = "批量发送", description = "异步批量发送与进度查询")
@ApiVersion("26.10.01")
@RestController
@RequestMapping("/message/batch")
@RequiredArgsConstructor
public class BatchController {

  /** 批量发送服务 */
  private final BatchService batchService;

  /** SSE 发射器服务（P1-E2: 批次进度推送） */
  private final SseEmitterService sseEmitterService;

  /** 国际化消息工具 */
  private final I18nMessages i18nMessages;

  /** Controller 降级与参数解析支持 */
  private final ControllerFallbackSupport fallbackSupport;

  /**
   * 异步批量发送消息。
   *
   * <p>支持 receiverList 模式（统一模板+接收人列表）。 异步模式（isAsync=true，默认）立即返回 batchId，后台处理；
   * 同步模式（isAsync=false）阻塞等待全部发送完成后返回。
   *
   * @param dto 批量发送请求
   * @return 批次实体（含 batchId 与初始状态）
   */
  @Operation(summary = "异步批量发送消息")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @AuthApiPermission(apiCodes = PermissionCodes.NOTIF_MESSAGE_SEND)
  @Idempotent(key = "ydsz:message:batch:submit", ttlSeconds = 5)
  @Audit(
      module = "批量发送",
      type = AuditType.OPERATION,
      action = AuditAction.CREATE,
      content = "'submitBatch'")
  @RateLimit(resource = "message.batch.submitBatch", threshold = 50)
  @PostMapping("/send")
  public YdszResponse<MsgBatchVO> submitBatch(@Valid @RequestBody BatchSendRequestDTO dto) {
    if (dto == null) {
      return YdszResponse.error(YdszResultCode.BAD_REQUEST,
          i18nMessages.resolve("message.batch.param.empty"));
    }
    return YdszResponse.success(batchService.submitBatch(dto));
  }

  /**
   * 查询批次发送进度。
   *
   * @param batchId 批次 ID
   * @return 进度 VO（含 total/success/failed/skipped/progressPercent）
   */
  @Operation(summary = "查询批次发送进度")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @AuthApiPermission(apiCodes = PermissionCodes.MESSAGE_LOG_VIEW)
  @GetMapping("/progress/{batchId}")
  public YdszResponse<BatchProgressDTO> getProgress(@PathVariable String batchId) {
    return YdszResponse.success(batchService.getProgress(batchId));
  }

  /**
   * SSE 订阅批次进度（服务端推送，支持 Last-Event-ID 断线重连）。
   *
   * <p>建立 SSE 连接后，后端在批次处理过程中实时推送进度事件（progress / complete）， 无需客户端轮询。超时时间 5 分钟，批次完成后自动关闭连接。
   *
   * <p><b>P3-1: Last-Event-ID 断线重连</b>
   *
   * <p>客户端断线后重连时，在 {@code Last-Event-ID} Header 中携带上次收到的最后一个事件 ID， 服务端将自动重放该 ID 之后所有缺失的进度事件，避免轮询补偿。
   *
   * <p>推事件类型：
   *
   * <ul>
   *   <li>{@code initial} — 连接建立时立即发送当前快照（携带事件 ID）
   *   <li>{@code progress} — 处理过程中的进度更新（每条携带递增事件 ID）
   *   <li>{@code complete} — 批次处理完成，携带最终结果
   * </ul>
   *
   * @param batchId 批次 ID
   * @param lastEventId 客户端上次收到的事件 ID（可选，断线重连时携带）
   * @return SseEmitter 流
   */
  @Operation(summary = "SSE 订阅批次进度（支持断线重连）")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @AuthApiPermission(apiCodes = PermissionCodes.MESSAGE_LOG_VIEW)
  @GetMapping(value = "/progress/{batchId}/sse", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
  public SseEmitter subscribeProgress(
      @PathVariable String batchId,
      @RequestHeader(value = "Last-Event-ID", required = false) String lastEventId) {
    // 先拉取当前进度作为初始快照，让客户端连接后立即可见状态
    BatchProgressDTO initialSnapshot =
        fallbackSupport.orDefault(
            () -> batchService.getProgress(batchId),
            // 批次不存在时仍返回 emitter，后续 complete 事件会通知错误
            () -> null,
            I18n.message(
                "message.log.other.BatchController_batchId_{}_err_{}.bc9768",
                new Object[] {batchId}));
    return sseEmitterService.subscribe(batchId, initialSnapshot, lastEventId);
  }
}
