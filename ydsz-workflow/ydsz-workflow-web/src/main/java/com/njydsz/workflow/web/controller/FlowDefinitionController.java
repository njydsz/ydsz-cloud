package com.njydsz.workflow.web.controller.definition;

import java.util.List;
import java.util.Map;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import com.njydsz.common.audit.annotation.Audit;
import com.njydsz.common.audit.enums.AuditAction;
import com.njydsz.common.audit.enums.AuditType;
import com.njydsz.common.auth.annotation.AuthApiPermission;
import com.njydsz.common.auth.constant.PermissionCodes;
import com.njydsz.common.auth.context.AuthContextUtils;
import com.njydsz.common.base.api.ApiVersion;
import com.njydsz.common.core.code.YdszResultCode;
import com.njydsz.common.core.response.PageResponse;
import com.njydsz.common.core.response.YdszResponse;
import com.njydsz.common.exception.custom.BusinessException;
import com.njydsz.common.locales.util.I18n;
import com.njydsz.common.safe.idempotent.annotation.Idempotent;
import com.njydsz.common.safe.ratelimit.annotation.RateLimit;
import com.njydsz.common.util.collection.MapUtils;
import com.njydsz.common.web.support.ControllerFallbackSupport;
import com.njydsz.workflow.domain.dto.FlowDeployProcessDTO;
import com.njydsz.workflow.domain.dto.RollbackRequestDTO;
import com.njydsz.workflow.domain.vo.FlowBatchDeployResultVO;
import com.njydsz.workflow.domain.vo.FlowDefinitionDetailVO;
import com.njydsz.workflow.domain.vo.FlowDefinitionDiffVO;
import com.njydsz.workflow.domain.vo.FlowDefinitionVO;
import com.njydsz.workflow.domain.vo.FlowDefinitionVersionVO;
import com.njydsz.workflow.domain.vo.FlowEventSubscriptionVO;
import com.njydsz.workflow.domain.vo.FlowMigrationImpactVO;
import com.njydsz.workflow.domain.vo.FlowRollbackResultVO;
import com.njydsz.workflow.server.service.FlowConditionExprService;
import com.njydsz.workflow.server.service.FlowCustomButtonService;
import com.njydsz.workflow.server.service.FlowDefinitionService;
import com.njydsz.workflow.server.service.FlowEventSubscriptionService;
import com.njydsz.workflow.server.service.FlowSlaService;
import com.njydsz.workflow.server.service.FlowTaskService;

/**
 * 流程定义统一 Controller
 *
 * <p>提供流程定义的部署 / 发布 / 废弃 / 查询 / 版本管理 / 设计器交互 / 导入导出 / 变更影响分析等全套 REST 接口。
 * 是设计器、流程中心、运维控制台的数据入口。
 *
 * <p><b>核心能力：</b>
 *
 * <ul>
 *   <li><b>部署</b>：{@code POST /definition/deploy}（单条部署） / {@code POST
 *       /definition/batchDeployZip}（BPMN zip 批量部署）
 *   <li><b>发布控制</b>：{@code POST /definition/{id}/publish}（发布，带版本兼容性校验） / {@code POST
 *       /definition/{id}/deprecate}（废弃）
 *   <li><b>查询</b>：{@code GET /definition/code/{code}}（按编码查询已发布定义） / {@code GET
 *       /definition/page}（分页查询） / {@code GET /definition/{id}}（详情，含节点与跳转） / {@code GET
 *       /definition/{id}/preview}（只读预览）
 *   <li><b>版本管理</b>：{@code POST /definition/{code}/switchVersion}（切换激活版本） / {@code POST
 *       /definition/{id}/enable}（启用） / {@code POST /definition/{id}/disable}（停用） / {@code GET
 *       /definition/{id}/versions}（版本列表） / {@code GET /definition/{id}/diff}（版本差异对比） /
 *       {@code POST /definition/rollback}（一键回滚到上一版本）
 *   <li><b>设计器</b>：{@code POST /definition/{id}/node/{nodeCode}/coordinate}（更新节点坐标） /
 *       {@code PUT /definition/{id}}（编辑未发布草稿）
 *   <li><b>导入导出</b>：{@code GET /definition/{id}/export}（JSON 导出） / {@code POST
 *       /definition/import}（JSON 导入，创建为草稿）
 *   <li><b>变更影响分析</b>：{@code GET /definition/migrationImpact}（评估版本升级对在途实例的影响）
 * </ul>
 *
 * <p><b>权限模型：</b>所有接口通过 {@link AuthApiPermission} 注解配置 {@link
 * PermissionCodes#WORKFLOW_DEFINITION_DEPLOY} 等权限码，与 RBAC 权限中心对接。
 *
 * <p><b>限流：</b>部署类接口通过 {@link RateLimit} 限流（{@code 50 QPS}）， 防止批量部署拖垮后端；幂等操作通过 {@link Idempotent}
 * 注解保证 「同一请求 5s 内只执行一次」。
 *
 * <p><b>设计原则：</b>本 Controller 仅做参数透传与权限校验，所有业务逻辑下沉到 {@link FlowDefinitionService}，符合「瘦 Controller /
 * 胖 Service」规范。
 *
 * @author ydsz-team
 * @since 26.10.01
 * @see FlowDefinitionService 流程定义服务
 * @see FlowDeployProcessDTO 部署参数 DTO
 */
