package com.njydsz.gateway.config;

import java.util.Base64;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import com.njydsz.common.auth.model.UserInfo;
import com.njydsz.common.auth.token.TokenService;
import com.njydsz.common.cache.YdszCache;
import com.njydsz.common.cache.api.Cache;
import com.njydsz.common.cache.builder.CacheType;
import com.njydsz.common.json.YdszJson;
import com.njydsz.common.json.tree.JsonNode;
import com.njydsz.common.redis.service.ops.ReactiveStringRedisOps;
import com.njydsz.common.safe.sensitive.SensitiveUtil;
import com.njydsz.common.util.security.DigestUtils;
import com.njydsz.gateway.cache.CacheKeyBuilder;


/**
 * JWT 校验结果本地缓存。
 *
 * <p>使用 ydsz-common-cache 本地缓存 JWT 解析结果，避免每个请求重复执行 JWT 解析的 CPU 开销。
 *
 * <h3>缓存策略</h3>
 *
 * <ul>
 *   <li>缓存键: JWT Token 字符串
 *   <li>缓存值: Optional&lt;UserInfo&gt; 解析结果（空表示无效 Token）
 *   <li>TTL: 可配置（默认 10 秒）
 *   <li>最大容量: 10,000 条（防止内存溢出）
 * </ul>
 *
 * <h3>防护机制</h3>
 *
 * <ul>
 *   <li>防击穿: 使用 {@code Cache#getWithProtection} 保证同一 Token 并发请求仅一个线程执行 JWT 解析
 *   <li>防穿透: 无效 Token 以空值占位符短时缓存（2-5s 随机抖动）
 * </ul>
 *
 * <h3>多实例一致性</h3>
 *
 * <p>本实现采用 TTL 过期策略保证多实例间最终一致性。黑名单生效延迟最长为 TTL 时间（默认 10s）。
 * 对于需要即时失效的场景，建议缩短 JWT Token 过期时间（如 15min）配合 refresh token 机制。
 *
 * @since 26.10.01
 * @author ydsz-team
 */
@Slf4j
@Component
public class CachedJwtValidator {

  /** 缓存最大容量（10,000 条，防止内存溢出）。 */
  private static final long CACHE_MAX_SIZE = 10_000L;

  /** 空值占位最小过期时间（毫秒）——防穿透（无效 Token 短时缓存避免重复验签）。 */
  private static final long NULL_CACHE_MIN_MS = 2_000L;

  /** 空值占位最大过期时间（毫秒）——随机抖动防雪崩。 */
  private static final long NULL_CACHE_MAX_MS = 5_000L;

  /** Token 过期前提前失效的缓冲时间（秒），避免缓存穿透到已过期 Token。 */
  private static final long EXPIRE_BUFFER_SECONDS = 30L;

  /** 缓存 TTL（秒，通过 {@code ydsz.gateway.jwt.cache-ttl-seconds} 配置注入，默认 10s）。 */
  private final long cacheTtlSeconds;

  /** 缓存命中计数器 */
  private final AtomicLong cacheHitCount = new AtomicLong(0);

  /** 缓存未命中计数器 */
  private final AtomicLong cacheMissCount = new AtomicLong(0);

  /** 租户感知缓存键构造器（P1-1 整改：替代静态 INVALIDATION_CHANNEL 常量） */
  private final CacheKeyBuilder cacheKeyBuilder;

  /** 本地缓存实例（值包含 UserInfo 和 Token 过期时间，用于自适应 TTL） */
  private final Cache<String, JwtCacheEntry> claimsCache;

  /** Token 服务 */
  private final TokenService tokenService;

  /** 网关指标组件（可选） */
  private final GatewayMetrics gatewayMetrics;

  /**
   * C1: 响应式 Redis 操作组件（可选，用于多实例 JWT 缓存失效 Pub/Sub 广播）。
   *
   * <p>未配置时广播功能降级（仍可 TTL 最终一致性同步）；配置后通过 Pub/Sub 实现毫秒级失效传播。
   */
  private final ReactiveStringRedisOps redisOps;

