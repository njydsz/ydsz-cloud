package com.njydsz.common.cache;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import com.njydsz.common.cache.api.Cache;
import com.njydsz.common.cache.api.LoadingCache;
import com.njydsz.common.cache.listener.RemovalCause;
import com.njydsz.common.cache.stats.CacheStats;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link YdszCache} 核心行为钉住测试。
 *
 * <p>本类存在的理由：`ydsz-common-cache` 是全部业务模块共用的本地缓存底座，
 * 此前仅有 ArchUnit 纯度测试，运行期行为零覆盖（JaCoCo 覆盖率 0%，构建期
 * {@code jacoco:check} 直接判红）。缓存的淘汰、过期、统计、防穿透语义一旦回归，
 * 影响面是全平台，必须用可执行断言钉住。
 *
 * @author ydsz-team
 * @since 26.12.01
 */
@DisplayName("YdszCache：本地缓存核心行为")
class YdszCacheTest {

  @Nested
  @DisplayName("Builder 参数校验")
  class BuilderValidation {

    @Test
    @DisplayName("maximumSize=0 / 1 非法")
    void should_reject_invalid_maximum_size() {
      assertThatThrownBy(() -> YdszCache.newBuilder().maximumSize(0).build())
          .isInstanceOf(IllegalArgumentException.class);
      assertThatThrownBy(() -> YdszCache.newBuilder().maximumSize(1).build())
          .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("expireAfterWrite 与 expireAfterAccess 不可同时设置")
    void should_reject_conflicting_expiration_strategies() {
      assertThatThrownBy(
              () ->
                  YdszCache.newBuilder()
                      .expireAfterWrite(10, TimeUnit.SECONDS)
                      .expireAfterAccess(10, TimeUnit.SECONDS)
                      .build())
          .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("设置了时长但缺少时间单位时拒绝构建")
    void should_reject_duration_without_unit() {
      assertThatThrownBy(() -> YdszCache.newBuilder().expireAfterWrite(5, null).build())
          .isInstanceOf(IllegalArgumentException.class);
      assertThatThrownBy(() -> YdszCache.newBuilder().refreshAfterWrite(5, null).build())
          .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("stripes < 1 / initialCapacity < 0 非法")
    void should_reject_invalid_structural_params() {
      assertThatThrownBy(() -> YdszCache.newBuilder().stripes(0).build())
          .isInstanceOf(IllegalArgumentException.class);
      assertThatThrownBy(() -> YdszCache.newBuilder().initialCapacity(-1).build())
          .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("空值 TTL 区间参数非法时拒绝")
    void should_reject_invalid_null_value_ttl() {
      assertThatThrownBy(() -> YdszCache.newBuilder().nullValueExpire(0, 10, TimeUnit.SECONDS))
          .isInstanceOf(IllegalArgumentException.class);
      assertThatThrownBy(() -> YdszCache.newBuilder().nullValueExpire(10, 5, TimeUnit.SECONDS))
          .isInstanceOf(IllegalArgumentException.class);
      assertThatThrownBy(() -> YdszCache.newBuilder().nullValueExpire(10, 10, null))
          .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("未配置 loader 时 buildLoadingCache 抛 IllegalStateException")
    void should_require_loader_for_loading_cache() {
      assertThatThrownBy(() -> YdszCache.newBuilder().maximumSize(10).buildLoadingCache())
          .isInstanceOf(IllegalStateException.class);
    }
  }

  @Nested
  @DisplayName("基础读写操作")
  class BasicOperations {

    @Test
    @DisplayName("put / getIfPresent / containsKey 基本语义")
    void should_put_and_read_back() {
      Cache<String, String> cache = YdszCache.<String, String>newBuilder().maximumSize(10).build();

      cache.put("k1", "v1");

      assertThat(cache.getIfPresent("k1")).isEqualTo("v1");
      assertThat(cache.containsKey("k1")).isTrue();
      assertThat(cache.getIfPresent("missing")).isNull();
    }

    @Test
    @DisplayName("null 键返回 null 且不计入统计、不写入")
    void should_ignore_null_key() {
      Cache<String, String> cache = YdszCache.<String, String>newBuilder().maximumSize(10).build();

      assertThat(cache.getIfPresent(null)).isNull();

      cache.put(null, "v");

      assertThat(cache.estimatedSize()).isZero();
      assertThat(cache.getStats().getTotalAccessCount()).isZero();
    }

    @Test
    @DisplayName("remove 返回旧值，clear 清空全部条目")
    void should_remove_and_clear() {
      Cache<String, String> cache = YdszCache.<String, String>newBuilder().maximumSize(10).build();
      cache.put("k1", "v1");
      cache.put("k2", "v2");

      assertThat(cache.remove("k1")).isEqualTo("v1");
      assertThat(cache.containsKey("k1")).isFalse();

      cache.clear();

      assertThat(cache.isEmpty()).isTrue();
    }

    @Test
    @DisplayName("computeIfAbsent 仅在缺失时计算并缓存结果")
    void should_compute_once_on_missing_key() {
      Cache<String, Integer> cache =
          YdszCache.<String, Integer>newBuilder().maximumSize(10).build();
      AtomicInteger computeCount = new AtomicInteger();

      Integer first = cache.computeIfAbsent("k", key -> computeCount.incrementAndGet());
      Integer second = cache.computeIfAbsent("k", key -> computeCount.incrementAndGet());

      assertThat(first).isEqualTo(1);
      assertThat(second).isEqualTo(1);
      assertThat(computeCount).hasValue(1);
    }

    @Test
    @DisplayName("映射结果为 null 时不写入缓存")
    void should_not_cache_null_mapping() {
      Cache<String, String> cache = YdszCache.<String, String>newBuilder().maximumSize(10).build();

      assertThat(cache.computeIfAbsent("k", key -> null)).isNull();

      assertThat(cache.containsKey("k")).isFalse();
    }

    @Test
    @DisplayName("compute 重映射为 null 时移除条目")
    void should_remove_on_null_remapping() {
      Cache<String, String> cache = YdszCache.<String, String>newBuilder().maximumSize(10).build();
      cache.put("k", "old");

      String result = cache.compute("k", (key, oldValue) -> null);

      assertThat(result).isNull();
      assertThat(cache.containsKey("k")).isFalse();
    }

    @Test
    @DisplayName("merge 合并同键值")
    void should_merge_values() {
      Cache<String, Integer> cache =
          YdszCache.<String, Integer>newBuilder().maximumSize(10).build();
      cache.put("k", 1);

      cache.merge("k", 2, Integer::sum);

      assertThat(cache.getIfPresent("k")).isEqualTo(3);
    }

    @Test
    @DisplayName("getAll 仅返回已存在条目；批量 loader 只加载缺失键")
    void should_load_only_missing_keys_in_batch() {
      Cache<String, String> cache = YdszCache.<String, String>newBuilder().maximumSize(10).build();
      cache.put("a", "cached-a");

      Map<String, String> hitOnly = cache.getAll(List.of("a", "b"));
      assertThat(hitOnly).containsEntry("a", "cached-a").doesNotContainKey("b");

      Map<String, String> loaded =
          cache.getAll(List.of("a", "b"), missing -> Map.of("b", "loaded-b"));

      assertThat(loaded).containsEntry("a", "cached-a").containsEntry("b", "loaded-b");
      assertThat(cache.getIfPresent("b")).isEqualTo("loaded-b");
    }
  }

  @Nested
  @DisplayName("淘汰与过期")
  class EvictionAndExpiry {

    @Test
    @DisplayName("超出 maximumSize 后容量有界")
    void should_keep_size_bounded() {
      Cache<Integer, Integer> cache = YdszCache.<Integer, Integer>newBuilder().maximumSize(4).build();

      for (int i = 0; i < 50; i++) {
        cache.put(i, i);
      }
      cache.cleanUp();

      assertThat(cache.estimatedSize()).isLessThanOrEqualTo(4);
    }

    @Test
    @DisplayName("expireAfterWrite 到期后条目失效")
    void should_expire_after_write() throws InterruptedException {
      Cache<String, String> cache =
          YdszCache.<String, String>newBuilder()
              .maximumSize(10)
              .expireAfterWrite(80, TimeUnit.MILLISECONDS)
              .build();

      cache.put("k", "v");
      assertThat(cache.getIfPresent("k")).isEqualTo("v");

      Thread.sleep(200);

      assertThat(cache.getIfPresent("k")).isNull();
    }

    @Test
    @DisplayName("expireAfterAccess 在访问后续期")
    void should_renew_expiry_on_access() throws InterruptedException {
      Cache<String, String> cache =
          YdszCache.<String, String>newBuilder()
              .maximumSize(10)
              .expireAfterAccess(200, TimeUnit.MILLISECONDS)
              .build();

      cache.put("k", "v");
      Thread.sleep(120);
      assertThat(cache.getIfPresent("k")).isEqualTo("v");

      Thread.sleep(120);
      assertThat(cache.getIfPresent("k")).as("访问续期后不应过期").isEqualTo("v");
    }

    @Test
    @DisplayName("显式删除触发 RemovalListener（EXPLICIT）")
    void should_notify_listener_on_explicit_remove() throws InterruptedException {
      CountDownLatch latch = new CountDownLatch(1);
      Cache<String, String> cache =
          YdszCache.<String, String>newBuilder()
              .maximumSize(10)
              .listenerExecutor(Runnable::run)
              .removalListener(
                  (key, value, cause) -> {
                    if ("k".equals(key) && cause == RemovalCause.EXPLICIT) {
                      latch.countDown();
                    }
                  })
              .build();

      cache.put("k", "v");
      cache.remove("k");

      assertThat(latch.await(2, TimeUnit.SECONDS)).isTrue();
    }
  }

  @Nested
  @DisplayName("统计信息")
  class Statistics {

    @Test
    @DisplayName("命中/未命中计数与命中率")
    void should_record_hit_and_miss() {
      Cache<String, String> cache = YdszCache.<String, String>newBuilder().maximumSize(10).build();
      cache.put("k", "v");

      cache.getIfPresent("k");
      cache.getIfPresent("missing");

      CacheStats stats = cache.getStats();
      assertThat(stats.getHitCount()).isEqualTo(1);
      assertThat(stats.getMissCount()).isEqualTo(1);
      assertThat(stats.getHitRate()).isEqualTo(0.5);
    }

    @Test
    @DisplayName("CacheStats 的 plus / minus / equals / hashCode 契约")
    void should_combine_stats_snapshots() {
      CacheStats a = CacheStats.builder().hitCount(8).missCount(2).evictionCount(1).build();
      CacheStats b = CacheStats.builder().hitCount(2).missCount(8).evictionCount(3).build();

      CacheStats sum = a.plus(b);
      assertThat(sum.getHitCount()).isEqualTo(10);
      assertThat(sum.getMissCount()).isEqualTo(10);
      assertThat(sum.getEvictionCount()).isEqualTo(4);

      CacheStats diff = sum.minus(a);
      assertThat(diff.getHitCount()).isEqualTo(2);
      assertThat(diff).isEqualTo(b);

      CacheStats copyOfA = CacheStats.builder().hitCount(8).missCount(2).evictionCount(1).build();
      assertThat(a).isEqualTo(copyOfA).hasSameHashCodeAs(copyOfA);
    }
  }

  @Nested
  @DisplayName("LoadingCache 自动加载")
  class LoadingCacheTest {

    @Test
    @DisplayName("重复读取只触发一次 loader")
    void should_load_once_for_repeated_gets() {
      AtomicInteger loadCount = new AtomicInteger();
      LoadingCache<String, String> cache =
          YdszCache.<String, String>newBuilder().maximumSize(10)
              .loaderFrom(key -> loadCount.incrementAndGet() + "-" + key)
              .buildLoadingCache();

      assertThat(cache.get("u1")).isEqualTo("1-u1");
      assertThat(cache.get("u1")).isEqualTo("1-u1");
      assertThat(loadCount).hasValue(1);
    }

    @Test
    @DisplayName("getIfPresent 不触发加载")
    void should_not_trigger_loader_on_get_if_present() {
      AtomicInteger loadCount = new AtomicInteger();
      LoadingCache<String, String> cache =
          YdszCache.<String, String>newBuilder().maximumSize(10)
              .loaderFrom(key -> loadCount.incrementAndGet() + "")
              .buildLoadingCache();

      assertThat(cache.getIfPresent("absent")).isNull();

      assertThat(loadCount).hasValue(0);
    }
  }

  @Nested
  @DisplayName("防穿透保护")
  class Protection {

    @Test
    @DisplayName("四参 getWithProtection 未命中时加载并回写")
    void should_load_and_cache_with_protection() {
      Cache<String, String> cache = YdszCache.<String, String>newBuilder().maximumSize(10).build();

      String value = cache.getWithProtection("k", key -> "loaded", 10_000, 20_000);

      assertThat(value).isEqualTo("loaded");
      assertThat(cache.getIfPresent("k")).isEqualTo("loaded");
    }

    @Test
    @DisplayName("loader 返回 null 时注册空值占位（防穿透）")
    void should_register_null_placeholder_when_loader_returns_null() {
      Cache<String, String> cache = YdszCache.<String, String>newBuilder().maximumSize(10).build();

      assertThat(cache.getWithProtection("ghost", key -> null, 10_000, 20_000)).isNull();

      assertThat(cache.isNullPlaceholderKey("ghost")).isTrue();
      assertThat(cache.getIfPresent("ghost")).isNull();
    }

    @Test
    @DisplayName("两参 getWithProtection 使用默认空值 TTL 区间")
    void should_use_default_null_ttl_overload() {
      Cache<String, String> cache = YdszCache.<String, String>newBuilder().maximumSize(10).build();

      assertThat(cache.getWithProtection("ghost2", key -> null)).isNull();

      assertThat(cache.isNullPlaceholderKey("ghost2")).isTrue();
    }
  }

  @Test
  @DisplayName("工具类构造器私有且调用即抛 UnsupportedOperationException")
  void should_refuse_instantiation() throws Exception {
    Constructor<YdszCache> constructor = YdszCache.class.getDeclaredConstructor();
    constructor.setAccessible(true);

    assertThatThrownBy(constructor::newInstance)
        .isInstanceOf(InvocationTargetException.class)
        .hasCauseInstanceOf(UnsupportedOperationException.class);
  }

  @Test
  @DisplayName("预热 warmUp 将热点键加载进缓存")
  void should_warm_up_keys() {
    Cache<String, String> cache = YdszCache.<String, String>newBuilder().maximumSize(10).build();

    cache.warmUp(Set.of("h1", "h2"), key -> "warm-" + key);

    assertThat(cache.getIfPresent("h1")).isEqualTo("warm-h1");
    assertThat(cache.getIfPresent("h2")).isEqualTo("warm-h2");
    assertThat(cache.estimatedSize()).isEqualTo(2);
  }
}
