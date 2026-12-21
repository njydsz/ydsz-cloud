package com.njydsz.workflow.web.controller;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.njydsz.common.auth.annotation.AuthApiPermission;
import com.njydsz.common.auth.constant.PermissionCodes;
import com.njydsz.common.auth.context.AuthContextUtils;
import com.njydsz.common.base.api.ApiVersion;
import com.njydsz.common.core.constant.PageConstants;
import com.njydsz.common.core.response.PageResponse;
import com.njydsz.common.core.response.YdszResponse;
import com.njydsz.common.locales.util.I18n;
import com.njydsz.common.util.date.DateUtils;
import com.njydsz.common.web.support.ControllerFallbackSupport;
import com.njydsz.workflow.domain.vo.FlowAnomalyVO;
import com.njydsz.workflow.domain.vo.FlowInstanceVO;
import com.njydsz.workflow.server.service.FlowEfficiencyService;
import com.njydsz.workflow.server.service.FlowInstanceService;
import com.njydsz.workflow.server.service.FlowMonitorDashboardService;
import com.njydsz.workflow.server.service.FlowTaskService;

/**
 * 监控看板与效率分析统一 Controller
 *
 * <p>业务背景：工作流「运营管理」HTTP 入口，提供「监控中心」与「效率分析」能力。
 * 为运维人员提供流程实例的实时状态监控、异常流程识别、趋势分析、类型分布、超期任务排行、审批人负载分布、
 * 流程效率对比、首屏仪表盘聚合、节点瓶颈排名、健康度评分等能力。
 *
 * <p><b>权限模型：</b>所有接口通过 {@link AuthApiPermission} 校验 {@link PermissionCodes#WORKFLOW_MONITOR_VIEW}
 * 权限码；只读、不写。
 *
 * <p><b>设计原则：</b>Controller 仅做参数透传、日期范围解析、VO 转换； 监控指标计算下沉到 {@link FlowEfficiencyService} / {@link
 * FlowInstanceService} / {@link FlowTaskService}。
 *
 * @author ydsz-team
 * @since 26.10.01
 * @see FlowEfficiencyService 效率分析服务
 * @see FlowInstanceService 流程实例服务
 * @see FlowTaskService 任务服务
 */
@Slf4j
@ApiVersion("26.10.01")
@RestController
@Tag(name = "workflow-monitor", description = "工作流监控看板与效率分析统一接口")
@RequestMapping("/workflow/engine")
@RequiredArgsConstructor
@Validated
public class FlowMonitorDashboardController {
    /** 集合初始容量 */
    private static final int COLLECTION_CAPACITY = 16;


    /** 卡单检测阈值（小时） */
  private static final int STUCK_HOURS_THRESHOLD = 24;

  /** 长运行检测阈值（天） */
  private static final int LONG_RUNNING_DAYS = 7;

  /** 列表初始容量（32） */
  private static final int LIST_INIT_CAPACITY_32 = 32;

  /** 每天的小时数 */
  private static final int HOURS_PER_DAY = 24;

  /** 严重异常天数阈值（RED） */
  private static final int ANOMALY_DAYS_SEVERE = 7;

  /** 一般异常天数阈值（YELLOW） */
  private static final int ANOMALY_DAYS_NORMAL = 3;

  /** GAP-P2: 审批效率分析服务（异常检测 / 效率统计 / 健康度评分） */
  private final FlowEfficiencyService efficiencyService;

  /** 任务服务（监控概览待办/超期计数） */
  private final FlowTaskService taskService;

  /** 流程实例服务（VO 查询 / 异常实例详情查询） */
  private final FlowInstanceService instanceService;

  /** 监控仪表盘聚合服务（区块级降级，首屏一次加载） */
  private final FlowMonitorDashboardService dashboardService;

  /** Controller 降级与参数解析支持 */
  private final ControllerFallbackSupport fallbackSupport;

  // ============== P0-3 / P2-4: 监控看板聚合端点 ==============

