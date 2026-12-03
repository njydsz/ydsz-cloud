package com.njydsz.literule.web.controller;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.annotation.Resource;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.njydsz.common.audit.annotation.Audit;
import com.njydsz.common.audit.enums.AuditAction;
import com.njydsz.common.audit.enums.AuditType;
import com.njydsz.common.auth.annotation.AuthApiPermission;
import com.njydsz.common.base.api.ApiVersion;
import com.njydsz.common.core.response.YdszResponse;
import com.njydsz.common.safe.idempotent.annotation.Idempotent;
import com.njydsz.common.safe.ratelimit.annotation.RateLimit;
import com.njydsz.literule.domain.expression.ExpressionFunctionDef;
import com.njydsz.literule.domain.vo.ExpressionFunctionDefVO;
import com.njydsz.literule.domain.vo.ExpressionPreviewResultVO;
import com.njydsz.literule.domain.vo.RuleChainGraphVO;
import com.njydsz.literule.domain.vo.RuleResultVO;
import com.njydsz.literule.domain.vo.StringVO;
import com.njydsz.literule.server.converter.LiteruleWebConverter;
import com.njydsz.literule.server.expression.ExpressionValidationService;
import com.njydsz.literule.server.orchestrator.RuleChainGraph;
import com.njydsz.literule.server.orchestrator.RuleGraphValidator;
import com.njydsz.literule.server.spi.GraphExecutionProvider;
import com.njydsz.literule.server.spi.RuleChainGraphProvider;

/**
 * 规则链画布 Controller
 *
 * <p>业务背景：规则链画布是规则编排的可视化载体，运营人员通过拖拽节点和连线 组织规则执行顺序与依赖关系。画布保存为 JSON
 * 结构（nodes/edges/viewport/metadata）， 引擎执行时按画布拓扑转换为可执行规则链。
 *
 * <p>核心能力：
 *
 * <ul>
 *   <li>画布 CRUD（含结构校验、版本递增）
 *   <li>画布 Dry-run 仿真（按画布执行评估）
 *   <li>失效引用检测（引用了已删除/禁用的规则）
 *   <li>表达式求值预览（编辑器实时预览）
 *   <li>表达式函数市场（CodeMirror 自动补全）
 * </ul>
 *
 * <p>从 {@link RuleAdminController} 拆分而来，与原文件共享基路径 {@code /ruleEngine/rules}，所有端点 URL 保持不变。
 *
 * @author ydsz-team
 * @since 26.10.01
 */
@ApiVersion("26.10.01")
@Slf4j
@RestController
@RequestMapping("/literule/rules")
@RequiredArgsConstructor
@Validated
@Tag(name = "规则链画布", description = "规则链画布编辑、校验、Dry-run 与表达式函数市场")
@AuthApiPermission(apiCodes = "rule:graph:list")
public class RuleGraphController {
  /** 集合初始容量 */
  private static final int COLLECTION_CAPACITY = 16;


  /** 规则链图服务（SPI，由 project 模块提供实现） */
  private final RuleChainGraphProvider ruleChainGraphProvider;

  /** 图执行服务（SPI，由 project 模块提供实现） */
  private final GraphExecutionProvider graphExecutionProvider;

  /** 表达式校验服务 */
  private final ExpressionValidationService expressionValidationService;

  /** Web 层转换器（Spring 单例注入） */
  @Resource
  private LiteruleWebConverter literuleWebConverter;

  /**
   * 查询规则的画布
   *
   * <p>P0-1：返回 RuleChainGraph JSON 内容（含 nodes/edges/viewport/metadata）。 不存在时返回 200 +
   * null，前端按空画布初始化。
   *
   * @param ruleCode 规则编码
   * @return 画布对象
   */
  @Operation(summary = "查询规则的画布")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @GetMapping("/{ruleCode}/graph")
  public YdszResponse<RuleChainGraphVO> getChainGraph(@PathVariable String ruleCode) {
    return YdszResponse.success(
        literuleWebConverter.entityToVO(ruleChainGraphProvider.getByRuleCode(ruleCode)));
  }

