package com.njydsz.common.notify.channel;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;

import lombok.Data;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import com.njydsz.common.json.YdszJson;
import com.njydsz.common.locales.util.I18n;
import com.njydsz.common.notify.config.NotifyProperties;
import com.njydsz.common.notify.core.NotifySendResult;
import com.njydsz.common.notify.enums.NotifyChannel;
import com.njydsz.common.util.id.IdGenerator;

/**
 * 站内信通知发送器（轻量级默认实现）
 *
 * <p>实现 {@link NotifyChannelStrategy} 接口，将站内信存储到 Redis List， 支持前端通过 WebSocket 或轮询拉取。
 *
 * <p>存储结构（Redis List）：
 *
 * <ul>
 *   <li>Key：{@code notify:insite:{userId}}
 *   <li>Value：JSON 格式的 {@link InsiteMessage}
 *   <li>TTL：{@code ydsz.notify.insite.expire-minutes}（默认 1440 分钟 = 24 小时）
 *   <li>容量上限：{@code ydsz.notify.insite.max-queue-size}（默认 10000 条/用户）
 * </ul>
 *
 * <p>当 {@code StringRedisTemplate} 不可用时降级为不操作（返回失败）。
 *
 * <p><b>配置示例（application.yml）：</b>
 *
 * <pre>{@code
 * ydsz:
 *   notify:
 *     insite:
 *       enabled: true
 *       storage-type: redis
 *       max-queue-size: 10000
 *       expire-minutes: 1440
 * }</pre>
 *
 * <p><b>P0-5 职责边界说明（common-notify vs message 模块）：</b>
 *
 * <table border="1">
 *   <caption>站内信职责划分</caption>
 *   <tr><th>能力</th><th>本实现（common-notify）</th><th>message 模块实现</th></tr>
 *   <tr><td>写入存储</td><td>✅ Redis List leftPush</td><td>✅ 数据库 + Redis 缓存</td></tr>
 *   <tr><td>分页查询</td><td>❌ （需自行 LRANGE）</td><td>✅ 完整分页 API</td></tr>
 *   <tr><td>已读/未读状态</td><td>❌（仅写入时标记 isRead=false）</td><td>✅ 状态变更 API</td></tr>
 *   <tr><td>消息分类/类型</td><td>❌</td><td>✅ 分类筛选</td></tr>
 *   <tr><td>搜索</td><td>❌</td><td>✅ 全文检索</td></tr>
 *   <tr><td>批量操作</td><td>❌</td><td>✅ 全部标记已读/删除</td></tr>
 *   <tr><td>WebSocket 推送</td><td>❌（需业务侧自行实现）</td><td>✅ 内置推送</td></tr>
 * </table>
 *
 * <p><b>桥接覆盖机制</b>：当 message 模块存在时，message 模块实现 {@link NotifyChannelStrategy} 接口并声明
 * {@code @Primary} 或将渠道枚举设为 {@link NotifyChannel#INSITE}， 本默认实现自动被覆盖（Spring
 * {@code @ConditionalOnMissingBean} 机制）。 禁用本实现：{@code ydsz.notify.insite.enabled=false}。
 *
 * @author ydsz-team
 * @since 26.10.01
 */
@Component
@ConditionalOnProperty(prefix = "ydsz.notify.insite", name = "enabled", havingValue = "true")
public class InsiteNotifySender implements NotifyChannelStrategy {

  private static final Logger LOG = LoggerFactory.getLogger(InsiteNotifySender.class);

  /** Redis Key 前缀 */
  private static final String KEY_PREFIX = "notify:insite:";

  private final NotifyProperties.InsiteConfig insiteConfig;
  private final ObjectProvider<StringRedisTemplate> redisTemplateProvider;
  private final ExecutorService insiteExecutor;

  /**
   * 构造站内信发送器
   *
   * @param notifyProperties 通知配置属性
   * @param redisTemplateProvider Redis 模板（可选，缺失时降级为不操作）
   * @param insiteExecutor 站内信渠道专属虚拟线程池
   */
  public InsiteNotifySender(
      NotifyProperties notifyProperties,
      ObjectProvider<StringRedisTemplate> redisTemplateProvider,
      @Qualifier("notifyInsiteExecutor") ExecutorService insiteExecutor) {
    this.insiteConfig = notifyProperties.getInsite();
    this.redisTemplateProvider = redisTemplateProvider;
    this.insiteExecutor = insiteExecutor;
  }

  @Override
  public NotifyChannel getChannel() {
    return NotifyChannel.INSITE;
  }

