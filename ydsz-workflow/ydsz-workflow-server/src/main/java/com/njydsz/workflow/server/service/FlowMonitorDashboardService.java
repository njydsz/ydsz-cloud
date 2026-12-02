package com.njydsz.workflow.server.service;

import java.util.List;
import java.util.Map;

/**
 * 监控仪表盘聚合服务。
 *
 * <p>负责首屏仪表盘各区块的聚合与单点降级（任一区块失败不影响其他区块返回）。 由 server 层统一承载容错逻辑，
 * web 层 Controller 仅做租户上下文透传与响应包装。
 *
 * @author ydsz-team
 * @since 26.10.01
 */
public interface FlowMonitorDashboardService {

  /**
   * 聚合监控仪表盘数据。
   *
   * @param tenantId 租户 ID
   * @return 仪表盘聚合结果，包含 overview / instanceTrend / overdueTop5 / anomalyTop5 / efficiency /
   *     healthScore 等键
   */
  Map<String, Object> dashboard(String tenantId);

  /**
   * 构建监控概览数据。
   *
   * @param tenantId 租户 ID
   * @return 概览统计数据（runningCount / todayNewCount / todayCompletedCount / pendingTaskCount /
   *     overdueTaskCount）
   */
  Map<String, Object> overview(String tenantId);

  /**
   * 构建实例趋势数据（按日期统计新增/完成数）。
   *
   * @param tenantId 租户 ID
   * @param days 统计天数（默认 7，可选 30）
   * @return 趋势列表
   */
  List<Map<String, Object>> instanceTrend(String tenantId, int days);
}