  /**
   * P0-3 / P2-4: 监控概览 — 聚合实例/任务/效率统计。
   *
   * @return 概览统计数据：runningCount/todayNewCount/pendingTaskCount/overdueTaskCount/todayCompletedCount
   */
  @Operation(summary = "监控概览")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @GetMapping("/monitor/overview")
  @AuthApiPermission(apiCodes = PermissionCodes.WORKFLOW_MONITOR_VIEW)
  public YdszResponse<Map<String, Object>> monitorOverview() {
    String tenantId = AuthContextUtils.getTenantIdOrDefault();
    return YdszResponse.success(dashboardService.overview(tenantId));
  }

  /**
   * P0-3 / P2-4: 异常流程列表 — 超期/卡单/长期运行/高驳回率。
   *
   * @param anomalyType 异常类型过滤（TIMEOUT/STUCK/REPEATED_REJECT/CIRCULAR_APPROVAL，可空）
   * @param warnLevel 预警级别过滤（RED/YELLOW/ORANGE，可空）
   * @param pageNum 页码（从 1 开始）
   * @param pageSize 每页大小
   * @return 分页异常实例列表
   */
  @Operation(summary = "异常流程列表")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @GetMapping("/monitor/anomaly")
  @AuthApiPermission(apiCodes = PermissionCodes.WORKFLOW_MONITOR_VIEW)
  public YdszResponse<List<Map<String, Object>>> monitorAnomaly(
      @RequestParam(required = false) String anomalyType,
      @RequestParam(required = false) String warnLevel,
      @RequestParam(defaultValue = "1") @Min(1) int pageNum,
      @RequestParam(defaultValue = "10") @Min(1) @Max(100) int pageSize) {
    String tenantId = AuthContextUtils.getTenantIdOrDefault();

    List<Map<String, Object>> all =
        fallbackSupport.orDefault(
            () -> collectAnomalyItems(tenantId, anomalyType, warnLevel),
            ArrayList::new,
            I18n.message("workflow.monitor.anomaly.detection.failed"));

    int total = all.size();
    int from = (int) Math.min(PageConstants.calcOffset(pageNum, pageSize), (long) total);
    int to = Math.min(from + pageSize, total);
    List<Map<String, Object>> page = from < to ? all.subList(from, to) : new ArrayList<>(0);

    return PageResponse.success((long) total, (long) pageNum, (long) pageSize, page);
  }

  /**
   * 采集异常实例列表（含类型/等级过滤）。
   *
   * @param tenantId 租户 ID
   * @param anomalyType 异常类型过滤（可空）
   * @param warnLevel 预警等级过滤（可空）
   * @return 异常实例视图列表
   */
  private List<Map<String, Object>> collectAnomalyItems(
      String tenantId, String anomalyType, String warnLevel) {
    List<Map<String, Object>> items = new ArrayList<>(100);
    List<FlowAnomalyVO> detected =
        efficiencyService.detectAnomalies(tenantId, 100, STUCK_HOURS_THRESHOLD, LONG_RUNNING_DAYS);
    // 收集 instanceId，批量查询消除 N+1
    Map<String, FlowInstanceVO> instanceMap = batchResolveInstances(detected);
    if (detected == null) {
      return items;
    }
    for (FlowAnomalyVO a : detected) {
      Map<String, Object> item = mapAnomaly(a, instanceMap);
      if (item == null) {
        continue;
      }
      if (anomalyType != null
          && !anomalyType.isBlank()
          && !anomalyType.equals(item.get("anomalyType"))) {
        continue;
      }
      if (warnLevel != null
          && !warnLevel.isBlank()
          && !warnLevel.equals(item.get("warnLevel"))) {
        continue;
      }
      items.add(item);
    }
    return items;
  }

  /**
   * P0-3 / P2-4: 实例趋势 — 按日期统计新增/完成数。
   *
   * @param days 统计天数（默认 7，可选 30）
   * @return 趋势列表
   */
  @Operation(summary = "实例趋势")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @GetMapping("/monitor/instanceTrend")
  @AuthApiPermission(apiCodes = PermissionCodes.WORKFLOW_MONITOR_VIEW)
  public YdszResponse<List<Map<String, Object>>> monitorInstanceTrend(
      @RequestParam(defaultValue = "7") int days) {
    String tenantId = AuthContextUtils.getTenantIdOrDefault();
    return YdszResponse.success(dashboardService.instanceTrend(tenantId, days));
  }

