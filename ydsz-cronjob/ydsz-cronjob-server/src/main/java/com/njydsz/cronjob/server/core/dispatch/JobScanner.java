package com.njydsz.cronjob.server.core.dispatch;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import com.njydsz.common.locales.util.I18nContextPropagator;
import com.njydsz.common.locales.util.Locales;
import com.njydsz.common.thread.util.ExecutorUtils;
import com.njydsz.common.util.id.TracerUtils;
import com.njydsz.cronjob.domain.vo.JobVO;
import com.njydsz.cronjob.server.config.CronjobProperties;
import com.njydsz.cronjob.server.config.ScannerConfig;
import com.njydsz.cronjob.server.core.leader.LeaderElector;
import com.njydsz.cronjob.server.core.leader.PartitionLeaderManager;
import com.njydsz.cronjob.server.core.scheduler.CalendarScheduleFilter;
import com.njydsz.cronjob.server.core.scheduler.NextFireTimeCalculator;
import com.njydsz.cronjob.server.metrics.CronjobMetrics;

/**
 * 任务扫描器（P1-7 Leader 模式专用）。
 *
 * <p>仅当 {@code ydsz.cronjob.leader.enabled=true} 且当前节点是 Leader 时启用。 定时（默认 5s）扫描 {@code ydsz_job} 表中
 * {@code next_fire_time <= NOW()} 的任务， 通过 {@code SELECT ... FOR UPDATE SKIP LOCKED} 抢占式行锁获取待派发任务，
 * 然后调用 {@link TaskDispatcher#dispatch(Job, String, String)} 派发到执行节点。
 *
 * <h3>执行流程</h3>
 *
 * <ol>
 *   <li>检查 Leader 身份（非 Leader 节点直接返回，避免重复扫描）
 *   <li>开启事务，调用 {@link JobMapper#selectDueJobs(LocalDateTime, int)} 抢占式扫描
 *   <li>对每个任务 CAS 推进 {@code next_fire_time}（防止 Leader 切换时重复派发）
 *   <li>提交事务后调用 {@link TaskDispatcher} 派发（避免长事务阻塞）
 *   <li>派发结果（成功/失败/跳过）记录到日志
 * </ol>
 *
 * <p><b>避免重复派发的设计</b>：
 *
 * <ul>
 *   <li>DB 行锁：{@code FOR UPDATE SKIP LOCKED} 保证多个 Leader 候选节点互不冲突
 *   <li>CAS 推进：{@code WHERE next_fire_time = #{oldNextFireTime}} 保证 Leader 切换时不重复
 *   <li>Redis 任务锁：{@link TaskDispatcher} 内部的 {@code ydsz:job:lock:*} 锁兜底
 * </ul>
 *
 * <p><b>故障转移</b>：Leader 节点宕机后，lease 到期自动释放，其他节点竞选为新 Leader， 新 Leader 扫描时会重新发现 {@code next_fire_time
 * <= NOW()} 的任务并派发。
 *
 * @author ydsz-team
 * @since 26.10.01
 */
@Slf4j
@Configuration
@RequiredArgsConstructor
@ConditionalOnBean(LeaderElector.class)
public class JobScanner {
  /** 派发队列容量 */
  private static final int DISPATCH_QUEUE_CAPACITY = 1024;


  private final JobTransactionService jobTransactionService;
  private final LeaderElector leaderElector;
  private final TaskDispatcher taskDispatcher;
  private final CronjobProperties cronjobProperties;

  /** P6-2: Prometheus 指标收集器（可选注入，未配置时不记录指标） */
  private final ObjectProvider<CronjobMetrics> cronjobMetricsProvider;

  /** P2-9: 分区 Leader 管理器（可选注入，仅分区调度启用时存在） */
  private final ObjectProvider<PartitionLeaderManager> partitionLeaderManagerProvider;

  /** P0-7b: 日历调度过滤器（可选注入，启用时按工作日/节假日过滤派发） */
  private final ObjectProvider<CalendarScheduleFilter> calendarScheduleFilterProvider;

  /** P1-3: 下次触发时间计算器（统一 cron 解析与时区处理） */
  private final NextFireTimeCalculator nextFireTimeCalculator;

  private final ApplicationContext applicationContext;

  /** 扫描执行中标志（避免上次扫描未完成时重叠触发） */
  private final AtomicBoolean scanning = new AtomicBoolean(false);

