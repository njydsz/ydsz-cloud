package com.njydsz.message.server.channel.recall;

import java.time.Duration;
import java.time.LocalDateTime;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import com.njydsz.common.locales.util.I18n;
import com.njydsz.message.domain.vo.MsgLogVO;

/**
 * 飞书（FEISHU）撤回实现。
 *
 * <p>通过飞书开放平台 API 撤回已发送的群机器人消息。
 *
 * <p>时效窗口：消息发送后 1 分钟内可撤回。飞书的撤回窗口较短，超过后仅做本地标记。
 *
 * <p>实际生产环境需调用 {@code /im/v1/messages/{message_id}} DELETE 接口，
 * 本实现为模拟框架，预留 API 调用位。
 *
 * @author ydsz-team
 * @since 26.10.01
 */
@Slf4j
@Component
public class FeishuRecallChannel implements RecallChannel {

  /** 飞书撤回时效窗口：1 分钟 */
  private static final Duration RECALL_WINDOW = Duration.ofMinutes(1);

  /** 通道类型标识 */
  private static final String CHANNEL_TYPE = "FEISHU";

  @Override
  public String channelType() {
    return CHANNEL_TYPE;
  }

  @Override
  public RecallResult recall(MsgLogVO msgLog) {
    log.debug(
        "[RecallChannel] FEISHU 撤回尝试: msgId={} traceId={}",
        msgLog.getMsgId(),
        msgLog.getTraceId());

    // 时效窗口检查
    if (isBeyondRecallWindow(msgLog)) {
      log.warn(
          "[RecallChannel] FEISHU 超出撤回时效窗口({}分钟),仅本地标记: msgId={}",
          RECALL_WINDOW.toMinutes(),
          msgLog.getMsgId());
      return RecallResult.localOnly();
    }

    // 获取飞书消息唯一标识（message_id），用于撤回 API 调用
    String feishuMsgId = resolveFeishuMsgId(msgLog);
    if (feishuMsgId == null || feishuMsgId.isBlank()) {
      log.warn(
          "[RecallChannel] FEISHU 无法获取飞书消息 ID,仅本地标记: msgId={}",
          msgLog.getMsgId());
      return RecallResult.localOnly();
    }

    // 平台撤回接口尚未接入：返回明确失败原因，避免向上游伪报成功（本地仍完成撤回标记）
    log.warn(
        "[RecallChannel] {} 平台撤回接口未接入，仅本地标记: msgId={}",
        channelType(),
        msgLog.getMsgId());
    return RecallResult.failed(
        I18n.message("message.recall.platform.unsupported", new Object[]{channelType()}));
  }

  /**
   * 检查消息是否超出撤回时效窗口。
   *
   * @param log 消息日志
   * @return true 表示已超出窗口
   */
  private boolean isBeyondRecallWindow(MsgLogVO log) {
    LocalDateTime createdAt = log.getCreatedAt();
    if (createdAt == null) {
      return true;
    }
    return Duration.between(createdAt, LocalDateTime.now()).compareTo(RECALL_WINDOW) > 0;
  }

  /**
   * 解析飞书消息唯一标识。
   *
   * <p>优先使用 providerTraceId（服务商回执 ID），回退到 traceId。
   *
   * @param log 消息日志
   * @return 飞书消息 ID，无法获取时返回 null
   */
  private String resolveFeishuMsgId(MsgLogVO log) {
    if (log.getProviderTraceId() != null && !log.getProviderTraceId().isBlank()) {
      return log.getProviderTraceId();
    }
    if (log.getTraceId() != null && !log.getTraceId().isBlank()) {
      return log.getTraceId();
    }
    return null;
  }
}
