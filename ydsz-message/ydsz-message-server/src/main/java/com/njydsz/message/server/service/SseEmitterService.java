package com.njydsz.message.server.service;


import java.io.IOException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import com.njydsz.common.locales.util.I18n;
import com.njydsz.common.thread.util.ExecutorUtils;

/**
 * SSE 发射器服务（批次进度推送，支持 Last-Event-ID 断线重连）。
 *
 * <p>管理所有活跃的 SSE 连接，按 batchId 聚合，支持向特定批次的所有订阅者广播进度更新。
 *
 * <p><b>P3-1: Last-Event-ID 断线重连</b>
 *
 * <ul>
 *   <li>每个 SSE 事件携带递增的 {@code id} 字段（批次级单调递增）
 *   <li>每个批次保留最近 {@link #EVENT_LOG_SIZE} 条事件日志（供断线重连回放）
 *   <li>客户端重连时在 {@code Last-Event-ID} Header 携带上次收到的最后一个事件 ID
 *   <li>服务端检测缺失区间，自动重放 {@code initial}（快照）+ {@code progress}（增量）事件链
 * </ul>
 *
 * <p>使用方式：
 *
 * <ol>
 *   <li>客户端调用 {@code GET /api/message/batch/progress/{batchId}/sse} 获取 SseEmitter
 *   <li>后端在处理过程中调用 {@code broadcastProgress(batchId, progress)}
 *   <li>客户端断线后重连时带上 {@code Last-Event-ID} Header 以恢复缺失的进度
 * </ol>
 *
 * @author ydsz-team
 * @since 26.10.01
 */
@Slf4j
@Service
public class SseEmitterService {
  /** 集合初始容量 */
  private static final int COLLECTION_CAPACITY = 16;


  /** 默认 SSE 超时时间（5 分钟） */
  private static final long DEFAULT_TIMEOUT_MS = 5 * 60 * 1000L;

  /** 每个批次保留的事件日志条数上限（环形缓冲区，超过时丢弃最旧条目） */
  private static final int EVENT_LOG_SIZE = 100;

  /** 每个批次最大并发 SSE 连接数 */
  private static final int MAX_CONNECTIONS_PER_BATCH = 50;

  /** SSE 心跳间隔（秒），防止 nginx/proxy 超时断开（nginx 默认 60s） */
  private static final long HEARTBEAT_INTERVAL_SECONDS = 30L;

  /** 活跃订阅总数上限（全局） */
  private static final int MAX_TOTAL_CONNECTIONS = 500;

  /** 活跃 SSE 订阅（batchId → emitter 列表） */
  private final Map<String, List<SseEmitterSubscription>> subscriptions = new ConcurrentHashMap<>();

  /** 批次事件日志（batchId → 有序事件列表），供 Last-Event-ID 重连回放 */
  private final Map<String, List<SseEventEntry>> eventLogs = new ConcurrentHashMap<>();

  /** 批次事件 ID 生成器（batchId → 递增计数器） */
  private final Map<String, AtomicLong> eventIdGenerators = new ConcurrentHashMap<>();

  /**
   * 批次最后活动时间（batchId → 毫秒时间戳）。
   *
   * <p>26.11.06 新增：历史实现 {@code eventLogs}/{@code eventIdGenerators} 以 batchId 为键只增不减，
   * 订阅清空后键仍永久保留，长期运行会缓慢泄漏内存。心跳时据此清理过期批次。
   */
  private final Map<String, Long> batchLastActivity = new ConcurrentHashMap<>();

  /** 批次无活动保留时长（分钟），超过则由心跳清理事件日志与 ID 生成器 */
  private static final long BATCH_TTL_MINUTES = 10L;

  /** 心跳调度器（单线程，定期向所有活跃连接发送心跳）。统一走 ydsz-common-thread（YDIZ-CONC-001）。 */
  private final ScheduledExecutorService heartbeatScheduler =
      ExecutorUtils.newScheduledThreadPool(1, "sse-heartbeat-");

  /** 服务启动标志（用于延迟启动心跳） */
  private volatile boolean started = false;

  /**
   * 为指定批次创建新的 SSE 订阅。
   *
   * @param batchId 批次 ID
   * @return SseEmitter（已配置超时与完成回调）
   */
  public SseEmitter subscribe(String batchId) {
    return subscribe(batchId, DEFAULT_TIMEOUT_MS, null, null);
  }

  /**
   * 为指定批次创建新的 SSE 订阅（含初始快照）。
   *
   * <p>建立连接后立即发送一条 initial 事件，携带当前进度快照， 客户端无需等待下一次推送即可渲染初始状态。
   *
   * @param batchId 批次 ID
   * @param initialSnapshot 初始进度快照（可为 null）
   * @return SseEmitter
   */
  public SseEmitter subscribe(String batchId, Object initialSnapshot) {
    return subscribe(batchId, DEFAULT_TIMEOUT_MS, initialSnapshot, null);
  }