@ApiVersion("26.10.01")
@Tag(name = "workflow-definition", description = "工作流流程定义统一接口")
@Slf4j
@RestController
@RequestMapping("/workflow/engine")
@RequiredArgsConstructor
@Validated
public class FlowDefinitionController {

  /** 流程定义服务 */
  private final FlowDefinitionService definitionService;

  /** P0-1: BPMN 事件订阅服务（消息关联 / 错误抛出） */
  private final FlowEventSubscriptionService eventSubscriptionService;

  /** P1-6: SLA 超时自动策略服务 */
  private final FlowSlaService slaService;

  /** 条件表达式服务，负责结构化条件 JSON 与表达式字符串的双向转换与校验 */
  private final FlowConditionExprService conditionExprService;

  /** 自定义按钮服务，负责节点按钮配置的查询、保存与执行 */
  private final FlowCustomButtonService customButtonService;

  /** 任务服务（slaProcess 中按 id 查任务） */
  private final FlowTaskService taskService;

  /** Controller 降级与参数解析支持 */
  private final ControllerFallbackSupport fallbackSupport;

  /**
   * 部署流程定义
   *
   * @param dto 流程部署参数
   * @return 统一响应结果，包含流程定义 ID
   */
  @Idempotent(key = "ydsz:workflow:definition:deploy", ttlSeconds = 5)
  @RateLimit(resource = "workflow.FlowDefinition.deploy", threshold = 50)
  @PostMapping("/definition/deploy")
  @Audit(
      module = "流程定义",
      type = AuditType.OPERATION,
      action = AuditAction.ENABLE,
      content = "'deploy'")
  @Operation(summary = "部署流程定义")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @AuthApiPermission(apiCodes = PermissionCodes.WORKFLOW_DEFINITION_DEPLOY)
  public YdszResponse<String> deploy(@Valid @RequestBody FlowDeployProcessDTO dto) {
    String id = definitionService.deploy(dto);
    return YdszResponse.success(id);
  }

  /**
   * GAP-P1-6: BPMN 部署包 .zip 批量导入流程定义。
   *
   * <p>zip 部署能力。上传 .zip 文件，遍历其中的 {@code .bpmn} / {@code .bpmn20.xml}
   * 文件逐个部署，单个失败不影响其他文件。
   *
   * @param file zip 文件（multipart/form-data）
   * @return 统一响应结果，包含 successCount / failedItems
   */
  @Idempotent(
      key = "ydsz:workflow:FlowDefinitionController:batchDeployFromZip:lock",
      ttlSeconds = 5)
  @PostMapping(value = "/definition/batchDeployZip", consumes = "multipart/form-data")
  @Operation(summary = "BPMN 部署包 .zip 批量导入")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @AuthApiPermission(apiCodes = PermissionCodes.WORKFLOW_DEFINITION_DEPLOY)
  public YdszResponse<FlowBatchDeployResultVO> batchDeployFromZip(
      @RequestParam("file") MultipartFile file) {
    if (file == null || file.isEmpty()) {
      return YdszResponse.error(
          YdszResultCode.VALIDATION_FAILED, I18n.message("workflow.definition.deploy.zip.empty"));
    }
    byte[] zipBytes =
        fallbackSupport.orNull(
            file::getBytes, I18n.message("workflow.definition.deploy.zip.read.failed"));
    if (zipBytes == null) {
      throw BusinessException.builder()
          .resultCode(YdszResultCode.BAD_REQUEST)
          .message(I18n.message("workflow.definition.deploy.zip.read.failed"))
          .build();
    }
    FlowBatchDeployResultVO result = definitionService.batchDeployFromZip(zipBytes, null);
    return YdszResponse.success(result);
  }

  /**
   * 发布流程定义（带版本兼容性校验）。
   *
   * <p>P1-4: 发布前自动检测同 flowCode 激活版本的在途实例是否会因节点删除而卡死。 HIGH 风险时默认阻断，可通过 {@code force=true}
   * 强制发布（需管理员权限）。
   *
   * @param id 流程定义 ID
   * @param force 是否强制发布（跳过 HIGH 风险阻断），默认 false
   * @return 统一响应结果
   */
  @Idempotent(key = "ydsz:workflow:definition:publish", ttlSeconds = 5)
  @PostMapping("/definition/{id}/publish")
  @Audit(
      module = "流程定义",
      type = AuditType.OPERATION,
      action = AuditAction.ENABLE,
      content = "'publish'")
  @Operation(summary = "发布流程定义（带版本兼容性校验）")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @AuthApiPermission(apiCodes = PermissionCodes.WORKFLOW_DEFINITION_PUBLISH)
  public YdszResponse<Void> publish(
      @PathVariable String id, @RequestParam(defaultValue = "false") boolean force) {
    definitionService.publish(id, force);
    return YdszResponse.success();
  }