  /**
   * P1-4: 自适应扫描调度器（单线程 daemon）。
   *
   * <p>替代 Spring {@code @Scheduled}，支持运行时动态调整下次扫描间隔。
   */
  private ScheduledExecutorService scanScheduler;

  /** P1-4: 当前扫描任务句柄（用于 shutdown 时取消） */
  private ScheduledFuture<?> currentScanFuture;

  /** Leader 角色（从配置读取，便于多套调度集群隔离） */
  private String leaderRole;

  /** P0-2: 并行派发线程池 */
  private ExecutorService dispatchPool;

  /** P1-8: 是否使用外部线程池（true=common-thread 管理，不负责关闭） */
  private boolean isUseExternalDispatchPool = false;

  /**
   * 初始化扫描器：解析 Leader 角色，并决策并行派发线程池来源。
   *
   * <p>仅在 {@code ydsz.cronjob.leader.enabled=true} 时进入派发相关初始化； 否则仅记录 Leaderless 模式日志、不创建任何线程池。
   * 当开启并行派发（{@code parallelDispatchEnabled=true}）时：
   *
   * <ul>
   *   <li>优先复用 common-thread 统一托管的 {@code cronjobDispatchExecutor} 线程池， 此时 {@code
   *       useExternalDispatchPool=true}，生命周期由 common-thread 负责，本类不关闭；
   *   <li>若从 Spring 容器获取失败（该 Bean 未注册），则回退自建守护线程池， 此时 {@code useExternalDispatchPool=false}，由
   *       {@link #shutdown()} 负责关闭。
   * </ul>
   *
   * 非并行派发模式下不创建线程池，走串行派发路径。
   */
  @PostConstruct
  public void init() {
    this.leaderRole = cronjobProperties.getLeader().getRole();
    // P1-4: 初始化自适应扫描调度器（daemon 线程；核心线程数 1，允许空闲回收）
    this.scanScheduler =
        ExecutorUtils.newScheduledThreadPool(1, "job-scanner-adaptive-");
    if (cronjobProperties.getLeader().isEnabled()) {
      // P1-8: 优先使用 common-thread 统一管理的 cronjobDispatchExecutor 线程池
      if (cronjobProperties.getScanner().isParallelDispatchEnabled()) {
        try {
          ThreadPoolTaskExecutor threadPool =
              applicationContext.getBean("cronjobDispatchExecutor", ThreadPoolTaskExecutor.class);
          this.dispatchPool = threadPool.getThreadPoolExecutor();
          this.isUseExternalDispatchPool = true;
          log.info(
              "[JobScanner] 初始化完成, role={} scanInterval={}ms batchSize={} parallelDispatch=true pool=common-thread(cronjobDispatchExecutor)",
              leaderRole,
              cronjobProperties.getScanner().getIntervalMs(),
              cronjobProperties.getScanner().getBatchSize());
        } catch (Exception e) {
          int poolSize = cronjobProperties.getScanner().getParallelDispatchPoolSize();
          // 使用 common-thread ExecutorUtils 创建降级线程池（符合云顶规范 15.4）
          this.dispatchPool =
              ExecutorUtils.builder()
                  .corePoolSize(poolSize)
                  .maxPoolSize(poolSize)
                  .queueCapacity(DISPATCH_QUEUE_CAPACITY)
                  .threadNamePrefix("job-scanner-dispatch-")
                  .daemon(true)
                  .build();
          this.isUseExternalDispatchPool = false;
          log.info(
              "[JobScanner] 初始化完成, role={} scanInterval={}ms batchSize={} parallelDispatch=true poolSize={} (manual fallback)",
              leaderRole,
              cronjobProperties.getScanner().getIntervalMs(),
              cronjobProperties.getScanner().getBatchSize(),
              poolSize);
        }
      } else {
        log.info(
            "[JobScanner] 初始化完成, role={} scanInterval={}ms batchSize={} parallelDispatch=false",
            leaderRole,
            cronjobProperties.getScanner().getIntervalMs(),
            cronjobProperties.getScanner().getBatchSize());
      }
      // P1-4: 注册首次自适应扫描（使用配置的基础间隔）
      scheduleNextScan(cronjobProperties.getScanner().getIntervalMs(), false);
    } else {
      log.info("[JobScanner] leader.enabled=false, 扫描器不启用（Leaderless 模式）");
    }
  }

