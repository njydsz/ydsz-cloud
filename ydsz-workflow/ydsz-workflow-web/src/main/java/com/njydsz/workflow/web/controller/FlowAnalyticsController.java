package com.njydsz.workflow.web.controller.analytics;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpHeaders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.njydsz.common.audit.annotation.Audit;
import com.njydsz.common.audit.enums.AuditAction;
import com.njydsz.common.audit.enums.AuditType;
import com.njydsz.common.audit.event.DataExportAuditEvent;
import com.njydsz.common.auth.context.AuthContextUtils;
import com.njydsz.common.base.api.ApiVersion;
import com.njydsz.common.core.context.RequestContext;
import com.njydsz.common.core.context.TenantContextHolder;
import com.njydsz.common.core.response.YdszResponse;
import com.njydsz.common.excel.core.ExcelFacade;
import com.njydsz.common.excel.core.ExcelWriter;
import com.njydsz.common.locales.util.I18n;
import com.njydsz.common.safe.idempotent.annotation.Idempotent;
import com.njydsz.common.util.date.DateUtils;
import com.njydsz.common.util.id.TracerUtils;
import com.njydsz.common.web.support.ControllerFallbackSupport;
import com.njydsz.workflow.domain.vo.FlowAnomalyVO;
import com.njydsz.workflow.domain.vo.FlowBottleneckVO;
import com.njydsz.workflow.domain.vo.FlowMigrationImpactVO;
import com.njydsz.workflow.server.excel.vo.FlowApproverEfficiencyExportVO;
import com.njydsz.workflow.server.excel.vo.FlowEfficiencyExportVO;
import com.njydsz.workflow.server.service.FlowAnalyticsService;
import com.njydsz.workflow.server.service.FlowHistoryArchiveService;
import com.njydsz.workflow.server.service.FlowI18nService;

/**
 * 审批数据分析 Controller（P2-2）
 *
 * <p>提供工作流「审批分析仪表盘」HTTP API，覆盖总览、效率排行、节点耗时、趋势等 多维度数据分析能力。
 *
 * <p><b>接口路径：</b>{@code /api/workflow/analytics/**}
 *
 * <p><b>核心能力：</b>
 *
 * <ul>
 *   <li>{@code GET /overview} — 审批总览仪表盘（核心 KPI）
 *   <li>{@code GET /approverEfficiency} — 办理人效率排行
 *   <li>{@code GET /flowEfficiency} — 流程效率对比
 *   <li>{@code GET /nodeDuration} — 节点耗时分析
 *   <li>{@code GET /approvalTrend} — 审批趋势分析（时间序列）
 * </ul>
 *
 * <p><b>多租户隔离：</b>所有查询按 {@link TenantContextHolder#getTenantId} 隔离。
 *
 * <p><b>性能优化：</b>
 *
 * <ul>
 *   <li>OLAP 聚合走 {@code ydsz_flow_his_task} / {@code ydsz_flow_instance} 复合索引
 *   <li>趋势 / 排行类查询通过 GROUP BY 单次聚合，O(1) 返回
 *   <li>聚合结果走 Redis 缓存（{@code ydsz:workflow:analytics:*}），TTL 5min
 * </ul>
 *
 * <p><b>设计原则：</b>Controller 仅做参数透传与时间范围解析； 指标计算、聚合 SQL 编排、缓存管理下沉到 {@link FlowAnalyticsService}。
 *
 * @author ydsz-team
 * @since 26.10.01
 * @see FlowAnalyticsService 审批数据分析服务
 */
@Slf4j
@ApiVersion("26.10.01")
@RestController
@RequestMapping("/workflow/analytics")
@RequiredArgsConstructor
@Tag(name = "审批数据分析", description = "审批效率/驳回率/办理人排行等分析仪表盘与历史归档")
public class FlowAnalyticsController {

  /** 审批数据分析服务，提供效率排行、趋势分析等统计能力 */
  private final FlowAnalyticsService analyticsService;

  /** 事件发布器 */
  private final ApplicationEventPublisher eventPublisher;

  /** 流程历史归档服务，负责数据归档、冷数据清理与配置查询 */
  private final FlowHistoryArchiveService archiveService;

  /** 国际化服务，负责多语言枚举描述的查询、缓存与 fallback */
  private final FlowI18nService i18nService;