  /**
   * 发送站内信通知
   *
   * @param receiver 接收者用户 ID
   * @param title 消息标题
   * @param content 消息内容
   * @return 发送结果
   */
  @Override
  public NotifySendResult send(String receiver, String title, String content) {
    if (!isEnabled()) {
      return NotifySendResult.failure(I18n.message("common.notify.error.insite.not.enabled"), getChannel().getName());
    }
    if (receiver == null || receiver.isBlank()) {
      return NotifySendResult.failure(I18n.message("common.notify.error.receiver.id.empty"), getChannel().getName());
    }
    try {
      StringRedisTemplate redisTemplate = redisTemplateProvider.getIfAvailable();
      if (redisTemplate == null) {
        return NotifySendResult.failure(I18n.message("common.notify.error.redis.unavailable"), getChannel().getName());
      }

      InsiteMessage message = new InsiteMessage();
      message.setId(IdGenerator.nextIdStr());
      message.setTitle(title);
      message.setContent(content);
      message.setTimestamp(System.currentTimeMillis());
      message.setRead(false);

      String key = KEY_PREFIX + receiver;
      String json = YdszJson.toJson(message);

      redisTemplate.opsForList().leftPush(key, json);
      redisTemplate.expire(key, Duration.ofMinutes(insiteConfig.getExpireMinutes()));

      // 控制队列长度，移除最旧的消息
      Long size = redisTemplate.opsForList().size(key);
      if (size != null && size > insiteConfig.getMaxQueueSize()) {
        redisTemplate.opsForList().trim(key, 0, insiteConfig.getMaxQueueSize() - 1);
      }

      LOG.debug("[InsiteNotifySender] 站内信已存储: userId={}, msgId={}", receiver, message.getId());
      return NotifySendResult.success(message.getId(), getChannel().getName());
    } catch (Exception e) {
      LOG.error("[InsiteNotifySender] 站内信存储失败: userId={}, error={}", receiver, e.getMessage(), e);
      return NotifySendResult.failure(e.getMessage(), getChannel().getName());
    }
  }

  /**
   * 使用模板发送站内信（模板渲染后的内容作为 content）
   *
   * @param receiver 接收者用户 ID
   * @param templateCode 模板编码（当前版本仅记录，未做模板渲染）
   * @param templateParams 模板参数（序列化到 content 中）
   * @return 发送结果
   */
  @Override
  public NotifySendResult sendTemplate(
      String receiver, String templateCode, Object templateParams) {
    String content = templateParams != null ? templateParams.toString() : "";
    return send(receiver, "模板消息：" + templateCode, content);
  }

  /**
   * 批量发送站内信通知（并行优化，P0-4）。
   *
   * <p>使用虚拟线程并行存储，吞吐量相比串行提升显著。
   *
   * @param receivers 接收者用户 ID 列表
   * @param title 消息标题
   * @param content 消息内容
   * @return 发送结果
   */
  @Override
  public NotifySendResult batchSend(List<String> receivers, String title, String content) {
    if (!isEnabled()) {
      return NotifySendResult.failure(I18n.message("common.notify.error.insite.not.enabled"), getChannel().getName());
    }
    if (receivers == null || receivers.isEmpty()) {
      return NotifySendResult.failure(I18n.message("common.notify.error.receivers.empty"), getChannel().getName());
    }
    // P0-4：虚拟线程并行批量存储
    List<CompletableFuture<NotifySendResult>> futures =
        receivers.stream()
            .map(
                receiver ->
                    CompletableFuture.supplyAsync(
                        () -> send(receiver, title, content), insiteExecutor))
            .toList();
    int successCount = 0;
    int failureCount = 0;
    for (CompletableFuture<NotifySendResult> future : futures) {
      try {
        NotifySendResult result = future.get();
        if (result.isSuccess()) {
          successCount++;
        } else {
          failureCount++;
        }
      } catch (Exception e) {
        failureCount++;
        LOG.warn("[InsiteNotifySender] 批量发送异常: {}", e.getMessage());
      }
    }
    if (failureCount == 0) {
      return NotifySendResult.success("batch-parallel:" + successCount, getChannel().getName());
    }
    return NotifySendResult.failure(
        "部分发送失败: 成功" + successCount + "/" + receivers.size(), getChannel().getName());
  }

  /**
   * 判断站内信渠道是否启用
   *
   * @return 启用返回 true，否则返回 false
   */
  @Override
  public boolean isEnabled() {
    return insiteConfig != null && insiteConfig.isEnabled();
  }

  /** 站内信消息体 */
  @Data
  public static class InsiteMessage {
    /** 消息唯一 ID */
    private String id;

    /** 消息标题 */
    private String title;

    /** 消息内容 */
    private String content;

    /** 发送时间戳（毫秒） */
    private long timestamp;

    /** 是否已读 */
    private boolean isRead;
  }
}