  /**
   * 为指定批次创建新的 SSE 订阅（含 Last-Event-ID 断线重连）。
   *
   * <p>当客户端携带 {@code Last-Event-ID} Header 重连时，服务端子程序将重放该 ID 之后所有缺失的事件
   * （initial 快照 + 增量 progress）。 旧事件 ID 对应的事件已被环形缓冲区覆盖时，退化为发送当前快照等同首次订阅。
   *
   * @param batchId 批次 ID
   * @param initialSnapshot 初始进度快照（可为 null）
   * @param lastEventId 客户端上次收到的事件 ID（可为 null，表示首次订阅）
   * @return SseEmitter
   */
  public SseEmitter subscribe(String batchId, Object initialSnapshot, String lastEventId) {
    return subscribe(batchId, DEFAULT_TIMEOUT_MS, initialSnapshot, lastEventId);
  }

  /**
   * 为指定批次创建新的 SSE 订阅（自定义超时，支持 Last-Event-ID 重连）。
   *
   * @param batchId 批次 ID
   * @param timeoutMs 超时毫秒数
   * @param initialSnapshot 初始进度快照（可为 null）
   * @param lastEventId 客户端上次收到的事件 ID（可为 null）
   * @return SseEmitter
   */
  public SseEmitter subscribe(
      String batchId, long timeoutMs, Object initialSnapshot, String lastEventId) {
    // 连接数限制校验
    if (!tryAcquireConnection(batchId)) {
      log.warn(I18n.message("message.log.other.SSE_batchId_{}.19433a"), batchId);
      SseEmitter emitter = new SseEmitter(1000L);
      try {
        emitter.send(SseEmitter.event().name("error").data("连接数超限,请稍后重试"));
      } catch (IOException e) {
        // ignore
      }
      emitter.complete();
      return emitter;
    }
    // 首次订阅时启动心跳调度
    startHeartbeatIfNeeded();
    SseEmitter emitter = new SseEmitter(timeoutMs);
    String subscriptionId = UUID.randomUUID().toString();
    SseEmitterSubscription subscription = new SseEmitterSubscription(subscriptionId, batchId, emitter, lastEventId);
    subscriptions.computeIfAbsent(batchId, k -> new CopyOnWriteArrayList<>()).add(subscription);

    // P3-1: Last-Event-ID 断线重连 —— 检测并播放缺失的事件
    if (lastEventId != null && !lastEventId.isEmpty()) {
      List<SseEventEntry> missedEvents = getMissedEvents(batchId, lastEventId);
      if (!missedEvents.isEmpty()) {
        log.info(
            "[SSE] Last-Event-ID 重连: batchId={} lastEventId={} replayCount={}",
            batchId,
            lastEventId,
            missedEvents.size());
        for (SseEventEntry entry : missedEvents) {
          try {
            emitter.send(
                SseEmitter.event()
                    .id(String.valueOf(entry.getEventId()))
                    .name(entry.getEventType())
                    .data(entry.getData()));
          } catch (IllegalStateException | IOException e) {
            log.debug(I18n.message("message.log.other.SSE_batchId_{}_err_{}.039322"), batchId, e.getMessage());
            break;
          }
        }
        // 注册清理回调后直接返回（不重复发 initial）
        registerCleanupHandlers(batchId, subscription);
        return emitter;
      }
      // lastEventId 太旧（已被环形缓冲区覆盖），退化发送当前快照
      log.debug(
          "[SSE] Last-Event-ID 已过期,退化快照重发: batchId={} lastEventId={}", batchId, lastEventId);
    }

    // 首次订阅或 lastEventId 过期 —— 发送当前快照
    if (initialSnapshot != null) {
      long eventId = nextEventId(batchId);
      String eventIdStr = String.valueOf(eventId);
      try {
        SseEmitter.SseEventBuilder event =
            SseEmitter.event().id(eventIdStr).name("initial").data(initialSnapshot);
        emitter.send(event);
        recordEvent(batchId, eventIdStr, "initial", initialSnapshot);
      } catch (IllegalStateException | IOException e) {
        log.debug(I18n.message("message.log.other.SSE_batchId_{}_err_{}.7ab04a"), batchId, e.getMessage());
        removeSubscription(subscription);
        return emitter;
      }
    }

    // 超时或连接关闭时清理
    registerCleanupHandlers(batchId, subscription);
    return emitter;
  }