  /** Controller 降级与参数解析支持 */
  private final ControllerFallbackSupport fallbackSupport;

  /**
   * 审批总览仪表盘
   *
   * <p>聚合当前租户下核心 KPI：发起数 / 完成数 / 通过率 / 平均耗时 / 超期率 / 在途实例数。
   *
   * <p>供管理端"工作流首页"或"分析仪表盘"卡片展示。
   *
   * <p>时间范围参数均可选，未传则默认全量。
   *
   * @param startTime 查询起始时间（ISO 8601 格式，可选）
   * @param endTime 查询截止时间（ISO 8601 格式，可选）
   * @return 总览统计数据（含 KPI 字段）
   */
  @GetMapping("/overview")
  @Operation(summary = "审批总览仪表盘")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public YdszResponse<Object> overview(
      @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME)
          LocalDateTime startTime,
      @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME)
          LocalDateTime endTime) {
    return YdszResponse.success(
        analyticsService.overview(startTime, endTime, TenantContextHolder.getTenantId()));
  }

  /**
   * 办理人效率排行
   *
   * <p>按"人均完成数 / 平均处理耗时"双维度排序，输出 Top N 审批人。
   *
   * <p>供审批人效率看板使用，可识别高效 / 低效审批人。
   *
   * @param startTime 查询起始时间（可选）
   * @param endTime 查询截止时间（可选）
   * @param limit 返回条数上限，默认 20
   * @return 办理人效率排行列表（含 userId / userName / completedCount / avgDurationMs 等字段）
   */
  @GetMapping("/approverEfficiency")
  @Operation(summary = "办理人效率排行")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public YdszResponse<Object> approverEfficiency(
      @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME)
          LocalDateTime startTime,
      @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME)
          LocalDateTime endTime,
      @RequestParam(defaultValue = "20") int limit) {
    return YdszResponse.success(
        analyticsService.approverEfficiency(
            startTime, endTime, TenantContextHolder.getTenantId(), limit));
  }

  /**
   * 流程效率对比
   *
   * <p>横向对比不同流程类型的效率指标（按流程编码聚合），用于识别哪些流程效率高、哪些是瓶颈流程。
   *
   * @param startTime 查询起始时间（可选）
   * @param endTime 查询截止时间（可选）
   * @return 各流程效率对比数据
   */
  @GetMapping("/flowEfficiency")
  @Operation(summary = "流程效率对比")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public YdszResponse<Object> flowEfficiency(
      @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME)
          LocalDateTime startTime,
      @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME)
          LocalDateTime endTime) {
    return YdszResponse.success(
        analyticsService.flowEfficiencyComparison(
            startTime, endTime, TenantContextHolder.getTenantId()));
  }

  /**
   * 节点耗时分析
   *
   * <p>按节点维度分析平均 / 最大 / P50 / P90 耗时，用于识别流程瓶颈节点。
   *
   * <p>典型用途：流程优化前评估，找最耗时的审批环节。
   *
   * @param flowCode 流程编码
   * @return 各节点耗时统计数据
   */
  @GetMapping("/nodeDuration")
  @Operation(summary = "节点耗时分析")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public YdszResponse<Object> nodeDuration(@RequestParam String flowCode) {
    return YdszResponse.success(
        analyticsService.nodeDurationStats(flowCode, TenantContextHolder.getTenantId()));
  }

  /**
   * 审批趋势分析
   *
   * <p>按时间序列（天 / 周 / 月）统计审批发起数 / 完成数 / 通过数 / 驳回数，绘制趋势图。
   *
   * @param startTime 查询起始时间（可选）
   * @param endTime 查询截止时间（可选）
   * @param granularity 统计粒度，默认 DAY（可选 HOUR / DAY / WEEK / MONTH）
   * @return 审批趋势时间序列数据
   */
  @GetMapping("/approvalTrend")
  @Operation(summary = "审批趋势分析")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public YdszResponse<Object> approvalTrend(
      @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME)
          LocalDateTime startTime,
      @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME)
          LocalDateTime endTime,
      @RequestParam(defaultValue = "DAY") String granularity) {
    return YdszResponse.success(
        analyticsService.approvalTrend(
            startTime, endTime, TenantContextHolder.getTenantId(), granularity));
  }

  // ==================== 流程历史数据归档管理 ====================

  /**
   * 查询当前归档配置
   *
   * @return 配置项 Map
   */
  @Operation(summary = "查询归档配置")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @GetMapping("/history/config")
  public YdszResponse<Map<String, Object>> getArchiveConfig() {
    return YdszResponse.success(archiveService.getArchiveConfig());
  }

  /**
   * 手动触发归档
   *
   * <p>参数可选，未传则使用 {@code application.yml} 配置的默认值。 适用于临时归档更早的数据（如手动归档 90 天前的数据）。
   *
   * @param retentionDays 归档阈值天数（可选）
   * @param batchSize 单次批量大小（可选）
   * @param maxProcessMs 单次最大耗时毫秒（可选）
   * @return 执行结果摘要
   */
  @Audit(
      module = "历史归档",
      type = AuditType.OPERATION,
      action = AuditAction.BACKUP,
      content = "'archive'")
  @Operation(summary = "手动触发归档")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @Idempotent(key = "ydsz:workflow:analytics:archive", ttlSeconds = 5)
  @PostMapping("/history/archive")
  public YdszResponse<Map<String, Object>> archive(
      @RequestParam(required = false) @Min(1) Integer retentionDays,
      @RequestParam(required = false) @Min(1) @Max(1000) Integer batchSize,
      @RequestParam(required = false) Long maxProcessMs) {
    log.info(
        "[FlowAnalyticsController] 手动触发归档 retentionDays={} batchSize={} maxProcessMs={}",
        retentionDays,
        batchSize,
        maxProcessMs);
    return YdszResponse.success(archiveService.archive(retentionDays, batchSize, maxProcessMs));
  }

  /**
   * 手动触发清理（purge）
   *
   * <p>清理归档表中超过阈值的冷数据，回收存储空间。 即使配置 {@code purge-enabled=false}，本接口仍可强制执行（参数优先于配置）。
   *
   * @param purgeDays 清理阈值天数（可选，默认使用配置值）
   * @return 执行结果摘要
   */
  @Audit(
      module = "历史归档",
      type = AuditType.OPERATION,
      action = AuditAction.CLEAN,
      content = "'purge'")
  @Operation(summary = "手动触发清理（purge）")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @Idempotent(key = "ydsz:workflow:analytics:purge", ttlSeconds = 5)
  @PostMapping("/history/purge")
  public YdszResponse<Map<String, Object>> purge(
      @RequestParam(required = false) Integer purgeDays) {
    log.info(I18n.message("workflow.analytics.purge.triggered", new Object[]{purgeDays}));
    return YdszResponse.success(archiveService.purge(purgeDays));
  }

  // ==================== F-05 瓶颈热力图 ====================

  /**
   * 瓶颈热力图分析
   *
   * <p>按节点维度统计平均耗时与处理数量，用于识别流程瓶颈节点和超时重灾区。
   *
   * @param startTime 查询起始时间（ISO 8601，可选，默认近 30 天）
   * @param endTime 查询截止时间（ISO 8601，可选）
   * @return 瓶颈节点列表（按平均耗时降序）
   */
  @GetMapping("/bottleneckHeatmap")
  @Operation(summary = "瓶颈热力图分析")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public YdszResponse<List<FlowBottleneckVO>> bottleneckHeatmap(
      @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME)
          LocalDateTime startTime,
      @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME)
          LocalDateTime endTime) {
    return YdszResponse.success(
        analyticsService.bottleneckHeatmap(startTime, endTime, TenantContextHolder.getTenantId()));
  }

  // ==================== F-06 异常告警检测 ====================

  /**
   * 异常告警检测
   *
   * <p>基于阈值规则检测异常：卡住实例（STUCK）、高驳回率（HIGH_REJECTION）、异常积压（BACKLOG）。
   *
   * @param stuckThresholdHours 卡住阈值（小时），默认 48（可空）
   * @param rejectRateThreshold 驳回率阈值（0~1），默认 0.5（可空）
   * @param backlogThreshold 积压阈值，默认 20（可空）
   * @return 异常告警列表（按严重程度降序）
   */
  @GetMapping("/anomalyAlerts")
  @Operation(summary = "异常告警检测")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public YdszResponse<List<FlowAnomalyVO>> anomalyAlerts(
      @RequestParam(required = false) @Min(1) Integer stuckThresholdHours,
      @RequestParam(required = false) @DecimalMin("0.0") @DecimalMax("1.0")
          Double rejectRateThreshold,
      @RequestParam(required = false) @Min(1) Integer backlogThreshold) {
    return YdszResponse.success(
        analyticsService.detectAnomalies(
            TenantContextHolder.getTenantId(),
            stuckThresholdHours,
            rejectRateThreshold,
            backlogThreshold));
  }

  // ==================== F-04 变更影响预览 ====================

  /**
   * 变更影响预览（发布前 dry-run）
   *
   * <p>分析流程定义发布时对在途实例的影响范围，识别可能受影响的活跃实例和阻塞节点。
   *
   * @param definitionId 流程定义 ID
   * @param nodeIdToCheck 待校验的节点编码（可空，为空则全量返回活跃实例）
   * @return 影响分析结果（风险等级 + 受影响实例 + 阻塞节点 + 发布建议）
   */
  @GetMapping("/impactPreview/{definitionId}")
  @Operation(summary = "变更影响预览")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public YdszResponse<FlowMigrationImpactVO> impactPreview(
      @PathVariable String definitionId,
      @RequestParam(required = false) String nodeIdToCheck) {
    return YdszResponse.success(
        analyticsService.previewImpact(definitionId, nodeIdToCheck, TenantContextHolder.getTenantId()));
  }

  // ==================== 工作流国际化 (i18n) ====================

  /**
   * 获取指定枚举类的全部描述
   *
   * <p>返回的 Map 列表中每条形如 {@code {name: "RUNNING", label: "运行中"}}， 前端可直接用于下拉框 / 单选 / 状态筛选组件渲染。
   *
   * @param enumType 枚举类型（FlowTaskStatus / FlowInstanceStatus / FlowNodeType 等）
   * @param locale 语言（zh_CN/en_US），为空默认 zh_CN
   * @return 枚举描述列表（含 name + label 字段）
   */
  @GetMapping("/i18n/enum/{enumType}")
  @Operation(summary = "获取枚举类型的全部描述")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public YdszResponse<List<Map<String, String>>> enumDescriptions(
      @PathVariable String enumType, @RequestParam(required = false) String locale) {
    return YdszResponse.success(i18nService.getEnumDescriptions(enumType, locale));
  }

  /**
   * 获取单个枚举值的描述
   *
   * <p>适用于只需要展示某一个枚举值描述的场景（如详情页某字段的状态文案）。
   *
   * @param enumType 枚举类型
   * @param enumName 枚举值名称（如 {@code RUNNING}）
   * @param locale 语言
   * @return 描述文本（无翻译时回退到原值）
   */
  @GetMapping("/i18n/enum/{enumType}/{enumName}")
  @Operation(summary = "获取单个枚举值的描述")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public YdszResponse<String> enumDescription(
      @PathVariable String enumType,
      @PathVariable String enumName,
      @RequestParam(required = false) String locale) {
    return YdszResponse.success(i18nService.getEnumDescription(enumType, enumName, locale));
  }

  /**
   * 获取所有支持的语言列表
   *
   * <p>前端首次加载时调用，构建语言切换下拉框；返回形如 {@code [{code: "zh_CN", name: "简体中文"}, {code: "en_US", name:
   * "English"}]}。
   *
   * @return 语言列表（含 code 与 name 字段）
   */
  @GetMapping("/i18n/locales")
  @Operation(summary = "获取支持的语言列表")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public YdszResponse<List<Map<String, String>>> supportedLocales() {
    return YdszResponse.success(i18nService.getSupportedLocales());
  }

  // ==================== Excel 导出（P3-1） ====================

  /**
   * 导出办理人效率排行（Excel）
   *
   * <p>流式写入 response.getOutputStream()，文件名带 yyyyMMddHHmmss 时间戳，
   * RFC 5987 双编码保证中文文件名兼容。
   *
   * @param startTime 起始时间
   * @param endTime 截止时间
   * @param limit 返回条数（默认 20）
   * @param response HTTP 响应对象（用于写出 Excel 流）
   */
  @GetMapping("/export/approverEfficiency")
  @Operation(summary = "导出办理人效率排行（Excel）")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public void exportApproverEfficiency(
      @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime startTime,
      @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime endTime,
      @RequestParam(defaultValue = "20") @Min(1) @Max(100) int limit,
      HttpServletResponse response) throws IOException {
    String fileName = "approver_efficiency_" + DateUtils.formatNow("yyyyMMddHHmmss") + ".xlsx";
    response.setContentType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
    response.setHeader(HttpHeaders.CONTENT_DISPOSITION,
        "attachment; filename=\"" + fileName.replaceAll("[^\\x20-\\x7E]", "_") + "\"; "
            + "filename*=UTF-8''" + URLEncoder.encode(fileName, StandardCharsets.UTF_8)
                .replace("+", "%20"));
    String tenantId = TenantContextHolder.getTenantId();
    List<FlowApproverEfficiencyExportVO> rows =
        analyticsService.exportApproverEfficiency(startTime, endTime, tenantId, limit);
try (ExcelWriter writer = ExcelFacade.write(response.getOutputStream(), FlowApproverEfficiencyExportVO.class)
.sheet("ApproverEfficiency")) {
writer.doWrite(rows);
}
publishDataExportAudit("流程分析", "approver_efficiency", rows.size());
}

  /**
   * 导出流程效率对比（Excel）
   *
   * <p>流式写入 response.getOutputStream()，文件名带 yyyyMMddHHmmss 时间戳，
   * RFC 5987 双编码保证中文文件名兼容。
   *
   * @param startTime 起始时间
   * @param endTime 截止时间
   * @param response HTTP 响应对象（用于写出 Excel 流）
   */
  @GetMapping("/export/flowEfficiency")
  @Operation(summary = "导出流程效率对比（Excel）")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public void exportFlowEfficiency(
      @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime startTime,
      @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime endTime,
      HttpServletResponse response) throws IOException {
    String fileName = "flow_efficiency_" + DateUtils.formatNow("yyyyMMddHHmmss") + ".xlsx";
    response.setContentType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
    response.setHeader(HttpHeaders.CONTENT_DISPOSITION,
        "attachment; filename=\"" + fileName.replaceAll("[^\\x20-\\x7E]", "_") + "\"; "
            + "filename*=UTF-8''" + URLEncoder.encode(fileName, StandardCharsets.UTF_8)
                .replace("+", "%20"));
    String tenantId = TenantContextHolder.getTenantId();
    List<FlowEfficiencyExportVO> rows =
        analyticsService.exportFlowEfficiency(startTime, endTime, tenantId);
try (ExcelWriter writer = ExcelFacade.write(response.getOutputStream(), FlowEfficiencyExportVO.class)
.sheet("FlowEfficiency")) {
writer.doWrite(rows);
}
publishDataExportAudit("流程分析", "flow_efficiency", rows.size());
}

