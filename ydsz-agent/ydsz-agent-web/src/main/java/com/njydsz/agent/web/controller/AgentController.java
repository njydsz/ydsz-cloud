package com.njydsz.agent.web.controller;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import com.njydsz.agent.domain.agent.AgentExecutionRequest;
import com.njydsz.agent.domain.dto.AgentExecutionRequestDTO;
import com.njydsz.agent.domain.dto.BatchChatRequestDTO;
import com.njydsz.agent.domain.dto.BatchChatResponseDTO;
import com.njydsz.agent.domain.dto.ChatRequestDTO;
import com.njydsz.agent.domain.dto.ChatResponseDTO;
import com.njydsz.agent.domain.dto.ChatResponseViews;
import com.njydsz.agent.domain.model.BatchChatResult;
import com.njydsz.agent.domain.model.ChatMessage;
import com.njydsz.agent.domain.model.ChatResponse;
import com.njydsz.agent.domain.model.MessageContent;
import com.njydsz.agent.domain.model.SseEvent;
import com.njydsz.agent.server.agent.AgentFacade;
import com.njydsz.agent.server.agent.AgentFacade.BatchChatItem;
import com.njydsz.agent.server.chat.AgentRequestGuard;
import com.njydsz.agent.server.chat.SseExecutor;
import com.njydsz.agent.server.chat.SseExecutor.SseChunk;
import com.njydsz.common.audit.annotation.Audit;
import com.njydsz.common.audit.enums.AuditAction;
import com.njydsz.common.audit.enums.AuditType;
import com.njydsz.common.auth.annotation.AuthApiPermission;
import com.njydsz.common.auth.constant.PermissionCodes;
import com.njydsz.common.base.api.ApiVersion;
import com.njydsz.common.core.context.RequestContext;
import com.njydsz.common.core.response.YdszResponse;
import com.njydsz.common.json.annotation.JsonView;
import com.njydsz.common.locales.util.I18n;
import com.njydsz.common.safe.idempotent.annotation.Idempotent;
import com.njydsz.common.safe.ratelimit.annotation.RateLimit;
import com.njydsz.common.socket.push.SsePushChannel;
import com.njydsz.common.socket.push.SsePushChannelFactory;
import com.njydsz.common.web.support.ControllerFallbackSupport;

/**
 * Agent 统一入口 Controller（执行 + 对话 + 历史）
 *
 * <p>P1-2 重构：合并原 {@code ChatController} 至此，形成单入口 API 体系：
 *
 * <ul>
 *   <li>{@code POST /api/agent/execute} - 同步执行 Agent，等待完整响应后返回
 *   <li>{@code POST /api/agent/execute/stream} - SSE 流式执行 Agent，逐 chunk 推送 LLM 响应
 *   <li>{@code POST /api/agent/chat} - 同步对话
 *   <li>{@code POST /api/agent/chat/stream} - SSE 流式对话
 *   <li>{@code GET /api/agent/history} - 获取对话历史
 *   <li>{@code DELETE /api/agent/history} - 清除对话历史
 * </ul>
 *
 * <p>可用模型 / 已注册工具等元数据查询接口见 {@link AgentMetadataController}。
 *
 * <h3>核心能力</h3>
 *
 * <ul>
 *   <li>同步 / 流式双模式执行（流式支持心跳保活和客户端断连检测）
 *   <li>多 LLM Provider 路由（通过 {@link AgentFacade} 统一抽象）
 *   <li>幂等防重（5s TTL）+ 限流（50 QPS）+ 审计日志
 * </ul>
 *
 * <h3>SSE 实现细节</h3>
 *
 * <ul>
 *   <li>使用 {@link SseExecutor} 统一封装心跳保活、虚拟线程、断连检测、cleanup 逻辑
 *   <li>使用虚拟线程承载流式执行，节省线程资源
 *   <li>客户端断开时通过 {@code active} 标志中断执行，节省 LLM Token
 * </ul>
 *
 * <h3>架构位置</h3>
 *
 * <pre>
 *   前端 Chat UI / Agent 调用方
 *     → ydsz-gateway
 *       → ydsz-agent-web（本 Controller）
 *         → ydsz-agent-server.AgentFacade（应用门面）
 *           → ChatService / AgentFactory
 *             → LlmClient
 * </pre>
 *
 * @author ydsz-team
 * @since 26.10.01
 * @see AgentMetadataController 元数据查询接口（可用模型 / 已注册工具）
 * @see AgentFacade Agent 应用门面
 * @see AgentRequestGuard 请求守卫（幂等 + 限流 + 业务校验）
 */