  /**
   * P0-3 / P2-4: 审批人效率排名 — SQL GROUP BY 聚合。
   *
   * @param topN 返回条数上限（1~100）
   * @param startTime finish_at 下界（可空）
   * @param endTime finish_at 上界（可空）
   * @return 审批人排名列表
   */
  @Operation(summary = "审批人效率排名")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @GetMapping("/monitor/approverEfficiency")
  @AuthApiPermission(apiCodes = PermissionCodes.WORKFLOW_MONITOR_VIEW)
  public YdszResponse<List<Map<String, Object>>> monitorApproverEfficiency(
      @RequestParam(defaultValue = "10") @Min(1) @Max(100) int topN,
      @RequestParam(required = false) String startTime,
      @RequestParam(required = false) String endTime) {
    String tenantId = AuthContextUtils.getTenantIdOrDefault();
    LocalDateTime startDt = parseDateTime(startTime);
    LocalDateTime endDt = parseDateTime(endTime);
    List<Map<String, Object>> rows =
        efficiencyService.selectApproverEfficiency(tenantId, startDt, endDt, topN);

    List<Map<String, Object>> result = new ArrayList<>(topN);
    if (rows != null) {
      for (Map<String, Object> row : rows) {
        Map<String, Object> item = new LinkedHashMap<>(COLLECTION_CAPACITY);
        item.put("userId", fallbackSupport.parseLong(String.valueOf(row.get("assigneeId")), 0L));
        item.put("userName", row.get("assigneeName"));
        item.put("completedCount", row.get("completedCount"));
        item.put("avgDurationMs", row.get("avgDurationMs"));
        item.put("totalDurationMs", row.get("totalDurationMs"));
        result.add(item);
      }
    }
    return YdszResponse.success(result);
  }

  /**
   * P0-3 / P2-4: 流程类型分布 — SQL GROUP BY 聚合。
   *
   * @param startTime start_at 下界（可空）
   * @param endTime start_at 上界（可空）
   * @return 分布列表
   */
  @Operation(summary = "流程类型分布")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @GetMapping("/monitor/flowTypeDistribution")
  @AuthApiPermission(apiCodes = PermissionCodes.WORKFLOW_MONITOR_VIEW)
  public YdszResponse<List<Map<String, Object>>> monitorFlowTypeDistribution(
      @RequestParam(required = false) String startTime,
      @RequestParam(required = false) String endTime) {
    String tenantId = AuthContextUtils.getTenantIdOrDefault();
    LocalDateTime startDt = parseDateTime(startTime);
    LocalDateTime endDt = parseDateTime(endTime);
    List<Map<String, Object>> rows =
        instanceService.selectFlowTypeDistribution(tenantId, startDt, endDt);

    long total = 0;
    if (rows != null) {
      for (Map<String, Object> row : rows) {
        total += toLong(row.get("cnt"));
      }
    }

    List<Map<String, Object>> result = new ArrayList<>(LIST_INIT_CAPACITY_32);
    if (rows != null) {
      for (Map<String, Object> row : rows) {
        Map<String, Object> item = new LinkedHashMap<>(COLLECTION_CAPACITY);
        item.put("flowCode", row.get("flowCode"));
        item.put(
            "flowName", row.get("flowName") == null ? row.get("flowCode") : row.get("flowName"));
        long cnt = toLong(row.get("cnt"));
        item.put("count", cnt);
        item.put("percentage", total > 0 ? Math.round(cnt * 10000.0 / total) / 100.0 : 0.0);
        result.add(item);
      }
    }
    return YdszResponse.success(result);
  }

  // ============== P2-7: 监控仪表盘 UI 增强 ==============

  /**
   * P2-7: 仪表盘聚合端点 — 一次性返回概览 + 7 天趋势 + 异常 Top5 + 效率统计。
   *
   * @return 仪表盘聚合数据
   */
  @GetMapping("/monitor/dashboard")
  @AuthApiPermission(apiCodes = PermissionCodes.WORKFLOW_MONITOR_VIEW)
  @Operation(summary = "监控仪表盘聚合数据（首屏一次加载）")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public YdszResponse<Map<String, Object>> monitorDashboard() {
    String tenantId = AuthContextUtils.getTenantIdOrDefault();
    return YdszResponse.success(dashboardService.dashboard(tenantId));
  }