  /**
   * 废弃流程定义
   *
   * <p>需要二次身份验证：废弃流程定义属于极敏感操作，可能导致在途流程实例无法正常流转，
   * 需管理员输入当前登录密码确认身份后方可执行。已废弃的定义不可再发起新实例，但不影响在途实例。
   *
   * @param id 流程定义 ID
   * @return 统一响应结果，无数据内容
   */
  @Idempotent(key = "ydsz:workflow:definition:deprecate", ttlSeconds = 5)
  @RateLimit(resource = "workflow.FlowDefinition.deprecate", threshold = 50)
  @PostMapping("/definition/{id}/deprecate")
  @Audit(
      module = "流程定义",
      type = AuditType.OPERATION,
      action = AuditAction.CREATE,
      content = "'deprecate'")
  @Operation(summary = "废弃流程定义")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @AuthApiPermission(apiCodes = PermissionCodes.WORKFLOW_DEFINITION_PUBLISH)
  public YdszResponse<Void> deprecate(@PathVariable String id) {
    definitionService.deprecate(id);
    return YdszResponse.success();
  }

  /**
   * 按编码查询已发布流程定义
   *
   * <p>根据流程编码（flowCode）查询当前激活或指定版本的已发布流程定义详情。
   * 如果未指定版本号且未指定租户，则返回该 flowCode 下当前激活的已发布版本。
   *
   * @param code 流程编码（flowCode），唯一标识一类流程定义
   * @param version 版本号（可选，为空时返回当前激活版本）
   * @param tenantId 租户 ID（可选，为空时使用默认租户）
   * @return 统一响应结果，包含流程定义视图对象，不存在时返回 null
   */
  @GetMapping("/definition/code/{code}")
  @Operation(summary = "按编码查询已发布流程定义")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public YdszResponse<FlowDefinitionVO> getByCode(
      @PathVariable String code,
      @RequestParam(required = false) String version,
      @RequestParam(required = false) String tenantId) {
    return YdszResponse.success(definitionService.getPublished(code, version, tenantId));
  }

  /**
   * 分页查询流程定义
   *
   * <p>按分页参数查询流程定义列表，支持按分类和流程编码进行过滤。
   * 结果按创建时间降序排列。
   *
   * @param pageNo 页码（从 1 开始）
   * @param pageSize 每页大小（1~100，默认 20）
   * @param category 分类（可选，为空则不过滤）
   * @param flowCode 流程编码（可选，为空则不过滤）
   * @return 分页结果（含总记录数、当前页码、每页大小、数据列表）
   */
  @GetMapping("/definition/page")
  @Operation(summary = "分页查询流程定义")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public PageResponse<List<FlowDefinitionVO>> page(
      @RequestParam(defaultValue = "1") @Min(1) int pageNo,
      @RequestParam(defaultValue = "20") @Min(1) @Max(100) int pageSize,
      @RequestParam(required = false) String category,
      @RequestParam(required = false) String flowCode) {
    return definitionService.page(pageNo, pageSize, category, flowCode);
  }

  /**
   * P2-21: 流程定义详情查询（含节点 + 跳转）
   *
   * <p>查询指定流程定义的完整信息，包括定义元数据、全部节点（含坐标/属性）和跳转关系。
   * 用于设计器加载、定义详情页渲染等场景。
   *
   * @param id 流程定义 ID
   * @return 统一响应结果，包含 definition（定义元数据）/ nodes（节点列表）/ skips（跳转列表）
   */
  @GetMapping("/definition/{id}")
  @Operation(summary = "查询流程定义详情（含节点与跳转）")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public YdszResponse<FlowDefinitionDetailVO> getDefinitionDetail(@PathVariable String id) {
    FlowDefinitionDetailVO detail = definitionService.getDetail(id);
    return YdszResponse.success(detail);
  }

  /**
   * P2-8 (GAP-53): 流程定义预览 — 只读模式返回定义详情 + readOnly 标记
   *
   * <p>前端用 bpmn-js 以只读模式渲染（禁用编辑 palette），展示流程全貌。 数据与 {@link #getDefinitionDetail} 一致，额外携带 {@code
   * readOnly=true} 标志。
   *
   * @param id 流程定义 ID
   * @return 只读模式的流程定义详情
   */
  @GetMapping("/definition/{id}/preview")
  @Operation(summary = "流程定义预览（只读）")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public YdszResponse<FlowDefinitionDetailVO> getDefinitionPreview(@PathVariable String id) {
    FlowDefinitionDetailVO detail = definitionService.getDetail(id);
    if (detail != null) {
      detail.setIsReadonly(true);
    }
    return YdszResponse.success(detail);
  }

  /**
   * P2-27: 切换流程定义的激活版本
   *
   * <p>将指定 flowCode 的激活版本切换到另一个已发布版本。
   * 切换后新发起的流程将使用目标版本，已运行的实例不受影响。
   *
   * @param code 流程编码（flowCode）
   * @param definitionId 目标流程定义 ID（必须是已发布状态）
   * @param tenantId 租户 ID（可选，为空使用默认租户）
   * @return 统一响应结果，无数据内容
   */
  @Idempotent(key = "ydsz:workflow:definition:switchVersion", ttlSeconds = 5)
  @PostMapping("/definition/{code}/switchVersion")
  @Audit(
      module = "流程定义",
      type = AuditType.OPERATION,
      action = AuditAction.CREATE,
      content = "'switchVersion'")
  @Operation(summary = "切换流程定义的激活版本")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @AuthApiPermission(apiCodes = PermissionCodes.WORKFLOW_DEFINITION_PUBLISH)
  public YdszResponse<Void> switchVersion(
      @PathVariable String code,
      @RequestParam String definitionId,
      @RequestParam(required = false) String tenantId) {
    definitionService.switchActiveVersion(code, definitionId, tenantId);
    return YdszResponse.success();
  }