  /**
   * P1-4: 调度下次扫描（自适应间隔）。
   *
   * <p>当 {@code adaptiveEnabled=true} 且上次扫描 batch 满载（暗示仍有大量到期任务等待处理）时，
   * 下次间隔缩短为 {@code minIntervalMs}（默认 500ms，高频处理积压）；
   * 空闲时（上次扫描无到期任务）间隔渐变回 {@code intervalMs}。
   * 关闭自适应时始终使用 {@code intervalMs}。
   *
   * @param delayMs 本次指定的扫描间隔；首次启动使用配置的 intervalMs
   * @param batchFull 上次扫描的 batch 是否满载
   */
  private void scheduleNextScan(long delayMs, boolean batchFull) {
    if (scanScheduler == null || scanScheduler.isShutdown()) {
      return;
    }
    ScannerConfig cfg = cronjobProperties.getScanner();
    long nextDelay = delayMs;
    if (cfg.isAdaptiveEnabled() && batchFull) {
      nextDelay = Math.max(cfg.getMinIntervalMs(), delayMs / 2);
      nextDelay = Math.max(nextDelay, cfg.getMinIntervalMs());
      if (nextDelay < delayMs) {
        log.debug(
            "[JobScanner] 自适应加速: 上次 batch 满载, 间隔 {}ms → {}ms", delayMs, nextDelay);
      }
    }
    // 保证不低于 minIntervalMs
    nextDelay = Math.max(nextDelay, cfg.getMinIntervalMs());
    // 不超过 intervalMs（避免空闲时比固定模式还慢）
    nextDelay = Math.min(nextDelay, cfg.getIntervalMs());
    if (currentScanFuture != null) {
      currentScanFuture.cancel(false);
    }
    currentScanFuture = scanScheduler.schedule(this::scan, nextDelay, TimeUnit.MILLISECONDS);
  }

  /**
   * 容器销毁钩子（预留）。
   *
   * <p>本方法保持空实现：当并行派发复用 common-thread 托管的 {@code cronjobDispatchExecutor} 时（{@code
   * useExternalDispatchPool=true}）， 线程池生命周期由 common-thread 统一回收，本类不应手动关闭以免误伤共享池。
   * 仅在回退自建线程池的场景下，实际的线程池关闭逻辑统一收敛在 {@link #shutdown()} 中， 避免两处销毁逻辑重复执行。
   */
  @PreDestroy
  public void destroy() {
    // P0-3: dispatchPool 由 common-thread 管理生命周期，无需手动关闭
  }

  /**
   * 扫描待触发任务（P1-4: 由自适应调度器调用，替代原 {@code @Scheduled} 固定间隔）。
   *
   * <p>扫描结束后根据 batch 满载情况动态调整下次间隔：满载时加速到 {@code minIntervalMs}，
   * 空闲时回到 {@code intervalMs}。
   */
  public void scan() {
    if (!cronjobProperties.getLeader().isEnabled()) {
      // P1-4: 非启用状态下仍使用基础间隔轮询（Leaderless 模式下等待 Leader 切换回来）
      scheduleNextScan(cronjobProperties.getScanner().getIntervalMs(), false);
      return;
    }
    if (!leaderElector.isLeader(leaderRole)) {
      scheduleNextScan(cronjobProperties.getScanner().getIntervalMs(), false);
      return;
    }
    if (!scanning.compareAndSet(false, true)) {
      log.debug("[JobScanner] 上次扫描尚未完成, 跳过本次执行");
      scheduleNextScan(cronjobProperties.getScanner().getIntervalMs(), false);
      return;
    }
    // P6-2: 更新扫描中状态指标
    CronjobMetrics metrics = cronjobMetricsProvider.getIfAvailable();
    if (metrics != null) {
      metrics.setScanning(true);
    }
    boolean batchFull = false;
    try {
      // P1-F4: 捕获 Leader 任期号（epoch/fencing token），doScan 派发前逐任务比对
      long scanEpoch = leaderElector.getEpoch(leaderRole);
      batchFull = doScan(scanEpoch);
    } catch (Exception e) {
      log.error("[JobScanner] 扫描异常: role={} reason={}", leaderRole, e.getMessage(), e);
    } finally {
      scanning.set(false);
      // P6-2: 更新扫描中状态指标
      if (metrics != null) {
        metrics.setScanning(false);
      }
      // P1-4: 调度下次执行（自适应间隔）
      scheduleNextScan(cronjobProperties.getScanner().getIntervalMs(), batchFull);
    }
  }

