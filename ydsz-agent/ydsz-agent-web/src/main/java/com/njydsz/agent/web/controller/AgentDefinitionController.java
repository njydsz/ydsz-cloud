package com.njydsz.agent.web.controller;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.njydsz.agent.domain.dto.AgentDefinitionDTO;
import com.njydsz.agent.domain.enums.AgentExceptionCode;
import com.njydsz.agent.domain.vo.AgentDefinitionExportVO;
import com.njydsz.agent.domain.vo.AgentDefinitionVO;
import com.njydsz.agent.server.agent.AgentDefinitionService;
import com.njydsz.agent.server.util.ExcelExportUtil;
import com.njydsz.common.audit.annotation.Audit;
import com.njydsz.common.audit.enums.AuditAction;
import com.njydsz.common.audit.enums.AuditType;
import com.njydsz.common.auth.annotation.AuthApiPermission;
import com.njydsz.common.auth.constant.PermissionCodes;
import com.njydsz.common.base.api.ApiVersion;
import com.njydsz.common.core.response.PageResponse;
import com.njydsz.common.core.response.YdszResponse;
import com.njydsz.common.domain.query.PageQuery;
import com.njydsz.common.safe.idempotent.annotation.Idempotent;
import com.njydsz.common.safe.ratelimit.annotation.RateLimit;
import com.njydsz.common.util.date.DateUtils;

/**
 * Agent 定义管理 REST API Controller。
 *
 * <p>提供 Agent 定义的 CRUD 管理接口，是 Agent 能力扩展的配置入口：
 *
 * <ul>
 *   <li>{@code GET /agent/definitions} - 列出所有活跃 Agent 定义
 *   <li>{@code GET /agent/definitions/{id}} - 按主键 ID 获取 Agent 定义
 *   <li>{@code GET /agent/definitions/code/{code}} - 按业务 code 获取 Agent 定义（推荐入口）
 *   <li>{@code POST /agent/definitions} - 创建 Agent 定义
 *   <li>{@code PUT /agent/definitions} - 更新 Agent 定义
 *   <li>{@code DELETE /agent/definitions/{id}} - 删除 Agent 定义
 * </ul>
 *
 * <h3>核心概念</h3>
 *
 * <ul>
 *   <li>{@code AgentDefinition} - Agent 静态定义（system prompt / 工具列表 / 能力配置 / LLM 偏好）
 *   <li>{@code agentCode} - 业务侧 Agent 唯一编码（如 {@code order-analysis-agent}）
 *   <li>Agent 定义与执行实例解耦：定义存储为配置，运行时由 {@link AgentFactory} 按需加载
 * </ul>
 *
 * <h3>安全与稳定性</h3>
 *
 * <ul>
 *   <li>所有写操作均加 {@link Idempotent} 防重（5s TTL）
 *   <li>所有写操作均加 {@link RateLimit} 限流（50 QPS）
 *   <li>所有写操作均加 {@link Audit} 异步落库审计日志
 *   <li>查询 {@code list} 仅返回 {@code isActive=true} 的活跃定义（{@code listActive} 内部过滤）
 * </ul>
 *
 * @author ydsz-team
 * @since 26.10.01
 */
@Slf4j
@ApiVersion("26.10.01")
@RestController
@RequestMapping("/agent/definitions")
@RequiredArgsConstructor
@AuthApiPermission(apiCodes = "agt:definition:list")
public class AgentDefinitionController {

  /** OOXML Content-Type 常量 */
  private static final String CONTENT_TYPE_OOXML =
      "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";

  /** 集合初始容量 */
  private static final int COLLECTION_CAPACITY = 16;

  /** Agent 定义服务（封装 DB CRUD + 业务校验） */
  private final AgentDefinitionService agentDefinitionService;

  /**
   * 列出所有活跃的 Agent 定义。
   *
   * <p>仅返回 {@code isActive=true} 的 Agent 定义，按业务约定排序（通常按 created_at 倒序）。 供前端 Agent 列表页/下拉选择器使用。
   *
   * @return 统一响应结果，data 为 Agent 定义 VO 列表
   */
  @AuthApiPermission(apiCodes = PermissionCodes.AGENT_VIEW)
  @Audit(
      module = "Agent定义",
      type = AuditType.OPERATION,
      action = AuditAction.QUERY,
      content = "'list'")
  @GetMapping
  @Operation(summary = "查询全部 Agent 定义", description = "返回当前租户下所有 Agent 定义列表（不分页）")
  public YdszResponse<List<AgentDefinitionVO>> list() {
    return YdszResponse.success(agentDefinitionService.listActive());
  }