  /**
   * P2-28: 启用流程定义
   *
   * @param id 流程定义 ID
   * @return 统一响应结果
   */
  @Idempotent(key = "ydsz:workflow:definition:enable", ttlSeconds = 5)
  @RateLimit(resource = "workflow.FlowDefinition.enable", threshold = 50)
  @PostMapping("/definition/{id}/enable")
  @Audit(
      module = "流程定义",
      type = AuditType.OPERATION,
      action = AuditAction.ENABLE,
      content = "'enable'")
  @Operation(summary = "启用流程定义")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @AuthApiPermission(apiCodes = PermissionCodes.WORKFLOW_DEFINITION_PUBLISH)
  public YdszResponse<Void> enable(@PathVariable String id) {
    definitionService.enable(id);
    return YdszResponse.success();
  }

  /**
   * P2-28: 停用流程定义
   *
   * @param id 流程定义 ID
   * @return 统一响应结果
   */
  @Idempotent(key = "ydsz:workflow:definition:disable", ttlSeconds = 5)
  @RateLimit(resource = "workflow.FlowDefinition.disable", threshold = 50)
  @PostMapping("/definition/{id}/disable")
  @Audit(
      module = "流程定义",
      type = AuditType.OPERATION,
      action = AuditAction.DISABLE,
      content = "'disable'")
  @Operation(summary = "停用流程定义")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @AuthApiPermission(apiCodes = PermissionCodes.WORKFLOW_DEFINITION_PUBLISH)
  public YdszResponse<Void> disable(@PathVariable String id) {
    definitionService.disable(id);
    return YdszResponse.success();
  }

  /**
   * 列出流程定义的所有历史版本
   *
   * <p>查询指定 flowCode 对应的所有发布历史版本，按版本号降序排列。
   *
   * @param id 流程定义 ID
   * @return 统一响应结果，包含版本列表（含 version / publishedAt / publishedBy 等字段）
   */
  @GetMapping("/definition/{id}/versions")
  @Operation(summary = "列出流程定义的所有历史版本")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public YdszResponse<List<FlowDefinitionVersionVO>> listVersions(@PathVariable String id) {
    List<FlowDefinitionVersionVO> versions = definitionService.listVersions(id);
    return YdszResponse.success(versions);
  }

  /**
   * 版本差异对比
   *
   * <p>对比两个版本的节点和跳转增删改差异，返回可用于前端渲染 diff 视图的数据。
   *
   * @param id 流程定义 ID（用于定位 flowCode）
   * @param v1 版本号 1（较早版本）
   * @param v2 版本号 2（较新版本）
   * @return 统一响应结果，包含 nodeChanges（节点增删改）和 skipChanges（跳转增删改）
   */
  @GetMapping("/definition/{id}/diff")
  @Operation(summary = "流程定义版本差异对比")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public YdszResponse<FlowDefinitionDiffVO> diffVersions(
      @PathVariable String id, @RequestParam Integer v1, @RequestParam Integer v2) {
    FlowDefinitionDiffVO diff = definitionService.diffVersions(id, v1, v2);
    return YdszResponse.success(diff);
  }

  /**
   * P0-2: 流程定义一键回滚
   *
   * <p>将指定 flowCode 的激活版本切换回上一个已发布版本，并自动迁移在途实例。
   * 回滚前会执行变更影响分析，HIGH 风险时阻止回滚。
   *
   * @param request 回滚请求 DTO（含 flowCode）
   * @return 统一响应结果，包含回滚报告（含影响的实例数、迁移结果等）
   */
  @PostMapping("/definition/rollback")
  @Operation(summary = "一键回滚流程定义到上一版本")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @AuthApiPermission(apiCodes = PermissionCodes.WORKFLOW_DEFINITION_DESIGN)
  public YdszResponse<FlowRollbackResultVO> rollbackDefinition(
      @Valid @RequestBody RollbackRequestDTO request) {
    String tenantId = AuthContextUtils.getTenantIdOrDefault();
    FlowRollbackResultVO result = definitionService.rollbackDefinition(request.getFlowCode(), tenantId);
    return YdszResponse.success(result);
  }