  /**
   * P2-7: 超期任务 Top N 排行
   *
   * @param limit 返回条数上限（默认 10，最大 100）
   * @return 超期任务列表
   */
  @GetMapping("/monitor/overdueTasks")
  @AuthApiPermission(apiCodes = PermissionCodes.WORKFLOW_MONITOR_VIEW)
  @Operation(summary = "超期任务 Top N 排行（按超期时长降序）")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public YdszResponse<List<Map<String, Object>>> monitorOverdueTasks(
      @RequestParam(defaultValue = "10") @Min(1) @Max(100) int limit) {
    String tenantId = AuthContextUtils.getTenantIdOrDefault();
    List<Map<String, Object>> rows = taskService.selectOverdueTopN(tenantId, limit);
    return YdszResponse.success(rows != null ? rows : new ArrayList<>(0));
  }

  /**
   * P2-7: 审批人负载分布
   *
   * @param limit 返回条数上限（默认 10，最大 100）
   * @return 审批人负载列表
   */
  @GetMapping("/monitor/approverWorkload")
  @AuthApiPermission(apiCodes = PermissionCodes.WORKFLOW_MONITOR_VIEW)
  @Operation(summary = "审批人负载分布（当前待办数量）")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public YdszResponse<List<Map<String, Object>>> monitorApproverWorkload(
      @RequestParam(defaultValue = "10") @Min(1) @Max(100) int limit) {
    String tenantId = AuthContextUtils.getTenantIdOrDefault();
    List<Map<String, Object>> rows = taskService.selectWorkloadByAssignee(tenantId, limit);
    return YdszResponse.success(rows != null ? rows : new ArrayList<>(0));
  }

  /**
   * P2-7: 流程效率对比
   *
   * @param startTime finish_at 下界（可空）
   * @param endTime finish_at 上界（可空）
   * @return 流程效率对比列表
   */
  @GetMapping("/monitor/flowEfficiencyComparison")
  @AuthApiPermission(apiCodes = PermissionCodes.WORKFLOW_MONITOR_VIEW)
  @Operation(summary = "流程效率对比（按流程编码分组）")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public YdszResponse<List<Map<String, Object>>> monitorFlowEfficiencyComparison(
      @RequestParam(required = false) String startTime,
      @RequestParam(required = false) String endTime) {
    String tenantId = AuthContextUtils.getTenantIdOrDefault();
    LocalDateTime startDt = parseDateTime(startTime);
    LocalDateTime endDt = parseDateTime(endTime);
    List<Map<String, Object>> rows =
        efficiencyService.selectFlowEfficiencyComparison(tenantId, startDt, endDt);
    return YdszResponse.success(rows != null ? rows : new ArrayList<>(0));
  }

  // ============== GAP-P2: 审批效率分析 ==============

  // ============== 私有辅助方法 ==============

