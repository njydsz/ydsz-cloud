package com.njydsz.message.server.channel.recall;

import java.time.Duration;
import java.time.LocalDateTime;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import com.njydsz.common.locales.util.I18n;
import com.njydsz.message.domain.enums.core.MessageChannelEnum;
import com.njydsz.message.domain.vo.MsgLogVO;

/**
 * 钉钉（DINGTALK）撤回实现。
 *
 * <p>通过钉钉开放平台 API 撤回已发送的群机器人消息。
 *
 * <p><b>通道限制：</b>
 *
 * <ul>
 *   <li>DINGTALK（群机器人）：支持撤回，时效窗口 2 分钟
 *   <li>DINGTALK_WORK（工作通知）：不支持平台 API 撤回，仅本地标记
 * </ul>
 *
 * <p>实际生产环境需调用钉钉机器人消息撤回接口（若有）或标记处理，
 * 本实现为模拟框架，预留 API 调用位。
 *
 * @author ydsz-team
 * @since 26.10.01
 */
@Slf4j
@Component
public class DingTalkRecallChannel implements RecallChannel {

  /** 钉钉群机器人撤回时效窗口：2 分钟 */
  private static final Duration RECALL_WINDOW = Duration.ofMinutes(2);

  /** 通道类型标识：仅 DINGTALK（群机器人）支持撤回 */
  private static final String CHANNEL_TYPE = "DINGTALK";

  @Override
  public String channelType() {
    return CHANNEL_TYPE;
  }

  @Override
  public RecallResult recall(MsgLogVO msgLog) {
    log.debug(
        "[RecallChannel] DINGTALK 撤回尝试: msgId={} traceId={}",
        msgLog.getMsgId(),
        msgLog.getTraceId());

    // 通道能力校验：DINGTALK_WORK（工作通知）不支持平台 API 撤回
    if (MessageChannelEnum.DINGTALK_WORK.name().equals(msgLog.getChannel())) {
      log.info(
          "[RecallChannel] DINGTALK_WORK 不支持平台撤回,仅本地标记: msgId={}",
          msgLog.getMsgId());
      return RecallResult.localOnly();
    }

    // 时效窗口检查
    if (isBeyondRecallWindow(msgLog)) {
      log.warn(
          "[RecallChannel] DINGTALK 超出撤回时效窗口({}分钟),仅本地标记: msgId={}",
          RECALL_WINDOW.toMinutes(),
          msgLog.getMsgId());
      return RecallResult.localOnly();
    }

    // 获取钉钉消息唯一标识，用于撤回 API 调用
    String dingtalkMsgId = resolveDingTalkMsgId(msgLog);
    if (dingtalkMsgId == null || dingtalkMsgId.isBlank()) {
      log.warn(
          "[RecallChannel] DINGTALK 无法获取消息 ID,仅本地标记: msgId={}",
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
  private boolean isBeyondRecallWindow(MsgLogVO msgLog) {
    LocalDateTime createdAt = msgLog.getCreatedAt();
    if (createdAt == null) {
      return true;
    }
    return Duration.between(createdAt, LocalDateTime.now()).compareTo(RECALL_WINDOW) > 0;
  }

  /**
   * 解析钉钉消息唯一标识。
   *
   * <p>优先使用 providerTraceId（服务商回执 ID），回退到 traceId。
   *
   * @param log 消息日志
   * @return 钉钉消息 ID，无法获取时返回 null
   */
  private String resolveDingTalkMsgId(MsgLogVO msgLog) {
    if (msgLog.getProviderTraceId() != null && !msgLog.getProviderTraceId().isBlank()) {
      return msgLog.getProviderTraceId();
    }
    if (msgLog.getTraceId() != null && !msgLog.getTraceId().isBlank()) {
      return msgLog.getTraceId();
    }
    return null;
  }
}