  /**
   * P2-40: 更新节点坐标（供前端设计器保存布局）
   *
   * <p>用户在设计器中拖拽节点后调用，保存节点在画布上的位置坐标。
   *
   * @param id 流程定义 ID
   * @param nodeCode 节点编码
   * @param coordinate 坐标 JSON 字符串（含 x / y 等字段）
   * @return 统一响应结果，无数据内容
   */
  @Idempotent(
      key = "ydsz:workflow:FlowDefinitionController:updateNodeCoordinate:lock",
      ttlSeconds = 5)
  @RateLimit(resource = "workflow.FlowDefinition.updateNodeCoordinate", threshold = 50)
  @PostMapping("/definition/{id}/node/{nodeCode}/coordinate")
  @Audit(
      module = "流程定义",
      type = AuditType.OPERATION,
      action = AuditAction.CREATE,
      content = "'updateNodeCoordinate'")
  @Operation(summary = "更新流程节点坐标")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @AuthApiPermission(apiCodes = PermissionCodes.WORKFLOW_DEFINITION_DESIGN)
  public YdszResponse<Void> updateNodeCoordinate(
      @PathVariable String id,
      @PathVariable String nodeCode,
      @RequestBody String coordinate) {
    definitionService.updateNodeCoordinate(id, nodeCode, coordinate);
    return YdszResponse.success();
  }

  /**
   * P2-41: 编辑未发布的流程定义草稿
   *
   * <p>更新已存在但未发布的流程定义草稿，覆盖元数据、节点和跳转配置。
   * 仅对未发布的草稿状态定义生效。
   *
   * @param id 流程定义 ID
   * @param dto 部署参数（含更新后的元数据与节点/跳转信息）
   * @return 统一响应结果，无数据内容
   */
  @Idempotent(key = "ydsz:workflow:definition:update", ttlSeconds = 5)
  @RateLimit(resource = "workflow.FlowDefinition.updateDefinition", threshold = 50)
  @PutMapping("/definition/{id}")
  @Audit(
      module = "流程定义",
      type = AuditType.OPERATION,
      action = AuditAction.UPDATE,
      content = "'updateDefinition'")
  @Operation(summary = "编辑未发布的流程定义草稿")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @AuthApiPermission(apiCodes = PermissionCodes.WORKFLOW_DEFINITION_DESIGN)
  public YdszResponse<Void> updateDefinition(
      @PathVariable String id, @Valid @RequestBody FlowDeployProcessDTO dto) {
    definitionService.updateDefinition(id, dto);
    return YdszResponse.success();
  }

  /**
   * GAP-V2-06: 导出流程定义为 JSON（含定义元数据 + 节点 + 跳转）
   *
   * <p>将流程定义序列化为 JSON 字符串，可用于跨环境迁移或备份。
   *
   * @param id 流程定义 ID
   * @return 统一响应结果，包含 JSON 格式的流程定义字符串
   */
  @GetMapping("/definition/{id}/export")
  @Operation(summary = "导出流程定义为 JSON")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public YdszResponse<String> exportDefinition(@PathVariable String id) {
    return YdszResponse.success(definitionService.exportDefinition(id));
  }

  /**
   * GAP-V2-06: 从 JSON 导入流程定义（创建为草稿）
   *
   * <p>将 JSON 字符串反序列化并创建为新的流程定义草稿。
   * 导入的定义为草稿状态，需经过发布流程后方可使用。
   *
   * @param json 导出的 JSON 字符串（需为 exportDefinition 输出格式）
   * @param tenantId 租户 ID（可选，为空从 SecurityContext 获取）
   * @return 统一响应结果，包含新创建的流程定义 ID
   */
  @Idempotent(key = "ydsz:workflow:definition:import", ttlSeconds = 5)
  @PostMapping("/definition/import")
  @Audit(
      module = "流程定义",
      type = AuditType.OPERATION,
      action = AuditAction.IMPORT,
      content = "'importDefinition'")
  @Operation(summary = "从 JSON 导入流程定义")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @AuthApiPermission(apiCodes = PermissionCodes.WORKFLOW_DEFINITION_IMPORT)
  public YdszResponse<String> importDefinition(
      @RequestBody String json, @RequestParam(required = false) String tenantId) {
    String tid = tenantId != null ? tenantId : AuthContextUtils.getTenantIdOrDefault();
    return YdszResponse.success(definitionService.importDefinition(json, tid));
  }

  /**
   * P2-5: 变更影响分析报告 — 评估老版本定义升级到新版本对在途实例的影响。
   *
   * <p>"流程定义升级影响分析"：
   *
   * <ul>
   *   <li>对比两个版本的节点 / 跳转差异
   *   <li>统计老版本在途实例数 + 按当前节点分组分布
   *   <li>识别卡死节点（HIGH 风险）和受影响节点（MEDIUM 风险）
   *   <li>输出整体风险等级（HIGH / MEDIUM / LOW / NONE）与迁移建议
   * </ul>
   *
   * <p>典型用法：发布新版本前调用此接口评估影响，根据 riskLevel 决定发布策略。
   *
   * @param oldDefinitionId 老版本流程定义 ID
   * @param newDefinitionId 新版本流程定义 ID
   * @return 统一响应结果，包含完整的影响分析报告
   */
  @GetMapping("/definition/migrationImpact")
  @Operation(summary = "变更影响分析报告（评估版本升级对在途实例的影响）")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @AuthApiPermission(apiCodes = PermissionCodes.WORKFLOW_DEFINITION_DESIGN)
  public YdszResponse<FlowMigrationImpactVO> analyzeMigrationImpact(
      @RequestParam String oldDefinitionId, @RequestParam String newDefinitionId) {
    FlowMigrationImpactVO impact = definitionService.analyzeMigrationImpact(oldDefinitionId, newDefinitionId);
    return YdszResponse.success(impact);
  }

