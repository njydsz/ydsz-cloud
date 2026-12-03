package com.njydsz.system.web.controller;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.extern.slf4j.Slf4j;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.njydsz.common.auth.annotation.AuthApiPermission;
import com.njydsz.common.auth.constant.PermissionCodes;
import com.njydsz.common.base.api.ApiVersion;
import com.njydsz.common.core.response.PageResponse;
import com.njydsz.common.core.response.YdszResponse;
import com.njydsz.common.locales.util.I18n;
import com.njydsz.common.lock.admin.DistributedLockAdmin;
import com.njydsz.common.lock.metrics.LockMetrics;
import com.njydsz.common.lock.strategy.LockStrategy;
import com.njydsz.system.domain.query.LockPageQuery;
import com.njydsz.system.domain.vo.LockStatsVO;
import com.njydsz.system.domain.vo.LockVO;

/**
 * 分布式锁管理 REST 控制器（ydsz-system-web）。
 *
 * <p>为前端 ydsz-micro 的 system-web 子应用提供标准 REST API，复用运维端口已有的 Actuator 端点能力
 * （基于 Redis SCAN + WatchDog 状态），提供锁分页列表、统计快照、强制释放等能力。
 *
 * <p>与 {@link LockAdminController}（Actuator 端点）的关系：功能对齐，但暴露为 {@code @RestController}，
 * 走网关统一鉴权（非 management port 隔离），前端可直接调用。
 *
 * <h3>端点 URL</h3>
 * <ul>
 *   <li>{@code GET    /system/lock/page}      — 活跃锁分页列表（支持 lockKey/owner 筛选）
 *   <li>{@code GET    /system/lock/stats}     — 锁统计快照（活跃数/超时数/持有者分布）
 *   <li>{@code DELETE /system/lock/{lockKey}}  — 强制释放指定锁（死锁恢复）
 * </ul>
 *
 * @author ydsz-team
 * @since 26.10.09
 * @see LockAdminController
 */
@Slf4j
@ApiVersion("26.10.09")
@RestController
@RequestMapping("/system/lock")
@Tag(name = "lock-admin", description = "分布式锁管理 API（分页列表/统计/强制释放）")
@Validated
public class LockAdminRestController {

  /** 默认分页大小 */
  private static final int DEFAULT_PAGE_SIZE = 20;

  /** 最大分页大小（防止单次查询数据量过大） */
  private static final int MAX_PAGE_SIZE = 100;

  /** 单次 SCAN 批次大小 */
  private static final int SCAN_BATCH_SIZE = 50;

  /** 锁 key 前缀 */
  private static final String LOCK_KEY_PREFIX = "lock:";

  /** 单次批量释放上限 */
  private static final int BATCH_FORCE_UNLOCK_LIMIT = 50;

  private final DistributedLockAdmin lockAdmin;
  private final LockMetrics lockMetrics;

  public LockAdminRestController(LockStrategy lockStrategy, LockMetrics lockMetrics) {
    this.lockAdmin = lockStrategy.getLockAdmin();
    this.lockMetrics = lockMetrics;
  }

  /**
   * 获取活跃锁分页列表。
   *
   * <p>基于 Redis SCAN 渐进式遍历，支持 lockKey 模糊匹配和 owner 筛选。
   *
   * @param query 分页 + 筛选参数
   * @return 分页锁列表
   */
    @AuthApiPermission(apiCodes = PermissionCodes.SYSTEM_LOCK_VIEW)
  @GetMapping("/page")
  @Operation(summary = "获取活跃锁分页列表", description = "基于 Redis SCAN 渐进式遍历，支持 lockKey 模糊匹配和 owner 筛选")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public YdszResponse<LockVO[]> page(@Valid LockPageQuery query) {
    int pageNum = resolvePageNum(query);
    int pageSize = resolvePageSize(query);
    int skip = (Math.max(pageNum, 1) - 1) * pageSize;
    List<LockVO> lockList = scanLocks(resolvePattern(query), skip, pageSize);

    log.info(I18n.message("system.web.lock.page",
        new Object[]{pageNum, pageSize, lockList.size()}));
    return PageResponse.success(
        (long) lockMetrics.getActiveLocks(),
        (long) pageNum,
        (long) pageSize,
        lockList.toArray(new LockVO[0]));
  }

  /**
   * 解析页码，缺省为 1。
   *
   * @param query 分页查询参数
   * @return 页码
   */
  private int resolvePageNum(LockPageQuery query) {
    return query.getPageNum() != null ? query.getPageNum() : 1;
  }

