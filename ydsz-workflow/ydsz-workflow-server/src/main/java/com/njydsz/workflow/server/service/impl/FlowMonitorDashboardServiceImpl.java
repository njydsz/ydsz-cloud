package com.njydsz.workflow.server.service.impl;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import com.njydsz.common.locales.util.I18n;
import com.njydsz.workflow.domain.vo.FlowAnomalyVO;
import com.njydsz.workflow.server.service.FlowEfficiencyService;
import com.njydsz.workflow.server.service.FlowInstanceService;
import com.njydsz.workflow.server.service.FlowMonitorDashboardService;
import com.njydsz.workflow.server.service.FlowTaskService;

/**
 * 监控仪表盘聚合服务实现。
 *
 * <p>采用「区块级降级」策略：每个区块独立容错，失败时回填空结构并记录 i18n 告警日志， 保证首屏其余区块可用。
 *
 * @author ydsz-team
 * @since 26.10.01
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class FlowMonitorDashboardServiceImpl implements FlowMonitorDashboardService {

  /** 集合初始容量 */
  private static final int COLLECTION_CAPACITY = 16;

  /** 卡单检测阈值（小时） */
  private static final int STUCK_HOURS_THRESHOLD = 24;

  /** 长运行检测阈值（天） */
  private static final int LONG_RUNNING_DAYS = 7;

  /** 趋势统计默认天数 */
  private static final int TREND_DAYS = 7;

  /** 超期任务 TOP N */
  private static final int OVERDUE_TOP_N = 5;

  /** 异常检测样本 TOP N */
  private static final int ANOMALY_TOP_N = 5;

  /** 月度统计天数 */
  private static final int MONTH_STAT_DAYS = 30;

  /** 默认统计天数（近 7 天） */
  private static final int DEFAULT_STAT_DAYS = 7;

  /** 当日结束时间：时（23） */
  private static final int END_OF_DAY_HOUR = 23;

  /** 当日结束时间：分/秒（59） */
  private static final int END_OF_DAY_MIN_SEC = 59;

  /** 审批效率分析服务（异常检测 / 效率统计 / 健康度评分） */
  private final FlowEfficiencyService efficiencyService;

  /** 任务服务（监控概览待办/超期计数） */
  private final FlowTaskService taskService;

  /** 流程实例服务（VO 查询 / 异常实例详情查询） */
  private final FlowInstanceService instanceService;

  @Override
  public Map<String, Object> dashboard(String tenantId) {
    Map<String, Object> dashboard = new LinkedHashMap<>(COLLECTION_CAPACITY);

    try {
      dashboard.put("overview", buildOverview(tenantId));
    } catch (Exception e) {
      log.warn(I18n.message("workflow.dashboard.overview.agg.failed", new Object[]{e.getMessage()}));
      dashboard.put("overview", new LinkedHashMap<>(COLLECTION_CAPACITY));
    }

    try {
      dashboard.put("instanceTrend", buildInstanceTrend(tenantId, TREND_DAYS));
    } catch (Exception e) {
      log.warn(
          I18n.message("workflow.dashboard.instanceTrend.agg.failed", new Object[]{e.getMessage()}));
      dashboard.put("instanceTrend", new ArrayList<>(0));
    }

    try {
      List<Map<String, Object>> overdueTop = taskService.selectOverdueTopN(tenantId, OVERDUE_TOP_N);
      dashboard.put("overdueTop5", overdueTop != null ? overdueTop : new ArrayList<>(0));
    } catch (Exception e) {
      log.warn(I18n.message("workflow.dashboard.overdueTop5.query.failed", new Object[]{e.getMessage()}));
      dashboard.put("overdueTop5", new ArrayList<>(0));
    }

    try {
      List<FlowAnomalyVO> anomalies =
          efficiencyService.detectAnomalies(
              tenantId, ANOMALY_TOP_N, STUCK_HOURS_THRESHOLD, LONG_RUNNING_DAYS);
      dashboard.put("anomalyTop5", anomalies != null ? anomalies : new ArrayList<>(0));
    } catch (Exception e) {
      log.warn(I18n.message("workflow.dashboard.anomalyTop5.query.failed", new Object[]{e.getMessage()}));
      dashboard.put("anomalyTop5", new ArrayList<>(0));
    }

    try {
      dashboard.put("efficiency", efficiencyService.efficiencyStats(tenantId, null, null));
    } catch (Exception e) {
      log.warn(I18n.message("workflow.dashboard.efficiency.query.failed", new Object[]{e.getMessage()}));
      dashboard.put("efficiency", new LinkedHashMap<>(COLLECTION_CAPACITY));
    }

    try {
      dashboard.put("healthScore", efficiencyService.healthScore(tenantId, null, null));
    } catch (Exception e) {
      log.warn(I18n.message("workflow.dashboard.healthScore.query.failed", new Object[]{e.getMessage()}));
      dashboard.put("healthScore", new LinkedHashMap<>(COLLECTION_CAPACITY));
    }

    return dashboard;
  }

  @Override
  public Map<String, Object> overview(String tenantId) {
    return buildOverview(tenantId);
  }

  @Override
  public List<Map<String, Object>> instanceTrend(String tenantId, int days) {
    return buildInstanceTrend(tenantId, days);
  }

  /**
   * 构建监控概览数据。
   *
   * @param tenantId 租户 ID
   * @return 概览统计数据 Map
   */
  private Map<String, Object> buildOverview(String tenantId) {
    Map<String, Object> overview = new LinkedHashMap<>(COLLECTION_CAPACITY);
    long running = 0;
    try {
      List<Map<String, Object>> statusCounts = instanceService.selectCountGroupByStatus(tenantId);
      if (statusCounts != null) {
        for (Map<String, Object> row : statusCounts) {
          String status = String.valueOf(row.get("flowStatus"));
          long cnt = toLong(row.get("cnt"));
          if ("RUNNING".equals(status)) {
            running = cnt;
          }
        }
      }
    } catch (Exception e) {
      log.warn(I18n.message("workflow.dashboard.statusGroup.query.failed", new Object[]{e.getMessage()}));
    }
    overview.put("runningCount", running);

    try {
      Map<String, Object> today = instanceService.selectTodayCount(tenantId);
      if (today != null) {
        overview.put("todayNewCount", toLong(today.get("todayNewCount")));
        overview.put("todayCompletedCount", toLong(today.get("todayCompletedCount")));
      } else {
        overview.put("todayNewCount", 0L);
        overview.put("todayCompletedCount", 0L);
      }
    } catch (Exception e) {
      log.warn(I18n.message("workflow.dashboard.todayCount.query.failed", new Object[]{e.getMessage()}));
      overview.put("todayNewCount", 0L);
      overview.put("todayCompletedCount", 0L);
    }

    try {
      overview.put("pendingTaskCount", taskService.countPending(tenantId));
    } catch (Exception e) {
      log.warn(I18n.message("workflow.dashboard.pendingCount.query.failed", new Object[]{e.getMessage()}));
      overview.put("pendingTaskCount", 0L);
    }

    try {
      overview.put("overdueTaskCount", taskService.countOverdue(null, tenantId));
    } catch (Exception e) {
      log.warn(I18n.message("workflow.dashboard.overdueCount.query.failed", new Object[]{e.getMessage()}));
      overview.put("overdueTaskCount", 0L);
    }
    return overview;
  }

  /**
   * 构建实例趋势数据。
   *
   * @param tenantId 租户 ID
   * @param days 统计天数
   * @return 趋势列表
   */
  private List<Map<String, Object>> buildInstanceTrend(String tenantId, int days) {
    int effectiveDays = (days == MONTH_STAT_DAYS) ? MONTH_STAT_DAYS : DEFAULT_STAT_DAYS;
    LocalDate today = LocalDate.now();
    LocalDate start = today.minusDays(effectiveDays - 1L);
    LocalDateTime startDt = start.atStartOfDay();
    LocalDateTime endDt = today.atTime(END_OF_DAY_HOUR, END_OF_DAY_MIN_SEC, END_OF_DAY_MIN_SEC);

    List<Map<String, Object>> newCounts =
        instanceService.selectDailyNewCount(tenantId, startDt, endDt);
    List<Map<String, Object>> completedCounts =
        instanceService.selectDailyCompletedCount(tenantId, startDt, endDt);

    Map<String, long[]> byDate = new LinkedHashMap<>(COLLECTION_CAPACITY);
    for (int i = 0; i < effectiveDays; i++) {
      byDate.put(start.plusDays(i).toString(), new long[] {0, 0});
    }
    if (newCounts != null) {
      for (Map<String, Object> row : newCounts) {
        String dateStr = String.valueOf(row.get("date"));
        if (byDate.containsKey(dateStr)) {
          byDate.get(dateStr)[0] = toLong(row.get("newCount"));
        }
      }
    }
    if (completedCounts != null) {
      for (Map<String, Object> row : completedCounts) {
        String dateStr = String.valueOf(row.get("date"));
        if (byDate.containsKey(dateStr)) {
          byDate.get(dateStr)[1] = toLong(row.get("completedCount"));
        }
      }
    }

    List<Map<String, Object>> result = new ArrayList<>(effectiveDays);
    for (Map.Entry<String, long[]> entry : byDate.entrySet()) {
      Map<String, Object> row = new LinkedHashMap<>(COLLECTION_CAPACITY);
      row.put("date", entry.getKey());
      row.put("newCount", entry.getValue()[0]);
      row.put("completedCount", entry.getValue()[1]);
      result.add(row);
    }
    return result;
  }

  /**
   * 将数据库聚合列值安全转换为 long。
   *
   * @param val 原始值
   * @return 转换后的 long，null 或非数值返回 0
   */
  private long toLong(Object val) {
    if (val instanceof Number num) {
      return num.longValue();
    }
    if (val == null) {
      return 0L;
    }
    try {
      return Long.parseLong(String.valueOf(val));
    } catch (NumberFormatException e) {
      return 0L;
    }
  }
}