  /**
   * 构造 JWT 缓存校验器。
   *
   * @param tokenService Token 服务
   * @param gatewayMetrics 网关指标组件（可选，用于记录 JWT 校验耗时）
   * @param redisOpsProvider 响应式 Redis 操作组件提供者（可选，用于 JWT 失效广播）
   * @param cacheTtlSeconds 缓存 TTL（秒），通过配置注入
   * @param cacheKeyBuilder 租户感知缓存键构造器
   */
  public CachedJwtValidator(
      TokenService tokenService,
      GatewayMetrics gatewayMetrics,
      ObjectProvider<ReactiveStringRedisOps> redisOpsProvider,
      @Value("${ydsz.gateway.jwt.cache-ttl-seconds:10}") long cacheTtlSeconds,
      CacheKeyBuilder cacheKeyBuilder) {
    this.tokenService = tokenService;
    this.gatewayMetrics = gatewayMetrics;
    this.redisOps = redisOpsProvider.getIfAvailable();
    this.cacheTtlSeconds = cacheTtlSeconds;
    this.cacheKeyBuilder = cacheKeyBuilder;
    this.claimsCache =
        YdszCache.<String, JwtCacheEntry>newBuilder()
            .type(CacheType.STRIPED)
            .name("gateway:jwt-validation")
            .expireAfterWrite(cacheTtlSeconds, TimeUnit.SECONDS)
            .maximumSize(CACHE_MAX_SIZE)
            .recordStats()
            .build();
    log.info("[JwtCache] JWT 校验缓存初始化完成, TTL={}s, maxSize={}, redisBroadcast={}",
        cacheTtlSeconds, CACHE_MAX_SIZE, (redisOps != null));

    // 注册缓存命中/未命中 Prometheus 指标
    if (gatewayMetrics != null) {
      gatewayMetrics.registerJwtCacheCounters(cacheHitCount, cacheMissCount);
    }
  }

  /**
   * C1: 订阅 JWT 失效广播频道（毫秒级多实例缓存同步）。
   *
   * <p>启动时调用，监听 JWT 失效广播频道（由 CacheKeyBuilder 生成）。收到其他网关实例发布的 JWT 摘要后，
   * 遍历本地缓存查找 SHA-256 摘要匹配的 Token 并清除，实现跨实例 TTL 同步降级为毫秒级失效。
   *
   * <p>Redis 未配置时无操作，降级为 TTL 最终一致性。
   */
  @PostConstruct
  private void subscribeToInvalidationChannel() {
    if (redisOps == null) {
      return;
    }
    redisOps.getTemplate()
        .listenToChannel(cacheKeyBuilder.jwtInvalidateChannel())
        .subscribe(
            message -> {
              String hash = message.getMessage();
              if (hash != null && !hash.isBlank()) {
                evictByHash(hash);
              }
            },
            error -> log.warn("[JwtCache] Pub/Sub 订阅异常（降级为 TTL 兜底）: {}", error.getMessage()),
            () -> log.info("[JwtCache] JWT 失效广播订阅已关闭"));
    log.info("[JwtCache] JWT 失效广播订阅已启动 (channel={})", cacheKeyBuilder.jwtInvalidateChannel());
  }

  /**
   * C1: 根据 SHA-256 摘要反查本地缓存并清除匹配的 JWT Token。
   *
   * <p>遍历缓存的所有 entry，计算每个 JWT 的 SHA-256 摘要与广播摘要比对，匹配则清除。
   * 缓存最大 10,000 条，遍历开销可忽略（通常在 Netty 线程无阻塞）。
   *
   * @param targetHash 目标 JWT Token 的 SHA-256 摘要（64 位 hex）
   */
  private void evictByHash(String targetHash) {
    claimsCache.asMap().keySet().stream()
        .filter(jwt -> targetHash.equals(DigestUtils.sha256Hex(jwt)))
        .forEach(jwt -> claimsCache.invalidate(jwt));
  }

  /**
   * 获取缓存命中率。
   *
   * @return 缓存命中率（0.0 ~ 1.0），无请求时返回 -1.0
   */
  public double getCacheHitRate() {
    long hits = cacheHitCount.get();
    long total = hits + cacheMissCount.get();
    return total > 0 ? (double) hits / total : -1.0;
  }