  /**
   * 保存或更新画布
   *
   * <p>保存前先用 {@link RuleGraphValidator} 校验画布结构，存在 ERROR 级问题则拒绝保存。 校验通过后自动递增画布版本号。
   *
   * @param ruleCode 规则编码
   * @param graph 画布
   * @param operator 操作人
   * @return 保存后的画布
   */
  @Idempotent(key = "ruleAdmin:saveChainGraph", ttlSeconds = 5, message = "请勿重复提交")
  @Audit(
      module = "规则管理",
      type = AuditType.OPERATION,
      action = AuditAction.CREATE,
      content = "'postmapping'")
  @RateLimit(resource = "literule.rule_graph.saveChainGraph", threshold = 50)
  @Operation(summary = "保存或更新画布")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @PostMapping("/{ruleCode}/graph")
  @AuthApiPermission(apiCodes = "rule:graph:add")
  public YdszResponse<Map<String, Object>> saveChainGraph(
      @PathVariable String ruleCode,
      @Valid @RequestBody RuleChainGraph graph,
      @RequestHeader(value = "X-Operator", defaultValue = "SYSTEM") String operator) {
    // 1. 结构校验
    List<RuleGraphValidator.GraphValidationIssue> issues = RuleGraphValidator.validate(graph);
    if (!RuleGraphValidator.isValid(issues)) {
      return YdszResponse.success(
          Map.of("valid", false, "issues", issues, "message", "画布结构不合法，请先修复错误"));
    }
    // 2. 保存
    RuleChainGraph saved = ruleChainGraphProvider.save(ruleCode, graph, operator);
    Map<String, Object> result = new LinkedHashMap<>(COLLECTION_CAPACITY);
    result.put("valid", true);
    result.put("issues", issues);
    result.put("graph", saved);
    return YdszResponse.success(result);
  }

  /**
   * 删除画布
   *
   * @param ruleCode 规则编码（关联规则链画布的唯一标识）
   * @return 操作成功返回空结果
   */
  @Idempotent(key = "ruleAdmin:deleteChainGraph", ttlSeconds = 5, message = "请勿重复提交")
  @Audit(
      module = "规则管理",
      type = AuditType.OPERATION,
      action = AuditAction.DELETE,
      content = "'deleteChainGraph'")
  @RateLimit(resource = "literule.rule_graph.deleteChainGraph", threshold = 50)
  @Operation(summary = "删除画布")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @DeleteMapping("/{ruleCode}/graph")
  @AuthApiPermission(apiCodes = "rule:graph:delete")
  public YdszResponse<Void> deleteChainGraph(@PathVariable String ruleCode) {
    ruleChainGraphProvider.delete(ruleCode);
    return YdszResponse.success();
  }

  /**
   * 校验画布结构（不保存）
   *
   * <p>供前端"实时校验"按钮调用，返回 ERROR/WARN 两级问题。
   *
   * @param graph 规则链画布数据（包含节点和边的完整结构）
   * @return 校验问题列表（ERROR/WARN 两级），为空表示校验通过
   */
  @Audit(
      module = "规则管理",
      type = AuditType.OPERATION,
      action = AuditAction.CREATE,
      content = "'validateChainGraph'")
  @RateLimit(resource = "literule.rule_graph.validateChainGraph", threshold = 50)
  @Operation(summary = "校验画布结构")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @PostMapping("/{ruleCode}/graph/validate")
  @AuthApiPermission(apiCodes = "rule:graph:add")
  public YdszResponse<List<RuleGraphValidator.GraphValidationIssue>> validateChainGraph(
      @Valid @RequestBody RuleChainGraph graph) {
    return YdszResponse.success(RuleGraphValidator.validate(graph));
  }