  /**
   * 将 efficiencyService 返回的异常 Map 映射为前端 AnomalyInstanceDTO 字段。
   *
   * @param a 原始异常数据
   * @param instanceMap 预加载的流程实例 ID → VO 映射（用于消除逐条 getById N+1 查询）
   * @return 映射后的前端 DTO 结构
   */
  private Map<String, Object> mapAnomaly(FlowAnomalyVO a, Map<String, FlowInstanceVO> instanceMap) {
    String type = a.getType() != null ? a.getType() : "UNKNOWN";
    Map<String, Object> item = new LinkedHashMap<>(COLLECTION_CAPACITY);
    String anomalyType;
    switch (type) {
      case "STUCK" -> anomalyType = "STUCK";
      case "HIGH_REJECTION" -> anomalyType = "REPEATED_REJECT";
      case "LONG_RUNNING", "OVERDUE" -> anomalyType = "TIMEOUT";
      default -> anomalyType = "TIMEOUT";
    }
    item.put("anomalyType", anomalyType);

    String instanceId = a.getInstanceId();
    if (instanceId == null) {
      instanceId = a.getTaskId();
    }
    item.put("id", instanceId == null ? 0 : toLong(instanceId));

    if (instanceId != null) {
      // 从预加载 Map 中获取，避免逐条 getById N+1 查询
      FlowInstanceVO inst = instanceMap.get(instanceId);
      if (inst != null) {
        item.put("flowCode", inst.getFlowCode());
        item.put("flowName", inst.getFlowName());
        item.put("title", inst.getTitle());
        item.put("initiatorName", inst.getInitiatorName());
        item.put("status", inst.getFlowStatus());
        item.put("currentNodeName", inst.getCurrentNodeName());
        item.put("startTime", inst.getStartAt() == null ? null : inst.getStartAt().toString());
      }
    }
    item.putIfAbsent("currentNodeName", a.getNodeName());

    Long stuckHours = a.getStuckHours();
    if (stuckHours != null) {
      item.put("overdueDays", stuckHours / HOURS_PER_DAY);
    }

    long days = item.get("overdueDays") instanceof Number d ? d.longValue() : 0;
    String warnLevel;
    if (anomalyType.equals("TIMEOUT")) {
      if (days >= ANOMALY_DAYS_SEVERE) {
        warnLevel = "RED";
      } else if (days >= ANOMALY_DAYS_NORMAL) {
        warnLevel = "YELLOW";
      } else {
        warnLevel = "ORANGE";
      }
    } else {
      warnLevel = "YELLOW";
    }
    item.put("warnLevel", warnLevel);

    item.put("description", a.getDescription());
    return item;
  }

  /**
   * 批量解析异常检测到的流程实例 ID → VO 映射，消除逐条 getById 的 N+1 查询。
   *
   * @param detected 异常检测 VO 列表（可为 null）
   * @return 实例 ID → FlowInstanceVO 映射（永不返回 null）
   */
  private Map<String, FlowInstanceVO> batchResolveInstances(List<FlowAnomalyVO> detected) {
    Map<String, FlowInstanceVO> result = new HashMap<>(LIST_INIT_CAPACITY_32);
    if (detected == null || detected.isEmpty()) {
      return result;
    }
    Set<String> ids = new HashSet<>(LIST_INIT_CAPACITY_32);
    for (FlowAnomalyVO a : detected) {
      String iid = a.getInstanceId();
      if (iid == null || iid.isBlank()) {
        iid = a.getTaskId();
      }
      if (iid != null && !iid.isBlank()) {
        ids.add(iid);
      }
    }
    if (ids.isEmpty()) {
      return result;
    }
    List<FlowInstanceVO> instances =
        fallbackSupport.orDefault(
            () -> instanceService.listByIds(ids),
            ArrayList::new,
            I18n.message("workflow.monitor.batch.query.failed"));
    if (instances != null) {
      for (FlowInstanceVO vo : instances) {
        if (vo != null && vo.getId() != null) {
          result.put(vo.getId(), vo);
        }
      }
    }
    return result;
  }

  /**
   * P2-4: 解析日期时间字符串
   *
   * @param str 日期时间字符串
   * @return 解析后的 LocalDateTime，解析失败返回 null
   */
  private LocalDateTime parseDateTime(String str) {
    if (str == null || str.isBlank()) {
      return null;
    }
    String warnKey = I18n.message("workflow.monitor.datetime.parse.failed", new Object[]{str});
    LocalDateTime parsed =
        fallbackSupport.orDefault(
            () -> DateUtils.parseLocalDateTime(str, DateUtils.DEFAULT_DATE_TIME_PATTERN),
            () -> null,
            warnKey);
    if (parsed != null) {
      return parsed;
    }
    return fallbackSupport.orDefault(
        () -> DateUtils.parseDateIso(str).atStartOfDay(), () -> null, warnKey);
  }

  /**
   * 安全转换为 long，null 或非数字返回 0。
   *
   * @param val 原始值
   * @return long 值
   */
  private long toLong(Object val) {
    if (val == null) {
      return 0L;
    }
    if (val instanceof Number n) {
      return n.longValue();
    }
    return fallbackSupport.parseLong(String.valueOf(val).trim(), 0L);
  }
}
