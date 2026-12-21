package com.njydsz.workflow.server.timer;

import java.time.LocalDateTime;
import java.util.List;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.njydsz.common.locales.util.I18n;
import com.njydsz.common.lock.annotation.YdszDistributedLock;
import com.njydsz.workflow.domain.enums.FlowTimeoutStrategy;
import com.njydsz.workflow.domain.repository.FlowRunTaskRepository;
import com.njydsz.workflow.domain.repository.FlowTimerRepository;
import com.njydsz.workflow.domain.vo.FlowRunTaskVO;
import com.njydsz.workflow.domain.vo.FlowTimerVO;

/**
 * 超时自动转办定时任务（P1-6）
 *
 * <p>每 60 秒扫描 ydzsz_flow_timer 表中超时的任务，根据配置的 {@code timeoutStrategy} 执行不同策略：
 *
 * <ul>
 *   <li>AUTO_PASS — 自动通过（标记超时自动审批）
 *   <li>TRANSFER_ADMIN — 转交管理员
 *   <li>TRANSFER_SUPERIOR — 转交上级
 *   <li>REMIND — 仅催办（发送提醒通知）
 * </ul>
 *
 * <p>使用 {@link YdszDistributedLock} 防止多节点并发重复处理。
 *
 * @author ydsz-team
 * @since 26.10.01
 */
@Slf4j
@Component
public class FlowTimeoutJob {

  /** 单次扫描最大处理数量，防止单次处理过多任务 */
  private static final int MAX_BATCH_SIZE = 100;

  /**
   * 超时定时器最大重试窗口（小时）。
   *
   * <p>26.11.06 新增：失败后保持 PENDING 等下轮重试，但超过该窗口仍失败则放弃并标记 FIRED，
   * 避免坏定时器（如任务已被删除、节点配置损坏）无限重试阻塞扫描。
   */
  private static final long MAX_RETRY_WINDOW_HOURS = 24L;

  @Autowired
  private FlowTimerRepository timerRepository;

  @Autowired
  private FlowRunTaskRepository runTaskRepository;

  @Autowired
  @Lazy
  private FlowTimeoutHandler timeoutHandler;

  /**
   * 处理超时任务：扫描到期定时器、触发超时动作（自动通过 / 转办 / 催办）。
   *
   * <p>每 60 秒执行一次（可通过 {@code ydsz.flow.timeout.scan-interval-ms} 配置）。
   *
   * <p><b>YDIZ-CONC-006 豁免说明</b>：集群单点执行由 {@link YdszDistributedLock} 保证（{@code waitTime=0}
   * 获取不到锁直接跳过），未使用 {@code @DistributedScheduled} 注解形式。
   */
  @Scheduled(fixedDelayString = "${ydsz.flow.timeout.scan-interval-ms:60000}")
  @YdszDistributedLock(
      key = "'flow:timeout:job:scan'",
      waitTime = 0,
      leaseTime = 120,
      message = "超时处理任务正在其他节点执行")
  public void processTimeouts() {
    try {
      doProcessTimeouts();
    } catch (Exception e) {
      log.error(I18n.message("workflow.timeout.job.process.error", new Object[]{e.getMessage()}), e);
    }
  }

