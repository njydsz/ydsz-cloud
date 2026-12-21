package com.njydsz.common.safe.crypto;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

import com.njydsz.common.safe.cache.ConcurrentTtlSafeCache;
import com.njydsz.common.safe.cache.SafeCache;

/**
 * 防重放 Nonce 缓存。
 *
 * <p>用于接口签名防重放攻击的 nonce 存储，支持：
 *
 * <ul>
 *   <li>TTL 自动过期：nonce 在指定时间后自动失效
 *   <li>定时清理任务：{@link #cleanExpiredNonces()} 定期清理过期 nonce
 *   <li>容量限制：最大 10000 条，避免内存膨胀
 * </ul>
 *
 * <p>当 ydzs-common-cache 在 classpath 时，底层使用 Caffeine 语义的缓存实现；
 * 否则退化为基于 ConcurrentHashMap + TTL 的兜底实现。
 *
 * <p><b>使用示例：</b>
 *
 * <pre>{@code
 * @Autowired
 * private NonceCache nonceCache;
 *
 * public void verifyRequest(String nonce, long timestamp) {
 *     if (nonceCache.exists(nonce)) {
 *         throw new BusinessException("请求已处理，请勿重复提交");
 *     }
 *     nonceCache.put(nonce);
 *     // 继续处理请求...
 * }
 * }</pre>
 *
 * @author ydsz-team
 * @since 26.10.01
 */
public class NonceCache {

  private static final Logger LOG = LoggerFactory.getLogger(NonceCache.class);

  /** 默认过期时间（秒），5 分钟 */
  private static final long DEFAULT_EXPIRE_SECONDS = 300;

  /** 默认最大缓存容量 */
  private static final long DEFAULT_MAX_SIZE = 10000;

  /** nonce 缓存，使用 SafeCache 抽象（ydsz-common-cache 可用时为 Cache 实现，否则为 ConcurrentTtlSafeCache） */
  private final SafeCache<String, Long> cache;

  /** 过期时间（秒） */
  private final long expireSeconds;

  /** 统计：累计添加的 nonce 数量 */
  private final AtomicLong putCount = new AtomicLong(0);

  /** 统计：累计被拒绝的重复 nonce 数量 */
  private final AtomicLong rejectCount = new AtomicLong(0);

  /** 构建 Nonce 缓存（使用默认配置），底层使用 ConcurrentTtlSafeCache 兜底。 */
  public NonceCache() {
    this(DEFAULT_EXPIRE_SECONDS, DEFAULT_MAX_SIZE);
  }

  /**
   * 构建 Nonce 缓存。
   *
   * @param expireSeconds 过期时间（秒）
   * @param maxSize 最大缓存容量
   */
  public NonceCache(long expireSeconds, long maxSize) {
    this.expireSeconds = expireSeconds;
    // 当外部直接构造时（无 Spring 容器），退化为 ConcurrentTtlSafeCache 兜底
    this.cache = new ConcurrentTtlSafeCache<>(expireSeconds, TimeUnit.SECONDS, maxSize);

    LOG.info("Nonce 缓存已初始化(兜底模式): expire={}s, maxSize={}", expireSeconds, maxSize);
  }

  /**
   * 构建 Nonce 缓存（注入 SafeCache，由 Spring 容器配置时调用）。
   *
   * @param cache 缓存实现（由容器根据 ydzs-common-cache 可用性选择）
   * @param expireSeconds 过期时间（秒）
   */
  public NonceCache(SafeCache<String, Long> cache, long expireSeconds) {
    this.expireSeconds = expireSeconds;
    this.cache = cache;

    LOG.info("Nonce 缓存已初始化(托管模式): expire={}s, cacheClass={}",
        expireSeconds, cache.getClass().getSimpleName());
  }

  /**
   * 检查 nonce 是否已存在。
   *
   * @param nonce 待检查的 nonce
   * @return 存在返回 true，不存在返回 false
   */
  public boolean exists(String nonce) {
    return cache.getIfPresent(nonce) != null;
  }

  /**
   * 存入 nonce。
   *
   * <p>如果 nonce 已存在，返回 false（表示请求重放）。 如果 nonce 不存在，存入并返回 true。
   *
   * @param nonce 待存入的 nonce
   * @return 存入成功返回 true，nonce 已存在返回 false
   */
  public boolean put(String nonce) {
    return put(nonce, System.currentTimeMillis());
  }