@ApiVersion("26.10.01")
@Tag(name = "Agent 统一入口", description = "Agent 执行 / 对话 / 历史")
@Slf4j
@RestController
@RequestMapping("/agent")
public class AgentController {
  /** 集合初始容量 */
  private static final int COLLECTION_CAPACITY = 16;


  /** SSE 通道工厂（统一 SSE 生命周期：心跳保活 + cleanup，来自 ydsz-common-socket） */
  private final SsePushChannelFactory ssePushChannelFactory;

  /** Agent 应用门面（解耦 Controller 与内部服务） */
  private final AgentFacade agentFacade;

  /**
   * 请求守卫（幂等 + 限流 + 业务校验）。
   *
   * <p>使用 ObjectProvider 实现可选注入：当容器中不存在 AgentRequestGuard Bean 时，
   * {@link #requestGuard} 为 {@code null}，调用处通过 null 检查安全降级，
   * 跳过幂等和限流校验，不影响 Agent 核心执行能力。
   */
  private final AgentRequestGuard requestGuard;

  /** Controller 降级与参数解析支持 */
  private final ControllerFallbackSupport fallbackSupport;

  /**
   * 构造器 — 使用 ObjectProvider 实现 AgentRequestGuard 的可选注入。
   *
   * <p>当容器中不存在 AgentRequestGuard Bean 时 {@link #requestGuard} 置为 {@code null}，
   * 调用处通过 null 检查安全降级，不影响 Agent 核心执行能力。
   *
   * @param ssePushChannelFactory SSE 通道工厂（统一心跳保活与资源清理）
   * @param agentFacade Agent 应用门面（执行 / 对话 / 历史等能力入口）
   * @param requestGuardProvider 请求守卫提供者（可选注入，缺失时降级跳过校验）
   * @param fallbackSupport Controller 降级支持（SSE 断连静默处理）
   */
  public AgentController(
      SsePushChannelFactory ssePushChannelFactory,
      AgentFacade agentFacade,
      ObjectProvider<AgentRequestGuard> requestGuardProvider,
      ControllerFallbackSupport fallbackSupport) {
    this.ssePushChannelFactory = ssePushChannelFactory;
    this.agentFacade = agentFacade;
    this.fallbackSupport = fallbackSupport;
    this.requestGuard = requestGuardProvider.getIfAvailable();
    if (this.requestGuard == null) {
      log.warn("[Agent] AgentRequestGuard 未注册，幂等和限流校验将跳过");
    }
  }

  /**
   * 同步执行 Agent，等待完整响应后返回。
   *
   * <p>适用于非实时对话场景（自动化任务、批处理等），由 {@link AgentFactory#getDefaultExecutor()} 获取默认执行器并执行；执行异常时主动调用
   * {@link AgentRequestGuard#releaseIdempotent} 释放幂等锁， 避免请求失败后 5 秒内重试被误判为重复。
   *
   * @param request Agent 执行请求体（含 agentCode / userInput / systemPrompt / maxIterations /
   *     enabledTools）
   * @return 统一响应结果，data 为 {@link ChatResponseDTO}（含 content/model/usage）
   */
  @AuthApiPermission(apiCodes = PermissionCodes.AGENT_EXECUTE)
  @Audit(
      module = "Agent管理",
      type = AuditType.OPERATION,
      action = AuditAction.CREATE,
      content = "'execute'")
  @Idempotent(key = "'agent:execute:' + #request.requestId", ttlSeconds = 5)
  @RateLimit(resource = "agent.agent.execute", threshold = 50)
  @JsonView(ChatResponseViews.Detail.class)
  @PostMapping("/execute")
  @Operation(summary = "同步执行 Agent", description = "等待完整响应后返回，适用于非实时对话场景")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public YdszResponse<ChatResponseDTO> execute(
      @Valid @RequestBody AgentExecutionRequestDTO request) {
    log.info(
        "[Agent-API] 执行请求: agentCode={}, stream={}", request.getAgentCode(), request.isStream());
    applyTraceContext(request);
    if (requestGuard != null) {
      requestGuard.check(request.getRequestId(), null);
    }
    AgentExecutionRequest execReq = toExecutionRequest(request);
    ChatResponse response = agentFacade.execute(execReq);
    return YdszResponse.success(toDTO(response));
  }