  /**
   * 分页查询活跃 Agent 定义。
   *
   * <p>供前端 Agent 列表页使用，避免一次性返回全部数据。
   *
   * @param query 分页与排序参数
   * @return 统一分页响应
   */
  @AuthApiPermission(apiCodes = PermissionCodes.AGENT_VIEW)
  @Audit(
      module = "Agent定义",
      type = AuditType.OPERATION,
      action = AuditAction.QUERY,
      content = "'listPage'")
  @GetMapping("/page")
  @Operation(summary = "分页查询活跃 Agent 定义")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public PageResponse<List<AgentDefinitionVO>> listPage(@Valid PageQuery query) {
    return agentDefinitionService.listActivePage(query);
  }

  /**
   * 按主键 ID 获取 Agent 定义详情。
   *
   * @param id Agent 定义主键（雪花算法字符串）
   * @return 统一响应结果，data 为 Agent 定义 VO；不存在时返回 error 响应
   */
  @AuthApiPermission(apiCodes = PermissionCodes.AGENT_VIEW)
  @Audit(
      module = "Agent定义",
      type = AuditType.OPERATION,
      action = AuditAction.QUERY,
      content = "'getById: ' + #id")
  @GetMapping("/{id}")
  @Operation(summary = "按 ID 查询 Agent 定义", description = "根据主键 ID 返回单个 Agent 定义详情")
  public YdszResponse<AgentDefinitionVO> getById(@PathVariable String id) {
    AgentDefinitionVO vo = agentDefinitionService.getById(id);
    if (vo == null) {
      return YdszResponse.error(AgentExceptionCode.AGENT_NOT_FOUND, "Agent not found: " + id);
    }
    return YdszResponse.success(vo);
  }

  /**
   * 按业务编码 code 获取 Agent 定义详情。
   *
   * <p>{@code code} 是 Agent 在业务侧的稳定标识（不随主键变化），推荐作为外部调用入口。 与 {@link #getById} 的区别：code
   * 是用户/调用方可见的语义编码，id 是系统内部的主键。
   *
   * @param code Agent 业务编码（全局唯一）
   * @return 统一响应结果，data 为 Agent 定义 VO；不存在时返回 error 响应
   */
  @AuthApiPermission(apiCodes = PermissionCodes.AGENT_VIEW)
  @Audit(
      module = "Agent定义",
      type = AuditType.OPERATION,
      action = AuditAction.QUERY,
      content = "'getByCode: ' + #code")
  @GetMapping("/code/{code}")
  @Operation(summary = "按编码查询 Agent 定义", description = "根据业务编码返回单个 Agent 定义详情")
  public YdszResponse<AgentDefinitionVO> getByCode(@PathVariable String code) {
    AgentDefinitionVO vo = agentDefinitionService.getByCode(code);
    if (vo == null) {
      return YdszResponse.error(AgentExceptionCode.AGENT_NOT_FOUND, "Agent not found: " + code);
    }
    return YdszResponse.success(vo);
  }

  /**
   * 创建 Agent 定义。
   *
   * <p>将 DTO 转换为 VO 后持久化，返回创建后的完整 Agent 定义（带 id / created_at 等）。 业务校验（如 code 唯一性、enabledTools
   * 合法性）由 Service 层完成。
   *
   * @param dto Agent 定义创建请求体
   * @return 统一响应结果，data 为创建后的 Agent 定义 VO
   */
  @AuthApiPermission(apiCodes = PermissionCodes.AGENT_CREATE)
  @Audit(
      module = "Agent定义",
      type = AuditType.OPERATION,
      action = AuditAction.CREATE,
      content = "'create'")
  @Idempotent(key = "ydsz:agent:AgentDefinitionController:create:lock", ttlSeconds = 5)
  @RateLimit(resource = "agent.agentdefinition.create", threshold = 50)
  @PostMapping
  @Operation(summary = "创建 Agent 定义", description = "新建 Agent 定义并返回持久化后的完整信息")
  public YdszResponse<AgentDefinitionVO> create(@Valid @RequestBody AgentDefinitionDTO dto) {
    return YdszResponse.success(agentDefinitionService.create(dto));
  }

  /**
   * 更新 Agent 定义。
   *
   * <p>全量更新指定 ID 的 Agent 定义（PUT 语义），必须传入完整定义。 局部更新场景建议用 PATCH 接口（暂未提供，必要时基于此方法扩展）。
   *
   * @param dto Agent 定义更新请求体（必须含 id）
   * @return 统一响应结果，data 为更新后的 Agent 定义 VO
   */
  @AuthApiPermission(apiCodes = PermissionCodes.AGENT_UPDATE)
  @Audit(
      module = "Agent定义",
      type = AuditType.OPERATION,
      action = AuditAction.UPDATE,
      content = "'update'")
  @RateLimit(resource = "agent.agentdefinition.update", threshold = 50)
  @Idempotent(key = "ydsz:agent:AgentDefinitionController:update:lock", ttlSeconds = 5)
  @PutMapping
  @Operation(summary = "更新 Agent 定义", description = "按 DTO 中的 ID 全量更新 Agent 定义")
  public YdszResponse<AgentDefinitionVO> update(@Valid @RequestBody AgentDefinitionDTO dto) {
    return YdszResponse.success(agentDefinitionService.update(dto));
  }