  /**
   * 响应式校验并解析 JWT Token（P0-C1：验签切出 Netty EventLoop）。
   *
   * <p>JWT 签名验证（HMAC-SHA256）为 CPU 密集操作，若在 Netty EventLoop 线程同步执行，
   * 高并发冷缓存场景下会阻塞事件循环、拖垮网关整体吞吐。本方法将 {@link #validateAndParse(String)}
   * 发布到 {@link Schedulers#boundedElastic()} 调度器执行，仅验签阶段切线程，不改变调用语义。
   *
   * @param jwt JWT Token 字符串
   * @return UserInfo 解析结果（无效 Token 时为 empty）的响应式信号
   */
  public Mono<UserInfo> validateAndParseReactive(String jwt) {
    if (jwt == null || jwt.isBlank()) {
      return Mono.empty();
    }
    return Mono.fromCallable(() -> validateAndParse(jwt))
        .subscribeOn(Schedulers.boundedElastic())
        .flatMap(info -> info == null ? Mono.empty() : Mono.just(info));
  }

  /**
   * 校验并解析 JWT Token（带缓存 + 防击穿/防穿透）。
   *
   * <p>优先从 Caffeine 缓存读取解析结果；缓存未命中时通过 {@link
   * com.njydsz.common.cache.api.Cache#getWithProtection} 执行解析。
   *
   * <p><b>注意：</b>本方法为同步实现，验签为 CPU 密集操作，调用方应优先使用
   * {@link #validateAndParseReactive(String)} 以避免阻塞 Reactor Netty EventLoop 线程。
   *
   * @param jwt JWT Token 字符串
   * @return UserInfo 解析结果，Token 无效时返回 null
   */
  public UserInfo validateAndParse(String jwt) {
    if (jwt == null || jwt.isBlank()) {
      return null;
    }

    long startTime = System.currentTimeMillis();
    JwtCacheEntry cached = claimsCache.getIfPresent(jwt);
    long duration = System.currentTimeMillis() - startTime;

    // P1: 自适应 TTL — 检查 Token 是否即将过期，即将过期则视为缓存未命中
    boolean isCached = cached != null && !cached.isExpiringSoon(EXPIRE_BUFFER_SECONDS);
    if (isCached) {
      cacheHitCount.incrementAndGet();
      recordMetrics(duration, true);
      return cached.userInfo();
    }
    if (cached != null) {
      // 缓存存在但 Token 即将过期，主动移除避免缓存穿透到过期 Token
      claimsCache.invalidate(jwt);
      log.debug("[JwtCache] Token 即将过期，主动移除缓存 jwt={}", maskToken(jwt));
    }

    // 缓存未命中，使用带防护的加载（防击穿 + 防穿透）
    cacheMissCount.incrementAndGet();
    startTime = System.currentTimeMillis();
    JwtCacheEntry result =
        claimsCache.getWithProtection(
            jwt, this::parseTokenToEntry, NULL_CACHE_MIN_MS, NULL_CACHE_MAX_MS);
    duration = System.currentTimeMillis() - startTime;

    recordMetrics(duration, false);
    return result == null ? null : result.userInfo();
  }

  /**
   * 执行实际 JWT 解析并构建缓存条目（作为 CacheProtectionGuard 的加载器）。
   *
   * <p>防击穿保证同一 key 并发时该方法仅被调用一次。返回的 {@link JwtCacheEntry} 包含 UserInfo 和 Token
   * 过期时间，用于自适应 TTL 判断。返回 {@code null} 表示无效 Token。
   *
   * @param jwt JWT Token 字符串
   * @return 缓存条目（含过期时间），无效返回 null
   */
  private JwtCacheEntry parseTokenToEntry(String jwt) {
    if (!tokenService.validateAccessToken(jwt)) {
      return null;
    }
    try {
      UserInfo userInfo = tokenService.parseAccessToken(jwt);
      if (userInfo == null) {
        return null;
      }
      long expiration = extractExpiration(jwt);
      return new JwtCacheEntry(userInfo, expiration);
    } catch (Exception e) {
      log.warn("[JwtCache] 解析 JWT 失败: {}", e.getMessage());
      return null;
    }
  }

  /**
   * 从 JWT Token 中提取过期时间（exp claim）。
   *
   * <p>使用 JJWT 解析 payload，无需完整验签（验签已在 validateAccessToken 完成）。
   *
   * @param jwt JWT Token
   * @return 过期时间（epoch 毫秒），解析失败返回 0
   */
  private long extractExpiration(String jwt) {
    try {
      String[] parts = jwt.split("\\.");
      if (parts.length < 2) {
        return 0L;
      }
      String payload = new String(Base64.getUrlDecoder().decode(parts[1]));
      JsonNode node = YdszJson.readTree(payload);
      JsonNode expNode = node.get("exp");
      if (expNode != null && expNode.isNumber()) {
        return expNode.asLong() * 1_000L;
      }
      return 0L;
    } catch (Exception e) {
      log.debug("[JwtCache] 提取 Token 过期时间失败: {}", e.getMessage());
      return 0L;
    }
  }