  /**
   * 存入 nonce（带时间戳）。
   *
   * @param nonce nonce 值
   * @param timestamp 时间戳
   * @return 存入成功返回 true，nonce 已存在返回 false
   */
  public boolean put(String nonce, long timestamp) {
    // 使用 putIfAbsent 保证原子性，避免并发请求同时通过检查
    Long previous = cache.putIfAbsent(nonce, timestamp);
    if (previous != null) {
      rejectCount.incrementAndGet();
      return false;
    }
    putCount.incrementAndGet();
    return true;
  }

  /**
   * 校验并消费 nonce（原子操作）。
   *
   * <p>用于接口签名防重放场景，将"检查 nonce 是否存在"和"存入 nonce"合并为原子操作， 避免并发请求同时通过检查。如果 nonce 已存在，表示请求重放，返回 false。
   *
   * <p><b>使用示例：</b>
   *
   * <pre>{@code
   * @Autowired
   * private NonceCache nonceCache;
   *
   * public void verifySignature(String nonce, String signature, String body) {
   *     // 原子校验 nonce 是否重复
   *     if (!nonceCache.verifyAndConsume(nonce)) {
   *         throw new BusinessException("请求已处理，请勿重复提交");
   *     }
   *     // 继续处理请求...
   * }
   * }</pre>
   *
   * @param nonce 待校验的 nonce
   * @return true 表示 nonce 首次出现（可继续处理），false 表示重复请求（应拒绝）
   */
  public boolean verifyAndConsume(String nonce) {
    if (nonce == null || nonce.isEmpty()) {
      return false;
    }
    return put(nonce, System.currentTimeMillis());
  }

  /**
   * 存入 nonce 并设置独立的过期时间。
   *
   * <p>注意：底层缓存的过期时间多为全局设置，此方法存入的 nonce 仍使用全局 expireSeconds。
   *
   * @param nonce nonce 值
   * @param expireSeconds 独立过期时间（秒）（预留参数，当前使用全局配置）
   * @param timestamp timestamp 参数
   * @return 存入成功返回 true，nonce 已存在返回 false
   */
  public boolean put(String nonce, long timestamp, long expireSeconds) {
    return put(nonce, timestamp);
  }

  /**
   * 移除指定 nonce。
   *
   * @param nonce 待移除的 nonce
   */
  public void remove(String nonce) {
    cache.invalidate(nonce);
  }

  /** 清空所有 nonce。 */
  public void clear() {
    cache.invalidateAll();
    LOG.info("Nonce 缓存已清空");
  }

  /**
   * 获取当前缓存大小。
   *
   * @return 缓存条目数
   */
  public long size() {
    return cache.estimatedSize();
  }

  /**
   * 获取过期时间（秒）。
   *
   * @return 过期时间
   */
  public long getExpireSeconds() {
    return expireSeconds;
  }

  /**
   * 累计添加的 nonce 数量。
   *
   * @return 添加次数
   */
  public long getPutCount() {
    return putCount.get();
  }

  /**
   * 累计被拒绝的重复 nonce 数量。
   *
   * @return 拒绝次数
   */
  public long getRejectCount() {
    return rejectCount.get();
  }

  /**
   * 定时清理过期 nonce。
   *
   * <p>底层缓存的 TTL 多为懒清理（访问时触发），此定时任务主动触发清理，确保不占用内存。
   * 执行频率默认 60 秒，可通过 {@code ydsz.safe.nonce-clean-interval} 配置。
   * <p><b>YDIZ-CONC-006 豁免说明</b>：节点本地缓存：仅触发本节点缓存的过期清理
   */
  @Scheduled(
      fixedRateString = "${ydsz.safe.nonce-clean-interval:60000}",
      initialDelayString = "${ydsz.safe.nonce-clean-initial-delay:60000}")
  public void cleanExpiredNonces() {
    long before = cache.estimatedSize();
    cache.cleanUp();
    long after = cache.estimatedSize();
    long cleaned = before - after;

    if (cleaned > 0) {
      LOG.info("Nonce 缓存定时清理完成: 清理前={}, 清理后={}, 清理数量={}", before, after, cleaned);
    }
  }
}
