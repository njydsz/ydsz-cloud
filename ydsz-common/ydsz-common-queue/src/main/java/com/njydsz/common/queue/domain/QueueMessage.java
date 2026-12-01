package com.njydsz.common.queue.domain;

import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import com.njydsz.common.json.YdszJson;
import com.njydsz.common.json.annotation.JsonClass;
import com.njydsz.common.util.id.TracerUtils;
import com.njydsz.common.util.string.StringUtils;

/**
 * 统一消息模型
 *
 * <p>封装消息队列中的消息内容，包含消息体、头部信息、追踪ID、重试次数等标准字段。 支持序列化和反序列化，与 Redis Stream/List/PubSub 等多种队列实现无缝对接。
 *
 * <p><b>消息流程：</b>
 *
 * <pre>{@code
 * // 创建消息
 * QueueMessage message = QueueMessage.of("hello world");
 *
 * // 发布消息
 * publisher.publish(message);
 *
 * // 消费消息
 * subscriber.subscribe(msg -> {
 *     LOG.info("Message: {}", msg.getBody());
 * });
 * }</pre>
 *
 * <p><b>字段说明：</b>
 *
 * <ul>
 *   <li>body: 消息体，支持任意字符串内容
 *   <li>headers: 消息头，用于传递元数据如消息类型、来源系统等
 *   <li>traceId: 分布式追踪ID，用于日志关联和问题排查
 *   <li>retryCount: 重试计数，记录消息被重试的次数
 *   <li>timestamp: 消息创建时间戳
 *   <li>messageGroupKey: 消息分组键，用于顺序消息场景（仅部分 MQ 支持）
 * </ul>
 *
 * @author ydsz-team
 * @since 26.10.01
 * @see TracerUtils
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@JsonClass
public class QueueMessage implements Serializable {

  private static final long serialVersionUID = 1L;

  private static final DateTimeFormatter TIMESTAMP_FORMATTER =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");

  /** 反序列化 payload 最大长度限制（16MB），防止恶意超大消息导致 OOM */
  private static final int MAX_PAYLOAD_LENGTH = 16 * 1024 * 1024;

  /** 消息体内容 */
  private String body;

  /**
   * 消息头信息
   *
   * <p>用于传递元数据，如消息类型、来源系统、自定义属性等。
   */
  private Map<String, String> headers;

  /**
   * 分布式追踪ID
   *
   * <p>用于在分布式系统中关联日志链路，支持手动设置或自动生成。
   */
  private String traceId;

  /**
   * 重试计数
   *
   * <p>记录消息被消费失败后重试的次数，初始值为 0。
   */
  private Integer retryCount;

  /**
   * 消息创建时间戳
   *
   * <p>格式：yyyy-MM-dd HH:mm:ss.SSS
   */
  private String timestamp;

  /**
   * 消息创建时间（毫秒 epoch），用于高性能过期检查，避免反复解析 {@link #timestamp}。
   *
   * <p>该字段不直接对外暴露由用户设置；由 {@link #of} 工厂方法和 {@link #fromPayload}
   * 反序列化路径自动计算得出（基于 {@link #timestamp} 解析或当前时间）。
   */
  private transient long createdEpochMillis;

  /**
   * 消息分组键
   *
   * <p>用于顺序消息场景，相同分组键的消息会被路由到同一队列分区，保证顺序性。 仅 Kafka / RocketMQ 等部分 MQ 原生支持，其他引擎忽略此字段。
   *
   * @see com.njydsz.common.queue.enums.QueueType#supportsSequential()
   */
  private String messageGroupKey;

  /**
   * 创建简单文本消息
   *
   * @param body 消息体内容
   * @return 构建好的 QueueMessage 实例
   */
  public static QueueMessage of(String body) {
    QueueMessage message = new QueueMessage();
    message.setBody(body);
    message.setHeaders(new HashMap<>(4));
    message.setTraceId(generateTraceId());
    message.setRetryCount(0);
    long now = System.currentTimeMillis();
    message.setTimestamp(formatEpoch(now));
    message.setCreatedEpochMillis(now);
    return message;
  }

  /**
   * 创建带过期时间的消息
   *
   * <p>注意：消息过期仅部分 MQ 引擎原生支持。如需跨引擎兼容， 请在消费端根据 timestamp 字段自行判断是否过期。
   *
   * @param body 消息体内容
   * @param expireTime 过期时间数值
   * @param timeUnit 时间单位
   * @return 构建好的 QueueMessage 实例
   */
  public static QueueMessage ofWithExpire(String body, long expireTime, TimeUnit timeUnit) {
    QueueMessage message = of(body);
    message.addHeader(HEADER_EXPIRE_MILLIS, String.valueOf(timeUnit.toMillis(expireTime)));
    return message;
  }

  /**
   * 创建二进制消息（字节数组载荷）。
   *
   * <p>字节数组会被 Base64（无填充）编码后存入 {@link #body}，消息头 {@code payloadType} 设为 {@code BINARY}。
   * 消费端通过 {@link #isBinary()} 识别并调用 {@link #getBodyBytes()} 解码还原。
   *
   * <p>此方法支持 Protobuf / Avro / MessagePack 等二进制协议，无需业务侧额外处理 Base64。
   *
   * @param payloadBytes 二进制载荷（可为 null 或空数组，此时创建文本空消息）
   * @return 构建好的 QueueMessage 实例
   */
  public static QueueMessage ofBytes(byte[] payloadBytes) {
    QueueMessage message = of(payloadBytes == null || payloadBytes.length == 0 ? "" : "");
    if (payloadBytes != null && payloadBytes.length > 0) {
      message.setBody(Base64.getEncoder().withoutPadding().encodeToString(payloadBytes));
      message.addHeader(HEADER_PAYLOAD_TYPE, PayloadType.BINARY.getCode());
    }
    return message;
  }

  /**
   * 创建二进制消息（字节数组载荷），带逐项字段配置。
   *
   * @param payloadBytes 二进制载荷（可为 null 或空数组）
   * @param headers 会被克隆并合并的消息头（不会被修改）
   * @param traceId 追踪ID（空则自动生成）
   * @param messageGroupKey 消息分组键（用于顺序消息，可为 null）
   * @return 构建好的 QueueMessage 实例
   */
  public static QueueMessage ofBytes(
      byte[] payloadBytes,
      Map<String, String> headers,
      String traceId,
      String messageGroupKey) {
    byte[] safeBytes = payloadBytes == null ? new byte[0] : payloadBytes;
    Map<String, String> mergedHeaders = headers == null ? new HashMap<>(8) : new HashMap<>(headers);
    if (safeBytes.length > 0) {
      mergedHeaders.put(HEADER_PAYLOAD_TYPE, PayloadType.BINARY.getCode());
    }
    String body = safeBytes.length == 0 ? "" : Base64.getEncoder().withoutPadding().encodeToString(safeBytes);
    return of(body, mergedHeaders, traceId, 0, messageGroupKey);
  }

  /**
   * 判断当前消息是否为二进制载荷（Base64 编码）。
   *
   * @return true 如果消息头 {@code payloadType} 为 {@code BINARY}
   */
  public boolean isBinary() {
    return PayloadType.BINARY.getCode().equalsIgnoreCase(getHeader(HEADER_PAYLOAD_TYPE));
  }

  /**
   * 获取解码后的二进制载荷。
   *
   * <p>仅当 {@link #isBinary()} 为 true 时返回原始字节；对于文本消息（非二进制），返回 body 的 UTF-8 字节（无异常）。
   *
   * @return 解码后的字节数组
   */
  public byte[] getBodyBytes() {
    String b = this.body;
    if (b == null || b.isEmpty()) {
      return new byte[0];
    }
    try {
      return Base64.getDecoder().decode(b);
    } catch (IllegalArgumentException e) {
      // 非 Base64 编码（普通文本消息）：返回 UTF-8 字节
      return b.getBytes(StandardCharsets.UTF_8);
    }
  }

  /** 消息头键名：消息载荷类型（TEXT / BINARY）。 */
  public static final String HEADER_PAYLOAD_TYPE = "payloadType";

  /** 消息头键名：消息过期时间（毫秒）。 */
  public static final String HEADER_EXPIRE_MILLIS = "expireMillis";

  /**
   * 载荷类型枚举（文本 or 二进制）。
   */
  public enum PayloadType {
    /** 文本消息。 */
    TEXT("TEXT"),
    /** 二进制消息。 */
    BINARY("BINARY");

    private final String code;

    PayloadType(String code) {
      this.code = code;
    }

    public String getCode() {
      return code;
    }
  }

  /**
   * 创建完整配置的消息
   *
   * @param body 消息体内容
   * @param headers 消息头信息
   * @param traceId 追踪ID
   * @param retryCount 重试次数
   * @param messageGroupKey 消息分组键（用于顺序消息场景，可为 null）
   * @return 构建好的 QueueMessage 实例
   */
  public static QueueMessage of(
      String body,
      Map<String, String> headers,
      String traceId,
      Integer retryCount,
      String messageGroupKey) {
    QueueMessage message = new QueueMessage();
    message.setBody(body);
    message.setHeaders(headers == null ? new HashMap<>(4) : new HashMap<>(headers));
    message.setTraceId(StringUtils.isNotBlank(traceId) ? traceId : generateTraceId());
    message.setRetryCount(retryCount == null ? 0 : retryCount);
    long now = System.currentTimeMillis();
    message.setTimestamp(formatEpoch(now));
    message.setCreatedEpochMillis(now);
    message.setMessageGroupKey(messageGroupKey);
    return message;
  }

  /**
   * 将消息对象序列化为 JSON 字符串
   *
   * <p>如果消息为 null，返回 null。如果某些字段为 null，会设置默认值：
   *
   * <ul>
   *   <li>headers: 初始化为空 HashMap
   *   <li>retryCount: 设置为 0
   *   <li>traceId: 自动生成一个新的 UUID
   *   <li>timestamp: 设置为当前时间
   * </ul>
   *
   * @param message 消息对象
   * @return JSON 字符串，如果输入为 null 则返回 null
   */
  public static String toPayload(QueueMessage message) {
    if (message == null) {
      return null;
    }
    if (message.getHeaders() == null) {
      message.setHeaders(new HashMap<>(4));
    }
    if (message.getRetryCount() == null) {
      message.setRetryCount(0);
    }
    if (StringUtils.isBlank(message.getTraceId())) {
      message.setTraceId(generateTraceId());
    }
    if (StringUtils.isBlank(message.getTimestamp())) {
      long now = System.currentTimeMillis();
      message.setTimestamp(formatEpoch(now));
      message.setCreatedEpochMillis(now);
    } else if (message.createdEpochMillis <= 0) {
      // timestamp 但没有 epoch：尝试解析timestamp回填
      try {
        message.createdEpochMillis = LocalDateTime.parse(message.getTimestamp(), TIMESTAMP_FORMATTER)
            .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
      } catch (Exception ex) {
        // 解析失败：使用当前时间兜底，不影响业务
        message.createdEpochMillis = System.currentTimeMillis();
        message.setTimestamp(formatEpoch(message.createdEpochMillis));
      }
    }
    return YdszJson.toJson(message);
  }

  /**
   * 将 JSON 字符串反序列化为消息对象
   *
   * <p>如果序列化失败或解析异常，会尝试将原始字符串作为消息体创建新消息。 这确保了即使格式不标准的消息也能被处理。
   *
   * @param payload JSON 字符串
   * @return 消息对象，如果输入为空则返回 null
   */
  public static QueueMessage fromPayload(String payload) {
    if (StringUtils.isBlank(payload)) {
      return null;
    }
    if (payload.length() > MAX_PAYLOAD_LENGTH) {
      throw new IllegalArgumentException(
          "消息 payload 超过最大长度限制: " + payload.length() + " > " + MAX_PAYLOAD_LENGTH);
    }
    try {
      QueueMessage message = YdszJson.fromJson(payload, QueueMessage.class);
      // 反序列化返回 null 或 body 为 null（非 JSON 字符串被宽松解析）时，降级为以 payload 为 body
      if (message == null || message.getBody() == null) {
        return QueueMessage.of(payload);
      }
      if (message.getHeaders() == null) {
        message.setHeaders(new HashMap<>(4));
      }
      if (message.getRetryCount() == null) {
        message.setRetryCount(0);
      }
      if (StringUtils.isBlank(message.getTraceId())) {
        message.setTraceId(generateTraceId());
      }
      if (StringUtils.isBlank(message.getTimestamp())) {
        long now = System.currentTimeMillis();
        message.setTimestamp(formatEpoch(now));
        message.setCreatedEpochMillis(now);
      } else if (message.createdEpochMillis <= 0) {
        // 反序列化得到的 timestamp -> 回填 epoch
        try {
          message.createdEpochMillis = LocalDateTime.parse(message.getTimestamp(), TIMESTAMP_FORMATTER)
              .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
        } catch (Exception ex) {
          message.createdEpochMillis = System.currentTimeMillis();
          message.setTimestamp(formatEpoch(message.createdEpochMillis));
        }
      }
      return message;
    } catch (Exception ex) {
      return QueueMessage.of(payload);
    }
  }

  /**
   * 添加消息头
   *
   * @param key 头信息的键
   * @param value 头信息的值
   * @return 当前消息实例，支持链式调用
   */
  public QueueMessage addHeader(String key, String value) {
    if (this.headers == null) {
      this.headers = new HashMap<>(4);
    }
    this.headers.put(key, value);
    return this;
  }

  /**
   * 获取消息头
   *
   * @param key 头信息的键
   * @return 头信息的值，如果不存在返回 null
   */
  public String getHeader(String key) {
    if (this.headers == null) {
      return null;
    }
    return this.headers.get(key);
  }

  /**
   * 检查消息是否已过期（基于消息头中的 expireMillis 字段和创建时间的 epoch 毫秒）
   *
   * <p>如果未设置 expireMillis 或 createdEpochMillis，返回 false（永不过期）。
   *
   * <p>使用预计算的 {@link #createdEpochMillis} 避免每次都解析时间字符串，
   * 在高频消费路径（每秒数千次调用）下提升吞吐量。
   *
   * @return true 如果已过期，false 如果未过期或没有设置过期时间
   */
  public boolean isExpired() {
    String expireHeader = getHeader("expireMillis");
    if (expireHeader == null || createdEpochMillis <= 0) {
      return false;
    }
    try {
      long expireMillis = Long.parseLong(expireHeader);
      if (expireMillis <= 0) {
        return false;
      }
      return System.currentTimeMillis() > createdEpochMillis + expireMillis;
    } catch (NumberFormatException ex) {
      return false;
    }
  }

  /**
   * 检查消息是否为顺序消息
   *
   * @return true 如果设置了消息分组键
   */
  public boolean isSequential() {
    return messageGroupKey != null && !messageGroupKey.isEmpty();
  }

  /**
   * 增加重试次数
   *
   * @return 当前重试次数
   */
  public int incrementRetryCount() {
    if (this.retryCount == null) {
      this.retryCount = 0;
    }
    return ++this.retryCount;
  }

  /**
   * 重置消息状态
   *
   * <p>清除重试计数，更新时间戳和追踪ID。
   *
   * @return 当前消息实例，支持链式调用
   */
  public QueueMessage reset() {
    this.retryCount = 0;
    this.traceId = generateTraceId();
    long now = System.currentTimeMillis();
    this.timestamp = formatEpoch(now);
    this.createdEpochMillis = now;
    return this;
  }

  /**
   * 获取消息摘要信息
   *
   * <p>用于日志记录和问题排查。
   *
   * @return 格式化的摘要字符串
   */
  public String getSummary() {
    return String.format(
        "[traceId=%s, retry=%d, bodyLen=%d]",
        this.traceId, this.retryCount, this.body == null ? 0 : this.body.length());
  }

  /**
   * 生成新的追踪ID
   *
   * @return 格式化的追踪ID字符串
   */
  private static String generateTraceId() {
    return TracerUtils.generateTraceId();
  }

  /**
   * 格式化毫秒 epoch 为人类可读的时间字符串
   *
   * @param epochMillis 毫秒时间戳
   * @return 格式化的时间字符串
   */
  private static String formatEpoch(long epochMillis) {
    return LocalDateTime.ofInstant(Instant.ofEpochMilli(epochMillis),
        ZoneId.systemDefault()).format(TIMESTAMP_FORMATTER);
  }

  @Override
  public String toString() {
    return "QueueMessage{"
        + "body='"
        + (body != null && body.length() > 100 ? body.substring(0, 100) + "..." : body)
        + '\''
        + ", headers="
        + (headers != null ? headers.size() + " entries" : "null")
        + ", traceId='"
        + traceId
        + '\''
        + ", retryCount="
        + retryCount
        + ", timestamp='"
        + timestamp
        + '\''
        + ", messageGroupKey='"
        + messageGroupKey
        + '\''
        + '}';
  }
}