// ==================== 私有辅助方法 ====================

/**
 * 发布数据导出审计事件。
 *
 * <p>事件发布不阻塞业务链路，异常仅记录日志。
 *
 * @param exportModule 导出模块名
 * @param bizType 业务类型
 * @param rowCount 导出行数
 */
  private void publishDataExportAudit(String exportModule, String bizType, int rowCount) {
    fallbackSupport.runQuietly(
        () -> doPublishDataExportAudit(exportModule, bizType, rowCount),
        I18n.message("workflow.audit.data.export.failed", new Object[] {exportModule}));
  }

  /**
   * 实际发布数据导出审计事件。
   *
   * @param exportModule 导出模块名
   * @param bizType 业务类型
   * @param rowCount 导出行数
   */
  private void doPublishDataExportAudit(String exportModule, String bizType, int rowCount) {
    DataExportAuditEvent event =
        DataExportAuditEvent.builder()
            .userId(AuthContextUtils.getUserId())
            .username(AuthContextUtils.getUsername())
            .exportModule(exportModule)
            .bizType(bizType)
            .rowCount(rowCount)
            .traceId(TracerUtils.getTraceId())
            .clientIp(RequestContext.getClientIp())
            .tenantId(AuthContextUtils.getTenantIdOrDefault())
            .exportedAt(System.currentTimeMillis())
            .build();
    eventPublisher.publishEvent(event);
    log.debug(
        I18n.message(
            "workflow.audit.data.export.published",
            new Object[] {exportModule, bizType, rowCount}));
  }
}