  /**
   * 执行超时处理逻辑
   *
   * <ol>
   *   <li>查询 fireAt &lt;= now 且 status='PENDING' 的定时器
   *   <li>逐个查询关联的运行时任务
   *   <li>解析超时策略（从任务节点配置或定时器表字段）
   *   <li>委托 {@link FlowTimeoutHandler} 执行策略
   *   <li>标记定时器为 FIRED
   * </ol>
   */
  private void doProcessTimeouts() {
    LocalDateTime now = LocalDateTime.now();
    List<FlowTimerVO> dueTimers = timerRepository.findDueTimers(now, MAX_BATCH_SIZE);

    if (dueTimers == null || dueTimers.isEmpty()) {
      return;
    }

    log.info(I18n.message("workflow.timeout.job.scan.result", new Object[]{dueTimers.size()}));

    int successCount = 0;
    int failCount = 0;

    for (FlowTimerVO timer : dueTimers) {
      try {
        processSingleTimer(timer);
        successCount++;
        // 26.11.06：仅在成功后标记已触发（历史实现在 finally 中无条件标记，
        // 导致失败的超时动作被永久消费、流程卡死）。
        safeMarkFired(timer.getId());
      } catch (Exception e) {
        failCount++;
        log.error(
            "[Flow-TimeoutJob] 处理定时器异常: timerId={} taskId={} err={}",
            timer.getId(),
            timer.getTaskId(),
            e.getMessage(),
            e);
        // 失败保持 PENDING，下一轮扫描会重新拾起重试；但超过最大重试窗口仍失败则
        // 标记 FIRED 并告警，避免无限重试。
        if (isRetryWindowExceeded(timer)) {
          log.error(
              "[Flow-TimeoutJob] 定时器已超过最大重试窗口 {}h，放弃重试并标记已触发: timerId={}",
              MAX_RETRY_WINDOW_HOURS,
              timer.getId());
          safeMarkFired(timer.getId());
        }
      }
    }

    log.info(I18n.message("workflow.timeout.job.process.complete", new Object[]{successCount, failCount}));
  }

  /**
   * 安全标记定时器为已触发（吞掉持久化异常，避免影响其他定时器处理）。
   *
   * @param timerId 定时器 ID
   */
  private void safeMarkFired(String timerId) {
    try {
      timerRepository.markFired(timerId);
    } catch (Exception e) {
      log.warn(I18n.message("workflow.timeout.job.mark.failed", new Object[]{timerId}));
    }
  }

  /**
   * 判断定时器是否已超过最大重试窗口。
   *
   * <p>以 {@code fireAt} 与当前时间之差为准；{@code fireAt} 为空时视为未超时（保守重试）。
   *
   * @param timer 定时器
   * @return true 表示已超过窗口，应放弃重试
   */
  private boolean isRetryWindowExceeded(FlowTimerVO timer) {
    LocalDateTime fireAt = timer.getFireAt();
    if (fireAt == null) {
      return false;
    }
    return fireAt.plusHours(MAX_RETRY_WINDOW_HOURS).isBefore(LocalDateTime.now());
  }

  private void processSingleTimer(FlowTimerVO timer) {
    String taskId = timer.getTaskId();
    if (taskId == null || taskId.isBlank()) {
      log.warn(I18n.message("workflow.timeout.job.no.task", new Object[]{timer.getId()}));
      return;
    }

    FlowRunTaskVO task = runTaskRepository.findById(taskId).orElse(null);
    if (task == null) {
      log.warn(I18n.message("workflow.timeout.job.task.not.found", new Object[]{timer.getId(), taskId}));
      return;
    }

    // 从定时器表的节点配置中解析超时策略
    FlowTimeoutStrategy strategy = resolveStrategy(timer);
    log.info(
        "[Flow-TimeoutJob] 处理超时: timerId={} taskId={} nodeCode={} strategy={}",
        timer.getId(),
        taskId,
        timer.getNodeCode(),
        strategy.getCode());

    // 委托处理器执行超时策略
    String result = timeoutHandler.handleTimeout(task, strategy);
    log.info(I18n.message("workflow.timeout.job.process.result", new Object[]{timer.getId(), result}));
  }

  /**
   * 解析超时策略
   *
   * <p>从定时器 timerType 中解析：timerType 格式为 "TIMEOUT_{STRATEGY}"，
   * 如 "TIMEOUT_AUTO_PASS"、"TIMEOUT_TRANSFER_ADMIN"。
   * 未配置时默认 REMIND。
   *
   * @param timer 定时器 VO
   * @return 超时策略枚举
   */
  private FlowTimeoutStrategy resolveStrategy(FlowTimerVO timer) {
    String timerType = timer.getTimerType();
    if (timerType != null && timerType.startsWith("TIMEOUT_")) {
      String strategyCode = timerType.substring("TIMEOUT_".length());
      return FlowTimeoutStrategy.of(strategyCode);
    }
    // 默认策略：仅提醒
    return FlowTimeoutStrategy.REMIND;
  }
}