  /**
   * 向指定批次的所有订阅者广播进度更新。
   *
   * <p>事件自动分配递增 ID 并记录到事件日志，供后续 Last-Event-ID 重连回放。
   *
   * @param batchId 批次 ID
   * @param eventData 事件数据（任意可序列化对象）
   */
  public void broadcastProgress(String batchId, Object eventData) {
    List<SseEmitterSubscription> subs = subscriptions.get(batchId);
    if (subs == null || subs.isEmpty()) {
      return;
    }
    // 分配事件 ID 并记录到事件日志
    long eventId = nextEventId(batchId);
    String eventIdStr = String.valueOf(eventId);
    recordEvent(batchId, eventIdStr, "progress", eventData);

    List<SseEmitterSubscription> deadSubs = new ArrayList<>(COLLECTION_CAPACITY);
    for (SseEmitterSubscription sub : subs) {
      try {
        sub.getEmitter().send(
            SseEmitter.event().id(eventIdStr).name("progress").data(eventData));
      } catch (IllegalStateException | IOException e) {
        log.debug(I18n.message("message.log.other.SSE_batchId_{}_subId_{}_err_{}.ade44d"),
            batchId, sub.getSubscriptionId(), e.getMessage());
        deadSubs.add(sub);
      }
    }
    if (!deadSubs.isEmpty()) {
      subs.removeAll(deadSubs);
    }
  }

  /**
   * 移除指定订阅。
   *
   * @param subscription 待移除的订阅
   */
  private void removeSubscription(SseEmitterSubscription subscription) {
    List<SseEmitterSubscription> subs = subscriptions.get(subscription.getBatchId());
    if (subs != null) {
      subs.remove(subscription);
    }
  }

  /**
   * 注册清理回调（连接完成或超时时移除订阅）。
   *
   * @param batchId 批次 ID
   * @param subscription 订阅信息
   */
  private void registerCleanupHandlers(String batchId, SseEmitterSubscription subscription) {
    SseEmitter emitter = subscription.getEmitter();
    emitter.onCompletion(() -> {
      log.debug(I18n.message("message.log.other.SSE_batchId_{}_subId_{}.83391c"), batchId, subscription.getSubscriptionId());
      removeSubscription(subscription);
    });
    emitter.onTimeout(() -> {
      log.debug(I18n.message("message.log.other.SSE_batchId_{}_subId_{}.d5e051"), batchId, subscription.getSubscriptionId());
      removeSubscription(subscription);
      emitter.complete();
    });
    emitter.onError(e -> {
      log.debug(I18n.message("message.log.other.SSE_batchId_{}_subId_{}_err_{}.a77f31"),
          batchId, subscription.getSubscriptionId(), e.getMessage());
      removeSubscription(subscription);
    });
  }

  /**
   * 获取批次下一个递增事件 ID。
   *
   * @param batchId 批次 ID
   * @return 事件 ID
   */
  private long nextEventId(String batchId) {
    batchLastActivity.put(batchId, System.currentTimeMillis());
    return eventIdGenerators.computeIfAbsent(batchId, k -> new AtomicLong(0)).incrementAndGet();
  }

  /**
   * 记录事件到日志（环形缓冲区，超过上限时丢弃最旧条目）。
   *
   * @param batchId 批次 ID
   * @param eventIdStr 事件 ID 字符串
   * @param eventType 事件类型
   * @param eventData 事件数据
   */
  private void recordEvent(String batchId, String eventIdStr, String eventType, Object eventData) {
    batchLastActivity.put(batchId, System.currentTimeMillis());
    long eventId = Long.parseLong(eventIdStr);
    SseEventEntry entry = new SseEventEntry(eventId, batchId, eventType, eventData);
    List<SseEventEntry> log = eventLogs.computeIfAbsent(batchId, k -> new CopyOnWriteArrayList<>());
    synchronized (log) {
      log.add(entry);
      if (log.size() > EVENT_LOG_SIZE) {
        log.remove(0);
      }
    }
  }

  /**
   * 获取 lastEventId 之后缺失的事件列表。
   *
   * @param batchId 批次 ID
   * @param lastEventId 客户端最后收到的事件 ID
   * @return 缺失的事件列表，若 lastEventId 已过期则返回空列表
   */
  private List<SseEventEntry> getMissedEvents(String batchId, String lastEventId) {
    List<SseEventEntry> log = eventLogs.get(batchId);
    if (log == null || log.isEmpty()) {
      return new ArrayList<>(0);
    }
    long lastId;
    try {
      lastId = Long.parseLong(lastEventId);
    } catch (NumberFormatException e) {
      return new ArrayList<>(0);
    }
    List<SseEventEntry> missed = new ArrayList<>(log.size());
    for (SseEventEntry entry : log) {
      if (entry.getEventId() > lastId) {
        missed.add(entry);
      }
    }
    // 如果找不到比 lastEventId 更新的事件（已被环形缓冲区覆盖），返回空列表
    return missed;
  }

