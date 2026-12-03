package com.njydsz.message.server.channel.impl;


import java.util.Map;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import com.njydsz.common.locales.util.I18n;
import com.njydsz.common.util.id.SnowflakeIdGenerator;
import com.njydsz.message.domain.dto.MessageItemRequestDTO;
import com.njydsz.message.domain.dto.NotificationSendDTO;
import com.njydsz.message.domain.vo.MessageSendResultVO;
import com.njydsz.message.server.channel.MessageChannel;
import com.njydsz.message.server.service.core.NotificationService;

/**
 * 站内信通道实现。
 *
 * <p>P0-4 修复：不再返回空壳成功结果，而是调用 {@link NotificationService#send} 将通知落库到 {@code ydsz_msg_notification}
 * 表，确保站内信真正可被用户看到。
 *
 * <p>支持从 {@link MessageItemRequestDTO} 中提取：
 *
 * <ul>
 *   <li>{@code receiver} → 接收人 ID
 *   <li>{@code subject} → 通知标题
 *   <li>{@code content} → 通知内容
 *   <li>{@code bizType} → 通知分类
 *   <li>{@code params.level} → 通知级别（INFO/WARN/ERROR/URGENT）
 *   <li>{@code params.actionUrl} → 点击跳转 URL
 *   <li>{@code params.actionText} → 跳转按钮文案
 *   <li>{@code params.icon} → 通知图标
 *   <li>{@code params.sourceModule} → 来源模块
 * </ul>
 *
 * @author ydsz-team
 * @since 26.10.01
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class InAppChannel implements MessageChannel {

  /** 通道类型 */
  private static final String CHANNEL_TYPE = "INAPP";

  /** 分布式 ID 生成器 */
  private final SnowflakeIdGenerator snowflakeIdGenerator;

  private final NotificationService notificationService;

  @Override
  public String channelType() {
    return CHANNEL_TYPE;
  }

  @Override
  public MessageSendResultVO send(MessageItemRequestDTO request) {
    if (request.getReceiver() == null || request.getReceiver().isBlank()) {
      return MessageSendResultVO.fail(
          CHANNEL_TYPE,
          null,
          I18n.message("message.error.receiver.inapp.required"),
          I18n.message("message.error.receiver.inapp.required"),
          null);
    }
    String traceId = "INAPP-" + String.valueOf(snowflakeIdGenerator.nextId());
    try {
      NotificationSendDTO dto = buildNotificationDTO(request);
      int count = notificationService.send(dto);
      if (count <= 0) {
        log.warn(
            "[INAPP] 站内信发送未落库: receiver={} bizType={}",
            request.getReceiver(),
            request.getBizType());
        return MessageSendResultVO.fail(
            CHANNEL_TYPE,
            null,
            I18n.message("message.error.inapp.persist.failed"),
            I18n.message("message.error.inapp.persist.failed"),
            null);
      }
      log.info(
          "[INAPP] 站内信发送成功: receiver={} bizType={} count={} traceId={}",
          request.getReceiver(),
          request.getBizType(),
          count,
          traceId);
      return MessageSendResultVO.ok(CHANNEL_TYPE, traceId);
    } catch (Exception e) {
      log.error(I18n.message("message.log.server.inapp.error.send.exception"), request.getReceiver(), e.getMessage(), e);
      return MessageSendResultVO.fail(
          CHANNEL_TYPE,
          null,
          I18n.message("message.error.inapp.send.exception", new Object[]{e.getMessage()}),
          I18n.message("message.error.inapp.send.exception", new Object[]{e.getMessage()}),
          null);
    }
  }

  /**
   * 从 {@link MessageItemRequestDTO} 构建 {@link NotificationSendDTO}。
   *
   * @param request 消息请求
   * @return 通知发送 DTO
   */
  private NotificationSendDTO buildNotificationDTO(MessageItemRequestDTO request) {
    NotificationSendDTO dto = new NotificationSendDTO();
    dto.setReceiverId(request.getReceiver());
    dto.setTitle(request.getSubject());
    dto.setContent(request.getContent());
    dto.setBizType(request.getBizType());
    dto.setBizId(request.getBizId());
    dto.setSenderId("SYSTEM");
    // 从 params 中提取扩展字段
    Map<String, Object> params = request.getParams();
    if (params != null) {
      dto.setLevel(getStringParam(params, "level", "INFO"));
      dto.setCategory(getStringParam(params, "category", request.getBizType()));
      dto.setActionUrl(getStringParam(params, "actionUrl", null));
      dto.setActionText(getStringParam(params, "actionText", null));
      dto.setIcon(getStringParam(params, "icon", null));
      dto.setSourceModule(getStringParam(params, "sourceModule", null));
      dto.setMessageGroup(getStringParam(params, "messageGroup", null));
    }
    dto.setPriority(request.getPriority());
    return dto;
  }

  /**
   * 从 params Map 中安全提取字符串值。
   *
   * @param params 参数 Map
   * @param key 参数键
   * @param defaultValue 默认值
   * @return 参数值或默认值
   */
  private String getStringParam(Map<String, Object> params, String key, String defaultValue) {
    Object value = params.get(key);
    return value != null ? value.toString() : defaultValue;
  }
}