  /**
   * 执行一次扫描（事务内抢占 + CAS 推进 + 事务外派发）。
   *
   * <p>P2-2: 在派发前先判定 Misfire：
   *
   * <ul>
   *   <li>{@link MisfirePolicy#SKIP} 跳过本次错过的触发，仅推进 next_fire_time
   *   <li>{@link MisfirePolicy#FIRE_NOW} 立即执行一次（默认）
   *   <li>{@link MisfirePolicy#COALESCE} 执行一次，日志 triggerType 标记 MISFIRED
   * </ul>
   *
   * <p>P6-1: 在派发前通过 {@link TracerUtils#getOrCreate()} 初始化 traceId 到 MDC， 使 DefaultTaskDispatcher 写入
   * job_log.trace_id 时能取到非空值， 实现"扫描 → 派发 → 执行 → 日志"全链路 traceId 串联。 单个任务派发完成后立即清理 MDC，避免 traceId
   * 串任务。
   *
   * @return true 表示 batch 满载（暗示仍有大量到期任务等待处理，下次应加速扫描）
   */
  private boolean doScan(long scanEpoch) {
    LocalDateTime now = LocalDateTime.now();
    int batchSize = cronjobProperties.getScanner().getBatchSize();
    List<JobVO> dueJobs = jobTransactionService.acquireDueJobs(now, batchSize);
    // P6-2: 更新上次扫描到的待触发任务数指标
    CronjobMetrics metrics = cronjobMetricsProvider.getIfAvailable();
    if (metrics != null) {
      metrics.setLastScanDueJobs(dueJobs.size());
    }
    if (dueJobs.isEmpty()) {
      return false;
    }
    log.info("[JobScanner] 扫描到 {} 个待触发任务: role={}", dueJobs.size(), leaderRole);

    // P0-2: 并行派发模式
    if (cronjobProperties.getScanner().isParallelDispatchEnabled() && dispatchPool != null) {
      doParallelDispatch(dueJobs, now, metrics, scanEpoch);
    } else {
      doSequentialDispatch(dueJobs, now, metrics, scanEpoch);
    }
    // P1-4: batch 满载表示有积压，应加速下次扫描
    return dueJobs.size() >= batchSize;
  }