  /**
   * 删除 Agent 定义（逻辑删除）。
   *
   * <p>调用 {@link AgentDefinitionService#removeById} 删除指定 ID 的 Agent 定义； 是否为物理删除由 Service
   * 层决定（推荐使用逻辑删除 + 状态字段标记）。
   *
   * @param id Agent 定义主键
   * @return 统一响应结果，data 为 true 表示删除成功，false 表示记录不存在
   */
  @AuthApiPermission(apiCodes = PermissionCodes.AGENT_DELETE)
  @Audit(
      module = "Agent定义",
      type = AuditType.OPERATION,
      action = AuditAction.DELETE,
      content = "'delete'")
  @Idempotent(key = "ydsz:agent:AgentDefinitionController:delete:lock", ttlSeconds = 5)
  @RateLimit(resource = "agent.agentdefinition.delete", threshold = 50)
  @DeleteMapping("/{id}")
  @Operation(summary = "删除 Agent 定义", description = "按主键 ID 删除指定 Agent 定义")
  public YdszResponse<Boolean> delete(@PathVariable String id) {
    return YdszResponse.success(agentDefinitionService.removeById(id));
  }

  /**
   * 导出 Agent 定义列表（Excel）
   *
   * <p>全量导出当前活跃（{@code isActive=true}）的 Agent 定义列表，自动聚合后一次性写入。
   * SuperFastExcelWriter 每次 {@code doWrite} 输出完整 xlsx，禁止多次调用，因此先聚合再写入。
   * 文件名为 {@code agent_definitions_yyyyMMddHHmmss.xlsx}。
   *
   * <p>Excel 表头和列宽通过 {@link AgentDefinitionExportVO} 上的 {@code @ExcelProperty} 注解定义。
   *
   * @param response HTTP 响应对象，导出文件写入其输出流
   * @throws IOException 写入响应流失败时抛出
   */
  @Operation(summary = "导出 Agent 定义列表（Excel）")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @GetMapping("/export")
  public void exportAgentDefinitions(HttpServletResponse response) throws IOException {
    String fileName = "agent_definitions_" + DateUtils.formatNow("yyyyMMddHHmmss") + ".xlsx";
    response.setContentType(CONTENT_TYPE_OOXML);
    response.setHeader(HttpHeaders.CONTENT_DISPOSITION, buildRfc5987ContentDisposition(fileName));
    List<AgentDefinitionVO> all = agentDefinitionService.listActive();
    List<AgentDefinitionExportVO> rows = new ArrayList<>(all.size());
    for (AgentDefinitionVO vo : all) {
      rows.add(toExportVO(vo));
    }
    ExcelExportUtil.write(response.getOutputStream(), rows, AgentDefinitionExportVO.class, "AgentDefinitions");
  }

  // ==================== 私有转换方法 ====================

  /**
   * 将 {@link AgentDefinitionVO} 转换为 Excel 导出行。
   *
   * @param vo Agent 定义 VO
   * @return Excel 导出行
   */
  private AgentDefinitionExportVO toExportVO(AgentDefinitionVO vo) {
    AgentDefinitionExportVO export = new AgentDefinitionExportVO();
    export.setAgentCode(vo.getAgentCode());
    export.setAgentName(vo.getAgentName());
    export.setAgentType(vo.getAgentType());
    export.setDescription(vo.getDescription());
    export.setModelConfig(vo.getModelConfig());
    export.setToolNames(vo.getToolNames());
    export.setTemperature(vo.getTemperature() != null ? vo.getTemperature().toString() : null);
    export.setMaxTokens(vo.getMaxTokens() != null ? vo.getMaxTokens().toString() : null);
    export.setCreatedBy(vo.getCreatedBy());
    export.setCreatedAt(vo.getCreatedAt() != null ? vo.getCreatedAt().toString() : null);
    export.setUpdatedBy(vo.getUpdatedBy());
    export.setUpdatedAt(vo.getUpdatedAt() != null ? vo.getUpdatedAt().toString() : null);
    return export;
  }

  /**
   * 构建 RFC 6266 / RFC 5987 双编码 Content-Disposition 值。
   *
   * @param fileName 原始文件名
   * @return 符合 RFC 6266 的 Content-Disposition 值
   */
  private static String buildRfc5987ContentDisposition(String fileName) {
    String asciiFallback = fileName.replaceAll("[^\\x20-\\x7E]", "_");
    String utf8Encoded =
        URLEncoder.encode(fileName, StandardCharsets.UTF_8).replace("+", "%20");
    return String.format(
        "attachment; filename=\"%s\"; filename*=UTF-8''%s", asciiFallback, utf8Encoded);
  }
}