  /**
   * 流式执行 Agent（SSE 实时推送）。
   *
   * <p>基于 Server-Sent Events 逐 chunk 推送 LLM 响应内容，适合实时对话和长文本生成场景。
   *
   * <p>实现细节：
   *
   * <ul>
   *   <li>使用 {@link SseExecutor} 统一封装心跳保活、虚拟线程、断连检测、cleanup 逻辑
   *   <li>每 15 秒发送 {@code keep-alive} 注释帧保活，防止中间代理断连
   *   <li>使用虚拟线程承载 LLM 调用，节省线程资源
   *   <li>客户端断开后通过 {@code active} 标志终止 LLM 调用，节省 Token 成本
   *   <li>事件类型：{@code chunk}（增量内容）/ {@code done}（正常结束）/ {@code error}（异常结束）
   *       / {@code progress}（DAG 节点进度）
   *   <li>P0-2/P0-3 类型化事件帧：{@code tool_call_started} / {@code tool_call_completed}
   *       / {@code reasoning} / {@code citation} / {@code approval_required}（HITL 审批卡片，
   *       载荷携带 {@code replyId}）/ {@code approval_resolved} / {@code result}，
   *       载荷含 {@code source} 归属标识供多 Agent 协作时前端解复用
   * </ul>
   *
   * @param request Agent 执行请求体
   * @return SseEmitter（Spring MVC 的 SSE 句柄）
   */
  @AuthApiPermission(apiCodes = PermissionCodes.AGENT_EXECUTE)
  @Audit(
      module = "Agent管理",
      type = AuditType.OPERATION,
      action = AuditAction.CREATE,
      content = "'executeStream'")
  @Idempotent(key = "'agent:execute:stream:' + #request.requestId", ttlSeconds = 5)
  @RateLimit(resource = "agent.agent.executeStream", threshold = 50)
  @PostMapping(value = "/execute/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
  @Operation(summary = "流式执行 Agent（SSE）", description = "逐 chunk 推送 LLM 响应，支持心跳保活和断连检测")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public SseEmitter executeStream(@Valid @RequestBody AgentExecutionRequestDTO request) {
    log.info("[Agent-API] 流式执行请求: agentCode={}", request.getAgentCode());
    applyTraceContext(request);
    if (requestGuard != null) {
      requestGuard.check(request.getRequestId(), null);
    }
    // P0-SOCKET: 使用 SsePushChannelFactory 创建 SSE 通道（统一心跳保活 + cleanup）
    SsePushChannel channel = ssePushChannelFactory.create();
    SseExecutor executor = new SseExecutor(channel);
    AgentExecutionRequest execReq = toExecutionRequest(request);

    executor.execute(
        chunkConsumer ->
            agentFacade.executeStream(
                execReq,
                chunk -> {
                  if (chunk.hasContent()) {
                    chunkConsumer.accept(
                        SseChunk.content(
                            chunk.getDeltaContent(),
                            chunk.getFinishReason(),
                            chunk.getDeltaToolCalls()));
                  } else if (chunk.isFinished()) {
                    chunkConsumer.accept(SseChunk.finish(chunk.getFinishReason()));
                  } else {
                    // 工具调用等非文本 chunk 原样转发
                    chunkConsumer.accept(
                        SseChunk.content(
                            chunk.getDeltaContent(),
                            chunk.getFinishReason(),
                            chunk.getDeltaToolCalls()));
                  }
                },
                // P2-#14: 进度回调 — 将 DAG 节点事件转为 SSE progress 事件推送
                progressEvent -> {
                  if (progressEvent == null) {
                    return;
                  }
                  String status = progressEvent.getEventType();
                  String nodeId = progressEvent.getNodeId();
                  int completed = progressEvent.getCompletedCount();
                  int total = progressEvent.getTotalCount();
                  fallbackSupport.orNull(
                      () -> {
                        String progressData =
                            String.format(
                                "{\"eventType\":\"%s\",\"nodeId\":\"%s\","
                                    + "\"nodeType\":\"%s\",\"completedCount\":%d,\"totalCount\":%d,"
                                    + "\"error\":\"%s\"}",
                                status,
                                nodeId != null ? nodeId : "",
                                progressEvent.getNodeType() != null
                                    ? progressEvent.getNodeType()
                                    : "",
                                completed,
                                total,
                                progressEvent.getError() != null ? progressEvent.getError() : "");
                        channel.sendEvent("progress", progressData);
                        return Boolean.TRUE;
                      },
                      "[Agent-API] SSE progress 发送失败（客户端已断开）");
                },
                // P0-2/P0-3: 类型化事件帧 — 工具调用开始/完成、思考链、HITL 审批请求等
                event -> sendSseEvent(channel, event)));

    return channel.getEmitter();
  }

  /**
   * 将类型化事件转为独立 SSE 事件帧推送。
   *
   * <p>事件类型作为 SSE 的 {@code event:} 名（前端 {@code addEventListener} 按类型监听），
   * 事件载荷（含 {@code source} 归属标识）作为 {@code data:}。客户端已断开时静默忽略——
   * 断连由 {@link SseExecutor} 的 active 标志统一处理，此处不重复中止执行。
   *
   * @param channel SSE 通道
   * @param event 类型化事件（null 时忽略）
   */
  private void sendSseEvent(SsePushChannel channel, SseEvent event) {
    if (event == null) {
      return;
    }
    fallbackSupport.orNull(
        () -> {
          channel.sendEvent(event.getEvent(), event.toPayload());
          return Boolean.TRUE;
        },
        "[Agent-API] SSE 事件发送失败（客户端已断开）: type=" + event.getEvent());
  }

  // ==========================================================================
  // P1-2: 对话接口（从 ChatController 合并）
  // ==========================================================================

  /**
   * 同步对话。
   *
   * <p>等待 LLM 返回完整响应后返回，适用于非实时对话场景（自动化问答、批处理对话等）。
   *
   * @param request 对话请求体（含 conversationId / message / systemPrompt / requestId）
   * @return 统一响应结果，data 为 {@link ChatResponseDTO}（含 content/model/usage）
   */
  @AuthApiPermission(apiCodes = PermissionCodes.AGENT_CHAT)
  @Audit(
      module = "对话管理",
      type = AuditType.OPERATION,
      action = AuditAction.CREATE,
      content = "'chat'")
  @Idempotent(key = "'agent:chat:' + #request.requestId", ttlSeconds = 5)
  @RateLimit(resource = "agent.chat.chat", threshold = 50)
  @JsonView(ChatResponseViews.Detail.class)
  @PostMapping("/chat")
  @Operation(summary = "同步对话", description = "等待 LLM 返回完整响应后返回")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public YdszResponse<ChatResponseDTO> chat(@Valid @RequestBody ChatRequestDTO request) {
    applyTraceContext(request);
    if (requestGuard != null) {
      requestGuard.check(request.getRequestId(), null);
    }
    ChatResponse response;
    // 多模态输入优先：multimodalContent 非空时使用 Vision 模型对话
    if (request.getMultimodalContent() != null && !request.getMultimodalContent().isEmpty()) {
        log.info(
            "[Chat-API] 多模态同步对话请求: convId={}, partsCount={}",
            request.getConversationId(),
            request.getMultimodalContent().size());
        MessageContent content = toMessageContent(request.getMultimodalContent());
        response = agentFacade.chat(request.getConversationId(), content, request.getSystemPrompt());
      } else {
        log.info(
            "[Chat-API] 同步对话请求: convId={}, msgLen={}",
            request.getConversationId(),
            request.getMessage().length());
        response =
            agentFacade.chat(
                request.getConversationId(), request.getMessage(), request.getSystemPrompt());
      }
    ChatResponseDTO dto = toDTO(response);
    return YdszResponse.success(dto);
  }

  /**
   * 流式对话（SSE 实时推送）。
   *
   * <p>基于 Server-Sent Events 逐 token 推送 LLM 响应内容，适用于实时聊天场景。
   *
   * @param request 对话请求体
   * @return SseEmitter（Spring MVC 的 SSE 句柄）
   */
  @AuthApiPermission(apiCodes = PermissionCodes.AGENT_CHAT)
  @Audit(
      module = "对话管理",
      type = AuditType.OPERATION,
      action = AuditAction.CREATE,
      content = "'chatStream'")
  @Idempotent(key = "'agent:chat:stream:' + #request.requestId", ttlSeconds = 5)
  @RateLimit(resource = "agent.chat.chatStream", threshold = 50)
  @PostMapping(value = "/chat/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
  @Operation(summary = "流式对话（SSE）", description = "逐 token 推送 LLM 响应")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public SseEmitter chatStream(@Valid @RequestBody ChatRequestDTO request) {
    applyTraceContext(request);
    if (requestGuard != null) {
      requestGuard.check(request.getRequestId(), null);
    }
    // P0-SOCKET: 使用 SsePushChannelFactory 创建 SSE 通道
    SsePushChannel channel = ssePushChannelFactory.create();
    SseExecutor executor = new SseExecutor(channel);

    // 多模态输入优先：multimodalContent 非空时使用 Vision 模型流式对话
    if (request.getMultimodalContent() != null && !request.getMultimodalContent().isEmpty()) {
      log.info(
          "[Chat-API] 多模态流式对话请求: convId={}, partsCount={}",
          request.getConversationId(),
          request.getMultimodalContent().size());
      MessageContent content = toMessageContent(request.getMultimodalContent());
      executor.execute(
          chunkConsumer ->
              agentFacade.stream(
                  request.getConversationId(),
                  content,
                  request.getSystemPrompt(),
                  chunk -> {
                    if (chunk.hasContent()) {
                      chunkConsumer.accept(
                          SseChunk.content(
                              chunk.getDeltaContent(),
                              chunk.getFinishReason(),
                              chunk.getDeltaToolCalls()));
                    } else if (chunk.isFinished()) {
                      chunkConsumer.accept(SseChunk.finish(chunk.getFinishReason()));
                    } else {
                      chunkConsumer.accept(
                          SseChunk.content(
                              chunk.getDeltaContent(),
                              chunk.getFinishReason(),
                              chunk.getDeltaToolCalls()));
                    }
                  }));
      return channel.getEmitter();
    }

    log.info("[Chat-API] 流式对话请求: convId={}", request.getConversationId());
    executor.execute(
        chunkConsumer ->
            agentFacade.stream(
                request.getConversationId(),
                request.getMessage(),
                request.getSystemPrompt(),
                chunk -> {
                  if (chunk.hasContent()) {
                    chunkConsumer.accept(
                        SseChunk.content(
                            chunk.getDeltaContent(),
                            chunk.getFinishReason(),
                            chunk.getDeltaToolCalls()));
                  } else if (chunk.isFinished()) {
                    chunkConsumer.accept(SseChunk.finish(chunk.getFinishReason()));
                  } else {
                    chunkConsumer.accept(
                        SseChunk.content(
                            chunk.getDeltaContent(),
                            chunk.getFinishReason(),
                            chunk.getDeltaToolCalls()));
                  }
                }));

    return channel.getEmitter();
  }

  /**
   * 批量对话（并行执行）。
   *
   * <p>使用 JDK 21 结构化并发并行处理多条对话请求，单条失败不影响其他条目。 适用于批量问答、多 Prompt 对比测试、A/B 评估等场景。
   *
   * <p>限制：
   *
   * <ul>
   *   <li>单次最多 50 条
   *   <li>所有请求共享同一模型配置（model / temperature / maxTokens）
   *   <li>每条请求独立对话 ID，互不干扰
   * </ul>
   *
   * @param request 批量对话请求体
   * @return 统一响应结果，data 为 {@link BatchChatResponseDTO}
   */
  @AuthApiPermission(apiCodes = PermissionCodes.AGENT_CHAT)
  @Audit(
      module = "对话管理",
      type = AuditType.OPERATION,
      action = AuditAction.CREATE,
      content = "'batchChat'")
  @Idempotent(key = "'agent:chat:batch:' + #request.requestId", ttlSeconds = 300)
  @RateLimit(resource = "agent.chat.batch", threshold = 10)
  @PostMapping("/chat/batch")
  @Operation(summary = "批量对话（并行）", description = "并行处理多条对话请求，单条失败不影响其他条目")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public YdszResponse<BatchChatResponseDTO> batchChat(
      @Valid @RequestBody BatchChatRequestDTO request) {
    log.info("[Batch-API] 批量对话请求: itemsCount={}", request.getItems().size());
    applyTraceContext(request);
    if (requestGuard != null) {
      requestGuard.check(request.getRequestId(), null);
    }
    // DTO → 应用层 BatchChatItem 转换
    List<BatchChatItem> facadeItems = new ArrayList<>(request.getItems().size());
    for (BatchChatRequestDTO.BatchChatItem dto : request.getItems()) {
      MessageContent content = null;
      if (dto.getMultimodalContent() != null && !dto.getMultimodalContent().isEmpty()) {
        content = toMessageContent(dto.getMultimodalContent());
      }
      facadeItems.add(
          new BatchChatItem(
              dto.getItemId(),
              dto.getConversationId(),
              dto.getMessage(),
              content,
              dto.getSystemPrompt()));
    }
    BatchChatResult result = agentFacade.batchChat(facadeItems);
    return YdszResponse.success(toBatchDTO(result));
  }

  /**
   * 获取指定 conversationId 的对话历史。
   *
   * @param conversationId 会话 ID
   * @return 统一响应结果，data 为对话消息列表
   */
  @AuthApiPermission(apiCodes = PermissionCodes.AGENT_CHAT)
  @Audit(
      module = "对话管理",
      type = AuditType.OPERATION,
      action = AuditAction.QUERY,
      content = "'history: ' + #conversationId")
  @GetMapping("/history")
  @Operation(summary = "获取对话历史")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public YdszResponse<List<Map<String, Object>>> history(@RequestParam String conversationId) {
    List<ChatMessage> messages = agentFacade.getHistory(conversationId);
    List<Map<String, Object>> result = new ArrayList<>(COLLECTION_CAPACITY);
    for (ChatMessage msg : messages) {
      result.add(
          Map.of(
              "id",
              msg.getId(),
              "role",
              msg.getRole().getApiValue(),
              "content",
              msg.getContent() != null ? msg.getContent() : "",
              "createdAt",
              msg.getCreatedAt() != null ? msg.getCreatedAt().toString() : ""));
    }
    return YdszResponse.success(result);
  }

  /**
   * 清除指定 conversationId 的对话历史。
   *
   * @param conversationId 会话 ID
   * @param requestId 幂等请求 ID
   * @return 统一响应结果
   */
  @AuthApiPermission(apiCodes = PermissionCodes.AGENT_CHAT)
  @Audit(
      module = "对话管理",
      type = AuditType.OPERATION,
      action = AuditAction.DELETE,
      content = "'clearHistory'")
  @Idempotent(key = "'agent:chat:clear:' + #requestId", ttlSeconds = 5)
  @RateLimit(resource = "agent.chat.clearHistory", threshold = 50)
  @DeleteMapping("/history")
  @Operation(summary = "清除对话历史")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public YdszResponse<Void> clearHistory(
      @RequestParam String conversationId, @RequestParam(required = false) String requestId) {
    agentFacade.clearHistory(conversationId);
    return YdszResponse.success();
  }

  // ==========================================================================
  // 内部方法
  // ==========================================================================

  /** BatchChatResult → BatchChatResponseDTO 转换。 */
  private BatchChatResponseDTO toBatchDTO(BatchChatResult result) {
    BatchChatResponseDTO dto = new BatchChatResponseDTO();
    dto.setTotalDurationMs(result.getTotalDurationMs());
    dto.setSuccessCount(result.getSuccessCount());
    dto.setFailedCount(result.getFailedCount());

    List<BatchChatResponseDTO.BatchResultItem> itemDTOs = new ArrayList<>(result.getResults().size());
    for (BatchChatResult.BatchResultItem item : result.getResults()) {
      BatchChatResponseDTO.BatchResultItem itemDTO = new BatchChatResponseDTO.BatchResultItem();
      itemDTO.setItemId(item.getItemId());
      itemDTO.setIsSuccess(item.getIsSuccess());
      itemDTO.setContent(item.getContent());
      itemDTO.setModel(item.getModel());
      itemDTO.setFinishReason(item.getFinishReason());
      itemDTO.setErrorMessage(item.getErrorMessage());
      if (item.getUsage() != null) {
        itemDTO.setUsage(
            new ChatResponseDTO.TokenUsageDTO(
                item.getUsage().getPromptTokens(),
                item.getUsage().getCompletionTokens(),
                item.getUsage().getTotalTokens()));
      }
      itemDTOs.add(itemDTO);
    }
    dto.setResults(itemDTOs);
    return dto;
  }

  /** AgentExecutionRequestDTO → 领域执行请求转换。 */
  private AgentExecutionRequest toExecutionRequest(AgentExecutionRequestDTO dto) {
    return AgentExecutionRequest.builder()
        .agentCode(dto.getAgentCode())
        .conversationId(dto.getConversationId())
        .userInput(dto.getUserInput())
        .systemPrompt(dto.getSystemPrompt())
        .maxIterations(dto.getMaxIterations() != null ? dto.getMaxIterations() : 10)
        .enabledTools(dto.getEnabledTools())
        .build();
  }

  /** ChatResponse → DTO 转换。 */
  private ChatResponseDTO toDTO(ChatResponse response) {
    ChatResponseDTO dto = new ChatResponseDTO();
    dto.setContent(response.getContent());
    dto.setModel(response.getModel());
    dto.setRespondedAt(LocalDateTime.now());
    if (response.getUsage() != null) {
      dto.setUsage(
          new ChatResponseDTO.TokenUsageDTO(
              response.getUsage().getPromptTokens(),
              response.getUsage().getCompletionTokens(),
              response.getUsage().getTotalTokens()));
    }
    return dto;
  }

  /**
   * 将 DTO 列表转换为领域值对象 {@link MessageContent}。
   *
   * <p>每个 {@link ChatRequestDTO.ContentPartDTO} 转换为 {@link MessageContent.ContentPart}，保留类型与内容。
   *
   * @param dtos DTO 段落列表
   * @return 多模态内容值对象
   */
  private MessageContent toMessageContent(List<ChatRequestDTO.ContentPartDTO> dtos) {
    List<MessageContent.ContentPart> parts = new ArrayList<>(dtos.size());
    for (ChatRequestDTO.ContentPartDTO dto : dtos) {
      Objects.requireNonNull(dto.getType(), "ContentPart type 不能为 null");
      if ("text".equals(dto.getType())) {
        parts.add(MessageContent.ContentPart.text(dto.getText()));
      } else if ("image_url".equals(dto.getType())) {
        parts.add(MessageContent.ContentPart.image(dto.getImageUrl()));
      } else {
        throw new IllegalArgumentException(I18n.message("agent.error.unsupported_content_type", new Object[]{dto.getType()}));
      }
    }
    return new MessageContent(parts);
  }

  /**
   * 将 Agent 执行请求的业务关联维度注入 {@link RequestContext}，供 {@code ExportingTraceRecorder} 自动上报为 OTel Span
   * 的 {@code ydsz.bot_id / turn_id / conversation_id / account_id} 属性。
   *
   * <p>botId 在 agentCode 语义下即为关联的 Agent 定义 ID；纯对话入口（chat / chatStream / batchChat）无 agentCode，botId 保持
   * null，由 {@code ExportingTraceRecorder} 通过其他维度聚合。
   *
   * <p>accountId 统一回读 auth 链路已注入的 userId，避免 Trace 记录中用户维度丢失。必须在 requestGuard.check 之前调用， 保证链路入口即可见维度。
   *
   * @param req Agent 执行请求
   */
  private void applyTraceContext(AgentExecutionRequestDTO req) {
    RequestContext.setBotId(req.getAgentCode());
    injectCommonDimensions(req.getConversationId(), req.getRequestId());
  }

  /**
   * 将对话请求的业务关联维度注入 {@link RequestContext}（无 botId 版本）。
   *
   * @param req 同步/流式对话请求
   */
  private void applyTraceContext(ChatRequestDTO req) {
    RequestContext.setBotId(null);
    injectCommonDimensions(req.getConversationId(), req.getRequestId());
  }

  /**
   * 将批量对话请求的业务关联维度注入 {@link RequestContext}。
   *
   * <p>批量请求共享一个 requestId 作为 turnId，conversationId 取首条对话的 conversationId。
   *
   * @param req 批量对话请求
   */
  private void applyTraceContext(BatchChatRequestDTO req) {
    RequestContext.setBotId(null);
    String conversationId = null;
    if (req.getItems() != null && !req.getItems().isEmpty()) {
      conversationId = req.getItems().get(0).getConversationId();
    }
    injectCommonDimensions(conversationId, req.getRequestId());
  }

  /** 注入公共维度（conversationId / turnId / accountId） */
  private void injectCommonDimensions(String conversationId, String requestId) {
    RequestContext.setConversationId(conversationId);
    RequestContext.setTurnId(requestId);
    syncAccountIdFromAuth();
  }

  /** 回读 auth 链路已注入的 userId，补全 accountId 维度（幂等，null-safe） */
  private void syncAccountIdFromAuth() {
    String userId = RequestContext.getUserId();
    if (userId != null) {
      RequestContext.setAccountId(userId);
    }
  }
}