  /**
   * JWT 缓存条目（包含用户信息和 Token 过期时间）。
   *
   * <p>用于实现自适应 TTL：当 Token 即将过期时，即使缓存未过期也视为缓存未命中，
   * 避免缓存穿透到已失效的 Token。
   *
   * @param userInfo 用户信息（null 表示无效 Token）
   * @param expirationAtEpochMs Token 过期时间戳（epoch 毫秒），0 表示未知
   */
  private record JwtCacheEntry(UserInfo userInfo, long expirationAtEpochMs) {

    /**
     * 检查 Token 是否即将过期。
     *
     * @param bufferSeconds 过期前提前失效的缓冲时间（秒）
     * @return true=即将过期（应视为缓存未命中）
     */
    boolean isExpiringSoon(long bufferSeconds) {
      if (expirationAtEpochMs <= 0) {
        // 未知过期时间，依赖缓存 TTL 兜底
        return false;
      }
      long bufferMs = bufferSeconds * 1_000L;
      return System.currentTimeMillis() + bufferMs >= expirationAtEpochMs;
    }
  }

  /**
   * 失效单个 Token（黑名单加入后清除缓存 + C1: 广播到其他实例）。
   *
   * <p>本地缓存移除后，通过 Redis Pub/Sub JWT 失效广播频道广播 JWT SHA-256 摘要，
   * 订阅该频道的其他网关实例将毫秒级接收并清除各自本地缓存中对应的 Token。
   *
   * <p>Redis 未配置时降级为 TTL 最终一致性（最长 {@code cacheTtlSeconds} 秒自动同步）。
   *
   * @param jwt 需要失效的 JWT Token
   */
  public void invalidate(String jwt) {
    if (jwt == null || jwt.isBlank()) {
      return;
    }
    claimsCache.invalidate(jwt);
    log.debug("[JwtCache] Token 已从本地缓存移除 jwt={}", maskToken(jwt));

    // C1: 广播 SHA-256 摘要到其他网关实例（fire-and-forget，失败不影响主流程）
    if (redisOps != null) {
      String hash = DigestUtils.sha256Hex(jwt);
      redisOps.getTemplate()
          .convertAndSend(cacheKeyBuilder.jwtInvalidateChannel(), hash)
          .subscribe(
              null,
              error -> log.debug("[JwtCache] JWT 失效广播发送失败（降级为 TTL 兜底）: {}", error.getMessage()));
    }
  }

  /**
   * 手动清除缓存（供配置刷新时调用）。
   */
  public void invalidateAll() {
    claimsCache.invalidateAll();
    log.info("[JwtCache] 缓存已手动清除");
  }

  /**
   * 获取缓存统计信息。
   *
   * @return Caffeine 缓存统计快照的字符串表示
   */
  public String getCacheStats() {
    return claimsCache.getStats().toString();
  }

  /**
   * 记录 JWT 校验耗时指标。
   *
   * @param durationMs 耗时（毫秒）
   * @param cached 是否命中缓存
   */
  private void recordMetrics(long durationMs, boolean cached) {
    if (gatewayMetrics == null) {
      return;
    }
    try {
      gatewayMetrics.recordJwtValidationDuration(durationMs, cached);
    } catch (Exception e) {
      // 指标记录失败不影响主流程
      log.debug("[JwtCache] 记录指标失败: {}", e.getMessage());
    }
  }

  /**
   * Token 脱敏。
   *
   * @param jwt JWT Token
   * @return 脱敏后的字符串
   */
  private String maskToken(String jwt) {
    return SensitiveUtil.defaultDesensitize(jwt, '*');
  }

  /**
   * 销毁时清理全部缓存（Spring 容器关闭时由 {@link PreDestroy} 触发）。
   */
  @PreDestroy
  public void cleanup() {
    claimsCache.invalidateAll();
    log.info("[JwtCache] 缓存已清理");
  }
}