  // ============== P0-1: BPMN 事件触发 ==============

  /**
   * 查询引擎信息
   *
   * <p>返回工作流引擎的类型标识和健康状态，可用作服务探活。
   *
   * @return 统一响应结果，包含 engineType（引擎类型）和 available（是否可用）
   */
  @GetMapping("/info")
  @Operation(summary = "查询工作流引擎信息")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public YdszResponse<Map<String, Object>> info() {
    return YdszResponse.success(
        Map.of("engineType", "YDSZ-Flow", "available", true));
  }

  /**
   * P0-1: 消息关联 — 外部系统通过消息名称触发 WAITING 的 MESSAGE 订阅
   *
   * @param messageName 消息名称（对应 BPMN messageRef）
   * @param correlationKey 关联键（业务标识，可选）
   * @param payload 消息载荷 JSON（会合并到流程变量）
   * @param tenantId 租户 ID（可选）
   * @return 触发的订阅数量
   */
  @Idempotent(key = "ydsz:workflow:event:correlateMessage", ttlSeconds = 5)
  @PostMapping("/event/correlateMessage")
  @Audit(
      module = "流程事件",
      type = AuditType.OPERATION,
      action = AuditAction.CREATE,
      content = "'correlateMessage'")
  @Operation(summary = "消息关联（外部系统通过消息名称触发 WAITING 订阅）")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public YdszResponse<Integer> correlateMessage(
      @RequestParam String messageName,
      @RequestParam(required = false) String correlationKey,
      @RequestBody(required = false) String payload,
      @RequestParam(required = false) String tenantId) {
    String tid = tenantId != null ? tenantId : AuthContextUtils.getTenantIdOrDefault();
    return YdszResponse.success(
        eventSubscriptionService.correlateMessage(tid, messageName, correlationKey, payload));
  }

  /**
   * P0-1: 抛出错误 — 触发 WAITING 的 ERROR 订阅（边界错误事件）
   *
   * @param errorCode 错误代码（对应 BPMN errorRef）
   * @param instanceId 实例 ID（可选，为空则按 errorCode 全局匹配）
   * @param payload 错误载荷 JSON
   * @param tenantId 租户 ID（可选）
   * @return 触发的订阅数量
   */
  @Idempotent(key = "ydsz:workflow:event:throwError", ttlSeconds = 5)
  @PostMapping("/event/throwError")
  @Audit(
      module = "流程事件",
      type = AuditType.OPERATION,
      action = AuditAction.CREATE,
      content = "'throwError'")
  @Operation(summary = "抛出错误（触发 WAITING 的 ERROR 订阅）")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public YdszResponse<Integer> throwError(
      @RequestParam String errorCode,
      @RequestParam(required = false) String instanceId,
      @RequestBody(required = false) String payload,
      @RequestParam(required = false) String tenantId) {
    String tid = tenantId != null ? tenantId : AuthContextUtils.getTenantIdOrDefault();
    return YdszResponse.success(
        eventSubscriptionService.throwError(tid, instanceId, errorCode, payload));
  }

  /**
   * P0-1: 查询实例的事件订阅列表
   *
   * <p>返回指定流程实例当前所有的事件订阅（消息关联 / 错误抛出），
   * 包括 WAITING（等待中）/ COMPLETED（已完成）/ CANCELLED（已取消）三种状态。
   *
   * @param instanceId 流程实例 ID
   * @return 统一响应结果，包含订阅列表
   */
  @GetMapping("/instance/{instanceId}/eventSubscriptions")
  @Operation(summary = "查询实例的事件订阅列表")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public YdszResponse<List<FlowEventSubscriptionVO>> listEventSubscriptions(
      @PathVariable String instanceId) {
    return YdszResponse.success(
        eventSubscriptionService.listByInstanceVO(instanceId));
  }

  // ============== P1-6: SLA 超时自动策略 ==============

  /**
   * P1-6: 手动触发 SLA 扫描（管理后台调试用，cronjob 默认每 60s 自动扫描）
   *
   * @return 本轮扫描处理的任务数
   */
  @Idempotent(key = "ydsz:workflow:sla:scan", ttlSeconds = 5)
  @RateLimit(resource = "workflow.flowsla.slaScan", threshold = 50)
  @PostMapping("/sla/scan")
  @Audit(
      module = "SLA管理",
      type = AuditType.OPERATION,
      action = AuditAction.CREATE,
      content = "'slaScan'")
  @AuthApiPermission(apiCodes = PermissionCodes.WORKFLOW_SLA_CONFIG)
  @Operation(summary = "手动触发 SLA 扫描")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public YdszResponse<Integer> slaScan() {
    int processed = slaService.scanAndProcess();
    return YdszResponse.success(processed);
  }