  /**
   * 获取指定批次的当前订阅数量。
   *
   * @param batchId 批次 ID
   * @return 订阅数量
   */
  public int getSubscriptionCount(String batchId) {
    List<SseEmitterSubscription> subs = subscriptions.get(batchId);
    return subs == null ? 0 : subs.size();
  }

  /**
   * 获取全局活跃订阅总数。
   *
   * @return 全局订阅数量
   */
  public int getTotalSubscriptionCount() {
    return subscriptions.values().stream().mapToInt(List::size).sum();
  }

  /**
   * 尝试获取连接许可（批次级 + 全局级双重限流）。
   *
   * @param batchId 批次 ID
   * @return true 表示获取成功，false 表示超限
   */
  private boolean tryAcquireConnection(String batchId) {
    // 全局限制
    if (getTotalSubscriptionCount() >= MAX_TOTAL_CONNECTIONS) {
      return false;
    }
    // 批次级限制
    List<SseEmitterSubscription> subs = subscriptions.get(batchId);
    return subs == null || subs.size() < MAX_CONNECTIONS_PER_BATCH;
  }

  /**
   * 启动心跳调度（仅启动一次）。
   */
  private void startHeartbeatIfNeeded() {
    if (started) {
      return;
    }
    synchronized (this) {
      if (started) {
        return;
      }
      started = true;
      heartbeatScheduler.scheduleAtFixedRate(
          this::sendHeartbeat,
          HEARTBEAT_INTERVAL_SECONDS,
          HEARTBEAT_INTERVAL_SECONDS,
          TimeUnit.SECONDS);
    }
  }

  /**
   * 容器关闭时优雅停止心跳调度器。
   *
   * <p>心跳线程池经 ydsz-common-thread 创建为非守护线程， 必须在应用关闭时主动 shutdown，避免阻塞 JVM 退出。
   */
  @PreDestroy
  public void shutdownHeartbeatScheduler() {
    heartbeatScheduler.shutdownNow();
  }

  /**
   * 清理超过 {@link #BATCH_TTL_MINUTES} 无活动的批次数据。
   *
   * <p>26.11.06 新增：{@code eventLogs}/{@code eventIdGenerators}/{@code batchLastActivity}
   * 以 batchId 为键累积，订阅清空后若无清理会永久驻留。这里在心跳中按 TTL 统一回收；
   * 同时清理 {@code subscriptions} 中的空列表，避免同类泄漏。
   */
  private void evictExpiredBatches() {
    long ttlMillis = BATCH_TTL_MINUTES * 60L * 1000L;
    long now = System.currentTimeMillis();
    Iterator<Map.Entry<String, Long>> it = batchLastActivity.entrySet().iterator();
    while (it.hasNext()) {
      Map.Entry<String, Long> entry = it.next();
      Long last = entry.getValue();
      if (last != null && now - last > ttlMillis) {
        String batchId = entry.getKey();
        // 仍有活跃订阅的批次不得清理（异常路径下 batchLastActivity 可能缺失更新）
        List<SseEmitterSubscription> subs = subscriptions.get(batchId);
        if (subs != null && !subs.isEmpty()) {
          continue;
        }
        it.remove();
        eventLogs.remove(batchId);
        eventIdGenerators.remove(batchId);
        subscriptions.remove(batchId);
        log.debug("[SseEmitterService] 已清理过期批次: batchId={}", batchId);
      }
    }
    // 顺手清掉没有对应活动记录的空气_subscription 列表
    subscriptions.values().removeIf(List::isEmpty);
  }

  /**
   * 向所有活跃连接发送心跳事件（注释类型，不占用事件 ID）。
   *
   * <p> nginx 默认 60 秒无数据则关闭连接，30 秒心跳可确保连接持续。 心跳使用 SSE comment 格式（冒号开头），不影响业务事件。
   */
  private void sendHeartbeat() {
    try {
      evictExpiredBatches();
      for (Map.Entry<String, List<SseEmitterSubscription>> entry : subscriptions.entrySet()) {
        List<SseEmitterSubscription> subs = entry.getValue();
        if (subs == null || subs.isEmpty()) {
          continue;
        }
        List<SseEmitterSubscription> dead = new ArrayList<>(2);
        for (SseEmitterSubscription sub : subs) {
          try {
            sub.getEmitter().send(SseEmitter.event().comment("heartbeat"));
          } catch (IllegalStateException | IOException e) {
            dead.add(sub);
          }
        }
        if (!dead.isEmpty()) {
          subs.removeAll(dead);
        }
      }
    } catch (Exception e) {
      log.warn(I18n.message("message.log.other.SSE_err_{}.19d356"), e.getMessage());
    }
  }
}