  /**
   * P0-2: 并行派发待触发任务。
   *
   * <p>每个任务的 Misfire 判定 + CAS 推进 + dispatch 在独立线程中执行， CAS 操作（WHERE next_fire_time =
   * old）保证幂等，并行不会导致重复派发。 使用 CountDownLatch 等待全部完成后返回，确保单次扫描内不遗漏。
   *
   * @param dueJobs 待触发任务列表
   * @param now 扫描时间
   * @param metrics 指标收集器（可空）
   */
  private void doParallelDispatch(
      List<JobVO> dueJobs, LocalDateTime now, CronjobMetrics metrics, long scanEpoch) {
    AtomicInteger successCount = new AtomicInteger(0);
    AtomicInteger skipCount = new AtomicInteger(0);
    AtomicInteger failCount = new AtomicInteger(0);
    List<CompletableFuture<Void>> futures = new ArrayList<>(dueJobs.size());
    final Locale currentLocale = Locales.current();

    for (JobVO job : dueJobs) {
      CompletableFuture<Void> f =
          CompletableFuture.runAsync(
              I18nContextPropagator.wrap(
                  () -> dispatchSingleJob(
                      job, now, metrics, successCount, skipCount, failCount, scanEpoch),
                  currentLocale),
              dispatchPool);
      futures.add(f);
    }
    // 等待全部完成，任一异常不影响其他任务
    CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).join();
    log.info(
        "[JobScanner] 并行派发完成: total={} success={} skip={} fail={}",
        dueJobs.size(),
        successCount.get(),
        skipCount.get(),
        failCount.get());
  }

  /** P0-2: 串行派发（兼容模式，parallelDispatchEnabled=false 时使用）。 */
  private void doSequentialDispatch(
      List<JobVO> dueJobs, LocalDateTime now, CronjobMetrics metrics, long scanEpoch) {
    for (JobVO job : dueJobs) {
      dispatchSingleJob(job, now, metrics, null, null, null, scanEpoch);
    }
  }

  /**
   * P0-2: 派发单个任务（Misfire 判定 + CAS 推进 + dispatch）。
   *
   * <p>提取公共逻辑，串行/并行模式共用。每个任务独立生成 traceId， 异常不传播到外层，仅记录日志并递增计数器。
   */
  private void dispatchSingleJob(
      JobVO job,
      LocalDateTime now,
      CronjobMetrics metrics,
      AtomicInteger successCount,
      AtomicInteger skipCount,
      AtomicInteger failCount,
      long scanEpoch) {
    // P1-F4: Leader 任期号 fencing —— 若 Leader 已被其他节点接管（epoch 变化），
    // 中止本次派发，防止 Redis 主从切换窗口内双主双写（getEpoch=-1 表示选举器不支持 fencing，跳过）
    if (scanEpoch >= 0 && leaderElector.getEpoch(leaderRole) != scanEpoch) {
      log.warn(
          "[JobScanner] Leader 任期号已变更, 中止派发(fencing): key={} scanEpoch={} currentEpoch={}",
          job.getJobKey(),
          scanEpoch,
          leaderElector.getEpoch(leaderRole));
      if (skipCount != null) {
        skipCount.incrementAndGet();
      }
      return;
    }
    // P2-9: 分区调度过滤 — 非本节点分区的任务跳过
    PartitionLeaderManager partitionManager = partitionLeaderManagerProvider.getIfAvailable();
    if (partitionManager != null && !partitionManager.isMyPartition(job)) {
      log.debug(
          "[JobScanner] 任务不属于本节点分区, 跳过: key={} partition={}",
          job.getJobKey(),
          partitionManager.computePartition(job));
      if (skipCount != null) {
    skipCount.incrementAndGet();
  }
      return;
    }
    // P6-1: 为每个任务派发生成独立 traceId，保证任务间链路隔离
    TracerUtils.getOrCreateTraceId();
    try {
      // P0-7b: 日历调度过滤 — 按工作日/节假日过滤派发
      CalendarScheduleFilter calendarFilter = calendarScheduleFilterProvider.getIfAvailable();
      if (calendarFilter != null) {
        String calendarType = calendarFilter.parseCalendarType(job.getParamsJson());
        Set<LocalDate> holidays = calendarFilter.parseHolidays(job.getParamsJson());
        if (!calendarFilter.shouldExecute(calendarType, holidays, LocalDate.now())) {
          // 日历过滤跳过：仅推进 next_fire_time，不派发
          LocalDateTime newNext = nextFireTime(job);
          boolean advanced =
              jobTransactionService.advanceNextFireTime(job, job.getNextFireTime(), newNext, now);
          if (metrics != null) {
            metrics.incMisfire("CALENDAR_SKIP");
          }
          log.info(
              "[JobScanner] 日历过滤跳过派发: key={} calendarType={} advanced={}",
              job.getJobKey(),
              calendarType,
              advanced);
          if (skipCount != null) {
    skipCount.incrementAndGet();
  }
          return;
        }
      }
      // P2-2: Misfire 判定
      MisfirePolicy policy = MisfirePolicy.parse(job.getMisfirePolicy());
      boolean misfired = isMisfired(job, now);
      if (misfired && policy == MisfirePolicy.SKIP) {
        // 仅推进 next_fire_time，不派发
        LocalDateTime newNext = nextFireTime(job);
        boolean advanced =
            jobTransactionService.advanceNextFireTime(job, job.getNextFireTime(), newNext, now);
        if (metrics != null) {
          metrics.incMisfire("SKIP");
        }
        log.info("[JobScanner] Misfire SKIP 跳过派发: key={} advanced={}", job.getJobKey(), advanced);
        if (skipCount != null) {
    skipCount.incrementAndGet();
  }
        return;
      }
      // 计算新的 next_fire_time 并 CAS 推进
      LocalDateTime oldNext = job.getNextFireTime();
      LocalDateTime newNext = nextFireTime(job);
      boolean advanced = jobTransactionService.advanceNextFireTime(job, oldNext, newNext, now);
      if (!advanced) {
        log.debug("[JobScanner] 任务 next_fire_time 已被其他节点推进, 跳过: key={}", job.getJobKey());
        if (skipCount != null) {
    skipCount.incrementAndGet();
  }
        return;
      }
      // P2-2: 选择 triggerType
      String triggerType = DefaultTaskDispatcher.TRIGGER_CRON;
      if (misfired && policy == MisfirePolicy.COALESCE) {
        triggerType = DefaultTaskDispatcher.TRIGGER_MISFIRED;
        if (metrics != null) {
          metrics.incMisfire("COALESCE");
        }
        log.info("[JobScanner] Misfire COALESCE 派发（日志标记 MISFIRED）: key={}", job.getJobKey());
      } else if (misfired) {
        if (metrics != null) {
          metrics.incMisfire("FIRE_NOW");
        }
        log.info("[JobScanner] Misfire FIRE_NOW 立即派发: key={}", job.getJobKey());
      }
      String logId = taskDispatcher.dispatch(job, null, triggerType);
      if (logId == null) {
        log.debug("[JobScanner] 任务异步派发或被跳过: key={} triggerType={}", job.getJobKey(), triggerType);
      } else {
        log.info(
            "[JobScanner] 任务派发成功: key={} logId={} triggerType={} traceId={}",
            job.getJobKey(),
            logId,
            triggerType,
            TracerUtils.getTraceId());
      }
      if (successCount != null) {
    successCount.incrementAndGet();
  }
    } catch (Exception e) {
      log.error("[JobScanner] 任务派发失败: key={} reason={}", job.getJobKey(), e.getMessage(), e);
      if (failCount != null) {
    failCount.incrementAndGet();
  }
    } finally {
      // P6-1: 清理 MDC，避免 traceId 串到下一个任务
      TracerUtils.clear();
    }
  }

  /**
   * 判定任务是否 Misfire。
   *
   * <p>当 {@code next_fire_time} 早于 {@code NOW() - misfireGraceMinutes} 时视为 Misfire。
   *
   * @param job 任务定义
   * @param now 当前时间
   * @return true 视为 Misfire
   */
  private boolean isMisfired(JobVO job, LocalDateTime now) {
    if (job.getNextFireTime() == null) {
      return false;
    }
    Duration grace = Duration.ofMinutes(cronjobProperties.getScanner().getMisfireGraceMinutes());
    LocalDateTime threshold = now.minus(grace);
    return job.getNextFireTime().isBefore(threshold);
  }

  /**
   * 计算下次触发时间（统一委托 {@link NextFireTimeCalculator}，支持任务级时区）。
   *
   * @param job 任务定义（含 cron 表达式与时区）
   * @return 下次触发时间；解析失败时返回 null
   */
  private LocalDateTime nextFireTime(JobVO job) {
    return nextFireTimeCalculator.calculate(job);
  }

  /**
   * 定时清理过期的 cron 缓存条目（每 5 分钟执行一次）。
   *
   * <p>防止长期运行后缓存堆积不再使用的 cron 表达式。
   * <p><b>YDIZ-CONC-006 豁免说明</b>：节点本地缓存：仅清理本节点 cron 表达式缓存
   */
  @Scheduled(fixedDelay = 300_000L)
  public void cleanupCronCache() {
    nextFireTimeCalculator.cleanup();
  }

  /** 优雅下线：关闭并行派发池与自适应扫描调度器。 */
  @PreDestroy
  public void shutdown() {
    log.info("[JobScanner] 关闭: role={}", leaderRole);
    // P1-4: 关闭自适应扫描调度器
    if (currentScanFuture != null) {
      currentScanFuture.cancel(false);
    }
    if (scanScheduler != null && !scanScheduler.isShutdown()) {
      scanScheduler.shutdownNow();
      log.info("[JobScanner] 自适应扫描调度器已关闭");
    }
    // P0-2: 关闭并行派发线程池
    if (dispatchPool != null && !dispatchPool.isShutdown()) {
      dispatchPool.shutdown();
      log.info("[JobScanner] 并行派发线程池已关闭");
    }
  }

  /** 暴露扫描中状态（仅供测试断言使用）。 */
  boolean isScanning() {
    return scanning.get();
  }

  /** 暴露 Leader 角色（仅供测试断言使用）。 */
  String getLeaderRole() {
    return leaderRole;
  }

  /** 计算任务 Misfire 宽容窗口（仅供测试断言使用）。 */
  Duration getMisfireGrace() {
    return Duration.ofMinutes(cronjobProperties.getScanner().getMisfireGraceMinutes());
  }
}