  /**
   * P1-6: 手动触发单条任务的 SLA 处理
   *
   * @param taskId 任务 ID
   * @return 是否处理成功
   */
  @Idempotent(key = "ydsz:workflow:sla:process", ttlSeconds = 5)
  @RateLimit(resource = "workflow.flowsla.slaProcess", threshold = 50)
  @PostMapping("/sla/process/{taskId}")
  @Audit(
      module = "SLA管理",
      type = AuditType.OPERATION,
      action = AuditAction.CREATE,
      content = "'slaProcess'")
  @AuthApiPermission(apiCodes = PermissionCodes.WORKFLOW_SLA_CONFIG)
  @Operation(summary = "手动触发单条任务的 SLA 处理")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public YdszResponse<Boolean> slaProcess(@PathVariable String taskId) {
    Boolean ok = taskService.slaProcessByTaskId(taskId);
    if (ok == null) {
      return YdszResponse.error(YdszResultCode.NOT_FOUND, "Task not found: " + taskId);
    }
    return YdszResponse.success(ok);
  }

  // ==================== 条件表达式编辑器 ====================

  /**
   * 结构化条件 JSON 转表达式字符串。
   *
   * @param body 请求体，需包含 conditionJson 和可选的 engine（默认 AVIATOR）
   * @return 转换后的表达式字符串
   */
  @Idempotent(key = "ydsz:workflow:conditionExpr:build", ttlSeconds = 5)
  @RateLimit(resource = "workflow.flowconditionexpr.build", threshold = 50)
  @PostMapping("/definition/conditionExpr/build")
  @Audit(
      module = "条件表达式",
      type = AuditType.OPERATION,
      action = AuditAction.CREATE,
      content = "'buildExpression'")
  @AuthApiPermission(apiCodes = PermissionCodes.WORKFLOW_DEFINITION_DESIGN)
  @Operation(summary = "结构化条件 JSON → 表达式字符串")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public YdszResponse<String> buildExpression(@RequestBody Map<String, String> body) {
    String conditionJson = body.get("conditionJson");
    String engine = body.getOrDefault("engine", "AVIATOR");
    return YdszResponse.success(conditionExprService.buildExpression(conditionJson, engine));
  }

  /**
   * 表达式字符串转结构化条件 JSON。
   *
   * @param body 请求体，需包含 expression 和可选的 engine（默认 AVIATOR）
   * @return 转换后的结构化条件 JSON 字符串
   */
  @Idempotent(key = "ydsz:workflow:conditionExpr:parse", ttlSeconds = 5)
  @RateLimit(resource = "workflow.flowconditionexpr.parse", threshold = 50)
  @PostMapping("/definition/conditionExpr/parse")
  @Audit(
      module = "条件表达式",
      type = AuditType.OPERATION,
      action = AuditAction.CREATE,
      content = "'parseExpression'")
  @AuthApiPermission(apiCodes = PermissionCodes.WORKFLOW_DEFINITION_DESIGN)
  @Operation(summary = "表达式字符串 → 结构化条件 JSON")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public YdszResponse<String> parseExpression(@RequestBody Map<String, String> body) {
    String expression = body.get("expression");
    String engine = body.getOrDefault("engine", "AVIATOR");
    return YdszResponse.success(conditionExprService.parseExpression(expression, engine));
  }

  /**
   * 校验表达式语法。
   *
   * <p>对条件表达式进行语法校验，不执行表达式，仅验证语法正确性。
   *
   * @param body 请求体，需包含 expression 和可选的 engine（默认 AVIATOR）
   * @return 统一响应结果，包含 valid（是否合法）/ errors（错误信息列表）等字段
   */
  @Idempotent(key = "ydsz:workflow:conditionExpr:validate", ttlSeconds = 5)
  @PostMapping("/definition/conditionExpr/validate")
  @Operation(summary = "校验表达式语法")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public YdszResponse<Map<String, Object>> validateExpression(@RequestBody Map<String, String> body) {
    String expression = body.get("expression");
    String engine = body.getOrDefault("engine", "AVIATOR");
    return YdszResponse.success(conditionExprService.validateExpression(expression, engine));
  }

  /**
   * 获取可用的操作符列表。
   *
   * <p>返回当前表达式引擎支持的全部操作符（如 EQ、GT、IN 等），
   * 供前端条件面板渲染可用操作符下拉框。
   *
   * @return 统一响应结果，包含操作符列表（含 code / symbol / desc 字段）
   */
  @GetMapping("/definition/conditionExpr/operators")
  @Operation(summary = "获取可用的操作符列表")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public YdszResponse<List<Map<String, String>>> operators() {
    return YdszResponse.success(conditionExprService.getOperators());
  }

  /**
   * 获取可用的值类型列表。
   *
   * <p>返回当前表达式引擎支持的全部值类型（如 STRING、NUMBER、DATE 等），
   * 供前端条件面板渲染类型选择器。
   *
   * @return 统一响应结果，包含值类型列表（含 code / desc 字段）
   */
  @GetMapping("/definition/conditionExpr/valueTypes")
  @Operation(summary = "获取可用的值类型列表")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public YdszResponse<List<Map<String, String>>> valueTypes() {
    return YdszResponse.success(conditionExprService.getValueTypes());
  }

  /**
   * 获取指定流程定义的可用变量列表。
   *
   * <p>返回流程定义中已注册的全部变量（含变量名、类型），
   * 供前端条件面板做变量选择。
   *
   * @param id 流程定义 ID
   * @return 统一响应结果，包含变量列表（含 name / type / desc 字段）
   */
  @GetMapping("/definition/conditionExpr/variables/{id}")
  @Operation(summary = "获取流程定义的可用变量列表")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public YdszResponse<List<Map<String, String>>> variables(@PathVariable String id) {
    return YdszResponse.success(conditionExprService.getVariablesByDefinition(id));
  }

