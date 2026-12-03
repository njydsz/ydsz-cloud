package com.njydsz.agent.web.controller;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.njydsz.agent.server.analytics.CostAnalysisService.BotMetricsDTO;
import com.njydsz.agent.server.observability.ObservabilityDashboardService;
import com.njydsz.agent.server.observability.ObservabilityDashboardService.DashboardOverviewDTO;
import com.njydsz.agent.server.observability.ObservabilityDashboardService.ModelUsageDTO;
import com.njydsz.common.auth.annotation.AuthApiPermission;
import com.njydsz.common.base.api.ApiVersion;
import com.njydsz.common.core.context.RequestContext;
import com.njydsz.common.core.response.YdszResponse;

/**
 * Agent 可观测性面板 REST API Controller
 *
 * <p>提供面板数据的查询接口，供前端 Dashboard 渲染：
 *
 * <ul>
 *   <li>{@code GET /agent/observability/overview} - 面板概览（今日成本、活跃会话等）
 *   <li>{@code GET /agent/observability/model-usage} - 模型使用分布
 *   <li>{@code POST /agent/observability/trace-context} - 查询当前链路上下文（调试用）
 *   <li>{@code GET /agent/observability/metrics/bot/{botId}} - 按 botId 聚合指标
 * </ul>
 *
 * @author ydsz-team
 * @since 26.09.17
 */
@Slf4j
@ApiVersion("26.09.17")
@RestController
@RequestMapping("/agent/observability")
@AuthApiPermission(apiCodes = "agt:observability:list")
public class ObservabilityController {

  /** 统计天数上限 */
  private static final int MAX_QUERY_DAYS = 30;

  /** 按 botId 查询时默认统计天数 */
  private static final int DEFAULT_BOT_METRICS_DAYS = 7;

  /** trace-context 返回 Map 初始容量（botId / turnId / conversationId / accountId 四个键） */
  private static final int TRACE_CONTEXT_MAP_CAPACITY = 4;

  /** botId 指标结果 Map 初始容量（botId / days / metrics 三个键） */
  private static final int BOT_METRICS_MAP_CAPACITY = 3;

  private final ObservabilityDashboardService dashboardService;

  public ObservabilityController(ObservabilityDashboardService dashboardService) {
    this.dashboardService = dashboardService;
  }

  /**
   * 获取面板概览数据。
   *
   * <p>返回租户级聚合统计数据，用于面板顶部 KPI 卡片和概览图表。数据来源：
   * 本地持久化审计日志表（MySQL / ClickHouse），由 Agent 执行流程异步写入。
   *
   * <p>统计维度包含：
   * <ul>
   *   <li>今日 Token 消耗量（区分 prompt/completion）</li>
   *   <li>今日预估成本（按各 LLM Provider 计费单价加权计算）</li>
   *   <li>活跃会话数（当日存在对话请求的去重 conversationId 数量）</li>
   *   <li>总调用次数和平均响应耗时</li>
   * </ul>
   *
   * <p>Cost 计算方式：{@code Σ (model_prompt_tokens * prompt_price + model_completion_tokens * completion_price)}，
   * 单价来自系统配置表中各模型的每 Token 价格。
   *
   * @return 统一响应结果，data 为 {@link DashboardOverviewDTO}（含 costToday / tokenUsageToday / activeSessionCount / avgResponseTimeMs 等字段）
   */
  @Operation(summary = "获取面板概览数据")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @GetMapping("/overview")
  public YdszResponse<DashboardOverviewDTO> getOverview() {
    log.info("[Observability-API] 查询面板概览");
    return YdszResponse.success(dashboardService.getOverview());
  }