  /**
   * 解析每页条数，并收敛到 [1, MAX_PAGE_SIZE] 区间。
   *
   * @param query 分页查询参数
   * @return 每页条数
   */
  private int resolvePageSize(LockPageQuery query) {
    int pageSize = query.getPageSize() != null ? query.getPageSize() : DEFAULT_PAGE_SIZE;
    return Math.min(Math.max(pageSize, 1), MAX_PAGE_SIZE);
  }

  /**
   * 解析 lockKey 模糊匹配模式。
   *
   * @param query 分页查询参数
   * @return Redis SCAN 匹配模式
   */
  private String resolvePattern(LockPageQuery query) {
    return (query.getLockKey() != null && !query.getLockKey().isEmpty())
        ? "lock:*" + query.getLockKey() + "*"
        : "lock:*";
  }

  /**
   * 按模式扫描 Redis key 并构建当前页的锁视图列表。
   *
   * @param pattern Redis SCAN 匹配模式
   * @param skip 需要跳过的记录数（由页码换算）
   * @param pageSize 每页条数
   * @return 当前页锁视图列表
   */
  private List<LockVO> scanLocks(String pattern, int skip, int pageSize) {
    List<LockVO> lockList = new ArrayList<>();
    for (int batch = 0;
        batch < MAX_PAGE_SIZE * 2 && lockList.size() < pageSize;
        batch++) {
      List<String> batchKeys = lockAdmin.scanKeys(pattern, SCAN_BATCH_SIZE);
      if (batchKeys.isEmpty()) {
        break;
      }
      for (String redisKey : batchKeys) {
        if (skip > 0) {
          skip--;
          continue;
        }
        if (lockList.size() >= pageSize) {
          break;
        }
        lockList.add(buildLockVO(redisKey));
      }
    }
    return lockList;
  }

  /**
   * 获取锁统计快照（活跃数/超时数/持有者分布）。
   *
   * @return 锁统计信息
   */
    @AuthApiPermission(apiCodes = PermissionCodes.SYSTEM_LOCK_VIEW)
  @GetMapping("/stats")
  @Operation(summary = "锁统计快照", description = "活跃数/超时数/持有者分布")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public YdszResponse<LockStatsVO> stats() {
    LockStatsVO vo = new LockStatsVO();
    vo.setActiveLockCount(lockMetrics.getActiveLocks());
    vo.setExpiredCount((int) lockMetrics.getLockTimeoutCount());
    // 基于持有者前缀做简单统计（按冒号前第一段分类）
    Map<String, Integer> ownerDist = new HashMap<>();
    List<String> keys = lockAdmin.scanKeys("lock:*", SCAN_BATCH_SIZE * 2);
    for (String key : keys) {
      String category = extractCategory(key);
      ownerDist.merge(category, 1, Integer::sum);
      if (ownerDist.size() >= 10) {
        break;
      }
    }
    vo.setOwnerDistribution(ownerDist);
    log.info(I18n.message("system.web.lock.stat", new Object[]{vo.getActiveLockCount()}));
    return YdszResponse.success(vo);
  }

  /**
   * 强制释放指定锁（死锁恢复）。
   *
   * @param lockKey 锁 key（不含 "lock:" 前缀）
   * @return 是否释放成功
   */
    @AuthApiPermission(apiCodes = PermissionCodes.SYSTEM_LOCK_RELEASE)
  @DeleteMapping("/{lockKey}")
  @Operation(summary = "强制释放指定锁", description = "死锁恢复运维操作")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public YdszResponse<Boolean> release(@PathVariable String lockKey) {
    String fullKey = LOCK_KEY_PREFIX + lockKey;
    boolean released = lockAdmin.forceUnlock(fullKey);
    log.warn(I18n.message("system.web.lock.force.release", new Object[]{fullKey, released}));
    return YdszResponse.success(released);
  }

  // ---------------------------------------------------------------------------
  // 私有方法
  // ---------------------------------------------------------------------------

  /**
   * 从 Redis key 构建前端 VO
   */
  private LockVO buildLockVO(String redisKey) {
    LockVO vo = new LockVO();
    vo.setLockKey(redisKey.replace(LOCK_KEY_PREFIX, ""));
    vo.setRemainingTtlMs(lockAdmin.getTtl(redisKey));
    vo.setOwner(extractCategory(redisKey));
    return vo;
  }

  /**
   * 提取锁键的类别前缀（冒号前的第一段）
   */
  private String extractCategory(String redisKey) {
    int colonIndex = redisKey.indexOf(':');
    return colonIndex > 0 ? redisKey.substring(0, colonIndex) : redisKey;
  }
}