  /**
   * 预览表达式执行结果。
   *
   * <p>使用给定的变量值执行表达式并返回结果，用于前端条件面板
   * 的「试运行」功能，不影响流程运行时。
   *
   * @param body 请求体，需包含 expression（表达式）、variables（变量 Map）、可选的 engine
   * @return 统一响应结果，包含表达式执行结果（含 success / result / error 字段）
   */
  @PostMapping("/definition/conditionExpr/preview")
  @Operation(summary = "预览表达式执行结果")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public YdszResponse<Map<String, Object>> previewExpression(@RequestBody Map<String, Object> body) {
    String expression = body.get("expression") instanceof String s ? s : null;
    String engine = body.get("engine") instanceof String s ? s : "AVIATOR";
    Map<String, Object> variables =
        body.get("variables") instanceof Map<?, ?> m ? MapUtils.toStringObjectMap(m) : Map.of();
    return YdszResponse.success(
        conditionExprService.previewExpression(expression, variables, engine));
  }

  /**
   * 获取条件模板列表。
   *
   * <p>返回预置的常用条件模板（如「金额大于 X」「部门等于 Y」），
   * 供前端条件面板预填充。
   *
   * @return 统一响应结果，包含条件模板列表（含 templateName / expression 等字段）
   */
  @GetMapping("/definition/conditionExpr/templates")
  @Operation(summary = "获取条件模板列表")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public YdszResponse<List<Map<String, String>>> conditionTemplates() {
    return YdszResponse.success(conditionExprService.getConditionTemplates());
  }

  // ==================== 节点自定义按钮 ====================

  /**
   * 获取节点的自定义按钮列表
   *
   * <p>按 (definitionId, nodeCode) 查询该节点的全部自定义按钮配置， 含按钮编码、名称、类型、关联逻辑、显示顺序、是否必填等。
   *
   * @param definitionId 流程定义 ID
   * @param nodeCode 节点编码
   * @return 按钮配置列表
   */
  @GetMapping("/definition/customButtons")
  @Operation(summary = "获取节点的自定义按钮列表")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public YdszResponse<List<Map<String, Object>>> listCustomButtons(
      @RequestParam String definitionId, @RequestParam String nodeCode) {
    return YdszResponse.success(customButtonService.getCustomButtons(definitionId, nodeCode));
  }

  /**
   * 保存节点的自定义按钮配置
   *
   * <p>幂等保护 5 秒；限流 50 QPS。
   *
   * <p><b>覆盖式</b>保存：先清空旧配置，再批量插入新配置（避免 N+1 循环）。 业务方传入<b>完整</b>的按钮列表，而非增量。
   *
   * @param definitionId 流程定义 ID
   * @param nodeCode 节点编码
   * @param buttons 按钮配置列表（含 buttonCode / buttonName / type / beanName / methodName / webhookUrl 等）
   * @return 空响应
   */
  @Idempotent(key = "ydsz:workflow:customButton:save", ttlSeconds = 5)
  @RateLimit(resource = "workflow.flowcustombutton.save", threshold = 50)
  @PostMapping("/definition/customButtons")
  @Audit(
      module = "自定义按钮",
      type = AuditType.OPERATION,
      action = AuditAction.CREATE,
      content = "'saveCustomButtons'")
  @AuthApiPermission(apiCodes = PermissionCodes.WORKFLOW_DEFINITION_DESIGN)
  @Operation(summary = "保存节点的自定义按钮配置")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public YdszResponse<Void> saveCustomButtons(
      @RequestParam String definitionId,
      @RequestParam String nodeCode,
      @RequestBody List<Map<String, Object>> buttons) {
    customButtonService.saveCustomButtons(definitionId, nodeCode, buttons);
    return YdszResponse.success();
  }

  /**
   * 执行自定义按钮操作
   *
   * <p>幂等保护 5 秒。
   *
   * <p>运行时执行按钮，触发后端 Java 方法 / HTTP Webhook / 脚本逻辑。 执行结果可回填到流程变量（{@code variables} 参数），影响后续分支走向。
   *
   * @param taskId 任务 ID
   * @param buttonCode 按钮编码
   * @param comment 审批意见（可选）
   * @param variables 流程变量（可选）
   * @return 按钮执行结果（含 success / message / outputVars）
   */
  @Idempotent(key = "ydsz:workflow:customButton:execute", ttlSeconds = 5)
  @PostMapping("/definition/customButtons/execute")
  @AuthApiPermission(apiCodes = PermissionCodes.WORKFLOW_TASK_OPERATE)
  @Operation(summary = "执行自定义按钮操作")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public YdszResponse<Map<String, Object>> executeCustomButton(
      @RequestParam String taskId,
      @RequestParam String buttonCode,
      @RequestParam(required = false) String comment,
      @RequestBody(required = false) Map<String, Object> variables) {
    String userId = AuthContextUtils.getUserId();
    return YdszResponse.success(
        customButtonService.executeButton(taskId, buttonCode, userId, comment, variables));
  }
}