  /**
   * 表达式求值预览（P2-8）
   *
   * <p>给定表达式与样例事实数据，返回求值结果，供前端表达式编辑器实时预览。
   *
   * @param expression 表达式
   * @param facts 样例事实数据
   * @return 求值结果（含 value / type / error）
   */
  @Audit(
      module = "规则管理",
      type = AuditType.OPERATION,
      action = AuditAction.CREATE,
      content = "'previewExpression'")
  @RateLimit(resource = "literule.rule_graph.previewExpression", threshold = 50)
  @Operation(summary = "表达式求值预览")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @PostMapping("/expression-preview")
  @AuthApiPermission(apiCodes = "rule:graph:add")
  public YdszResponse<ExpressionPreviewResultVO> previewExpression(
      @RequestParam String expression, @RequestBody Map<String, Object> facts) {
    return YdszResponse.success(
        literuleWebConverter.entityToVO(
            expressionValidationService.previewEvaluate(expression, facts)));
  }

  /**
   * 画布 Dry-run 仿真（P0-1 执行闭环）
   *
   * <p>将画布转换为可执行规则链后执行 Dry-run 评估，返回已触发的规则结果。 画布不存在时返回空列表；画布校验失败返回 400。
   *
   * @param ruleCode 规则编码（画布关联 key）
   * @param facts 事实数据
   * @return 评估结果列表
   */
  @Idempotent(key = "ruleAdmin:dryRunGraph", ttlSeconds = 5, message = "请勿重复提交")
  @Audit(
      module = "规则管理",
      type = AuditType.OPERATION,
      action = AuditAction.CREATE,
      content = "'dryRunGraph'")
  @RateLimit(resource = "literule.rule_graph.dryRunGraph", threshold = 50)
  @Operation(summary = "画布Dry-run仿真")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @PostMapping("/{ruleCode}/graph/dry-run")
  @AuthApiPermission(apiCodes = "rule:graph:add")
  public YdszResponse<List<RuleResultVO>> dryRunGraph(
      @PathVariable String ruleCode, @RequestBody Map<String, Object> facts) {
    List<RuleResultVO> results = graphExecutionProvider.dryRunGraph(ruleCode, facts);
    return YdszResponse.success(
        results.stream().map(literuleWebConverter::entityToVO).toList());
  }

  /**
   * 检查画布中失效的规则引用（P0-1 执行闭环）
   *
   * <p>返回画布中引用了但已不存在或已禁用的规则编码列表， 供前端在保存画布时提示用户修复失效节点。
   *
   * @param ruleCode 规则编码
   * @return 失效规则编码列表
   */
  @Operation(summary = "检查画布失效规则引用")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @GetMapping("/{ruleCode}/graph/invalid-refs")
  public YdszResponse<List<StringVO>> invalidGraphRefs(@PathVariable String ruleCode) {
    return YdszResponse.success(
        graphExecutionProvider.collectInvalidReferences(ruleCode).stream()
            .map(StringVO::new)
            .toList());
  }

  /**
   * 获取已注册表达式函数列表
   *
   * <p>P1-7 函数市场：前端 CodeMirror 编辑器拉取此接口，渲染自动补全 + 悬浮文档。 当前默认返回 18
   * 个内置函数（string/math/convert/datetime/logic/type 六类）。
   *
   * @param engine 引擎类型（liteexpr/all），默认 all
   * @return 函数定义列表
   */
  @Operation(summary = "获取已注册表达式函数列表")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @GetMapping("/expression-functions")
  public YdszResponse<List<ExpressionFunctionDefVO>> expressionFunctions(
      @RequestParam(value = "engine", defaultValue = "all") String engine) {
    List<ExpressionFunctionDef> all = ExpressionFunctionDef.defaults();
    List<ExpressionFunctionDef> filtered =
        all.stream()
            .filter(
                f ->
                    "all".equalsIgnoreCase(engine)
                        || engine.equalsIgnoreCase(f.getSupportedEngines()))
            .toList();
    return YdszResponse.success(
        filtered.stream().map(literuleWebConverter::entityToVO).toList());
  }
}