  /**
   * 获取模型使用分布。
   *
   * <p>返回最近 N 天内各 LLM 模型的 Token 用量与成本分布，用于面板的模型占比饼图。
   * 数据来源：本地持久化审计日志表，按模型维度聚合。
   *
   * <p>单条 {@link ModelUsageDTO} 包含：模型名称 / 总 Token 消耗 / 调用次数 / 平均响应耗时 / 预估成本。
   * 成本计算采用各模型配置的计费单价（ Prompt 单价和 Completion 单价可能不同）。
   *
   * @param days 统计天数（默认 7，有效范围 1-30），超出范围自动截断到边界值
   * @return 统一响应结果，data 为 {@link ModelUsageDTO} 列表，按总 Token 消耗降序排列；无数据时返回空列表
   */
  @Operation(summary = "获取模型使用分布")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @GetMapping("/model-usage")
  public YdszResponse<List<ModelUsageDTO>> getModelUsage(
      @RequestParam(defaultValue = "7") int days) {
    int safeDays = Math.min(Math.max(days, 1), MAX_QUERY_DAYS);
    log.info("[Observability-API] 查询模型分布: days={}", safeDays);
    return YdszResponse.success(dashboardService.getModelUsageDistribution(safeDays));
  }

  /**
   * 查询当前线程的链路上下文（调试用）。
   *
   * <p>返回当前请求线程通过 {@link RequestContext} 设置的业务关联维度信息，
   * 用于排查链路追踪中业务属性未生效的问题。
   *
   * @return 统一响应结果，data 为链路上下文字典（含 botId、turnId、conversationId、accountId）
   */
  @Operation(summary = "查询当前链路上下文")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @PostMapping("/trace-context")
  @AuthApiPermission(apiCodes = "agt:observability:add")
  public YdszResponse<Map<String, String>> getTraceContext() {
    log.info("[Observability-API] 查询当前链路上下文");
    Map<String, String> context = new HashMap<>(TRACE_CONTEXT_MAP_CAPACITY);
    context.put("botId", RequestContext.getBotId() != null ? RequestContext.getBotId() : "");
    context.put("turnId", RequestContext.getTurnId() != null ? RequestContext.getTurnId() : "");
    context.put("conversationId",
        RequestContext.getConversationId() != null ? RequestContext.getConversationId() : "");
    context.put("accountId", RequestContext.getAccountId() != null ? RequestContext.getAccountId() : "");
    return YdszResponse.success(context);
  }

  /**
   * 按 botId 聚合查询指标数据。
   *
   * <p>返回指定 Agent 定义在最近 N 天内的 LLM 调用次数、Token 消耗、成本等聚合指标，
   * 用于在面板中按 Agent 维度展示用量分析。数据来源：本地持久化审计日志表
   * （{@code ydsz_agt_token_usage}），按 botId 过滤后逐行累加。
   *
   * <p>返回结构包含：
   * <ul>
   *   <li>botId - 请求的 Agent 定义 ID</li>
   *   <li>days - 实际统计天数</li>
   *   <li>metrics - {@link BotMetricsDTO}（totalPromptTokens / totalCompletionTokens /
   *       totalTokens / totalCostUsd / totalCalls / avgTokensPerCall）</li>
   * </ul>
   *
   * @param botId Agent 定义 ID
   * @param days 统计天数（默认 7，最大 30）
   * @return 统一响应结果，data 为指标数据 Map（含 botId / days / metrics 三个键）
   */
  @Operation(summary = "按botId聚合查询指标")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @GetMapping("/metrics/bot/{botId}")
  public YdszResponse<Map<String, Object>> getMetricsByBotId(
      @PathVariable String botId,
      @RequestParam(defaultValue = "7") int days) {
    int safeDays = Math.min(Math.max(days, 1), MAX_QUERY_DAYS);
    log.info("[Observability-API] 按 botId 查询指标: botId={}, days={}", botId, safeDays);
    BotMetricsDTO metrics = dashboardService.getBotMetrics(botId, safeDays);
    Map<String, Object> result = new HashMap<>(BOT_METRICS_MAP_CAPACITY);
    result.put("botId", botId);
    result.put("days", safeDays);
    result.put("metrics", metrics);
    return YdszResponse.success(result);
  }
}
