package com.njydsz.workflow.server.message;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.stereotype.Component;

import com.njydsz.common.auth.context.AuthContextUtils;
import com.njydsz.common.core.context.TenantContext;
import com.njydsz.common.core.context.TenantContextHolder;
import com.njydsz.common.json.YdszJson;
import com.njydsz.common.locales.util.I18n;
import com.njydsz.workflow.server.service.FlowEventSubscriptionService;

/**
 * 流程消息 Redis Pub/Sub 监听器。
 *
 * <p>订阅 Redis 频道，接收跨服务发送的流程事件消息，匹配 event_subscription 表中的 WAITING 订阅并触发流程推进。
 *
 * <p><b>消息格式：</b>
 * <pre>{@code
 * {
 *   "messageName": "order_created",
 *   "tenantId": "1",
 *   "correlationKeys": {"orderId": "12345"},
 *   "timestamp": 1700000000000
 * }
 * }</pre>
 *
 * @author ydsz-team
 * @since 26.10.01
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class FlowMessageListener implements MessageListener {

  private final FlowEventSubscriptionService eventSubscriptionService;

  /** {@inheritDoc} */
  @Override
  public void onMessage(Message message, byte[] pattern) {
    if (message == null || message.getBody() == null) {
      return;
    }

    String body = new String(message.getBody(), StandardCharsets.UTF_8);
    String channel = pattern != null ? new String(pattern, StandardCharsets.UTF_8) : "unknown";
    log.info(I18n.message("workflow.messageListener.received", new Object[]{channel, body}));

    try {
      // 解析消息体
      Map<String, Object> messageMap = YdszJson.parseMap(body);
      if (messageMap == null || messageMap.isEmpty()) {
        log.warn(I18n.message("workflow.messageListener.empty.body", new Object[]{channel}));
        return;
      }

      String messageName = messageMap.get("messageName") != null
          ? messageMap.get("messageName").toString() : null;
      if (messageName == null || messageName.isBlank()) {
        log.warn(I18n.message("workflow.messageListener.missing.messageName", new Object[]{channel}));
        return;
      }

      // 提取 correlationKeys
      // YDIZ-WARN-001 允许保留：Mafka 消息反序列化 unchecked，由 MessageType 枚举前置校验保证
      @SuppressWarnings("unchecked")
      Map<String, Object> correlationKeys = messageMap.get("correlationKeys") instanceof Map
          ? (Map<String, Object>) messageMap.get("correlationKeys") : null;

      // 提取 correlationKey（用于精确匹配订阅）
      String correlationKey = null;
      if (correlationKeys != null && !correlationKeys.isEmpty()) {
        // 取第一个值作为 correlationKey（简化处理）
        Object firstValue = correlationKeys.values().iterator().next();
        if (firstValue != null) {
          correlationKey = firstValue.toString();
        }
      }

      // 提取发布方租户：订阅线程无请求上下文，必须显式恢复，避免回退默认租户造成跨租户误匹配
      String tenantId = messageMap.get("tenantId") != null
          ? messageMap.get("tenantId").toString()
          : AuthContextUtils.getTenantIdOrDefault();

      // 调用 eventSubscriptionService 匹配并触发订阅（在发布方租户上下文中执行）
      String payload = YdszJson.toJson(messageMap);
      TenantContext previous = TenantContextHolder.snapshot();
      int triggered;
      try {
        TenantContextHolder.set(TenantContext.builder(tenantId).build());
        triggered =
            eventSubscriptionService.correlateMessage(
                tenantId, messageName, correlationKey, payload);
      } finally {
        TenantContextHolder.set(previous);
      }

      log.info(
          "[FlowMessageListener] 消息处理完成: messageName={}, correlationKey={}, triggered={}",
          messageName, correlationKey, triggered);
    } catch (Exception e) {
      log.error(
          "[FlowMessageListener] 消息处理异常: channel={}, err={}",
          channel, e.getMessage(), e);
    }
  }
}
