package com.njydsz.literule.web.controller;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.njydsz.common.audit.annotation.Audit;
import com.njydsz.common.audit.enums.AuditAction;
import com.njydsz.common.audit.enums.AuditType;
import com.njydsz.common.auth.annotation.AuthApiPermission;
import com.njydsz.common.base.api.ApiVersion;
import com.njydsz.common.core.code.YdszResultCode;
import com.njydsz.common.core.response.YdszResponse;
import com.njydsz.common.safe.idempotent.annotation.Idempotent;
import com.njydsz.common.safe.ratelimit.annotation.RateLimit;
import com.njydsz.common.web.support.ControllerFallbackSupport;
import com.njydsz.literule.domain.dto.RuleBatchCategoryDTO;
import com.njydsz.literule.domain.dto.RuleBatchPriorityDTO;
import com.njydsz.literule.domain.dto.RuleBatchToggleDTO;
import com.njydsz.literule.domain.dto.RuleDefinitionDTO;
import com.njydsz.literule.domain.enums.LiteruleExceptionCode;
import com.njydsz.literule.domain.enums.RuleStatus;
import com.njydsz.literule.server.config.RuleAdminService;
import com.njydsz.literule.server.spi.RuleChainGraphProvider;

/**
 * 规则批量操作 Controller
 *
 * <p>业务背景：规则列表页支持 checkbox 多选后批量操作，包括批量启停、 批量调整优先级、批量调整分类。同时承载规则软删除接口，删除时将状态置为 ARCHIVED
 * 并保留版本历史，同步清理画布。
 *
 * <p>核心能力：
 *
 * <ul>
 *   <li>规则软删除（status=ARCHIVED + enabled=false + 清理画布）
 *   <li>批量启停（启用时校验 status=PUBLISHED）
 *   <li>批量调整优先级（钳制 0-100 范围）
 *   <li>批量调整分类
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
@Tag(name = "规则批量操作", description = "规则批量启停、优先级调整、分类调整与软删除")
public class RuleBatchController {
  /** 集合初始容量 */
  private static final int COLLECTION_CAPACITY = 16;


  /** 规则管理服务 */
  private final RuleAdminService ruleAdminService;

  /** 规则链图服务（SPI，由 project 模块提供实现） */
  private final RuleChainGraphProvider ruleChainGraphProvider;

  /** Controller 降级与参数解析支持 */
  private final ControllerFallbackSupport fallbackSupport;

  /**
   * 删除规则（软删除：将状态置为 ARCHIVED，保留版本历史）
   *
   * <p>P0-4 关键修复：补全前端规则引擎页"删除"按钮对应的后端接口。 软删除策略：status=ARCHIVED + enabled=false，保留 ydsz_rule_def 原行；
   * 同步清理 ydsz_rule_chain_graph 画布。
   *
   * @param ruleCode 规则编码
   * @param operator 操作人
   * @return 操作结果
   */
  @Idempotent(key = "ruleAdmin:deleteRule", ttlSeconds = 5, message = "请勿重复提交")
  @Audit(
      module = "规则管理",
      type = AuditType.OPERATION,
      action = AuditAction.DELETE,
      content = "'deleteRule'")
  @RateLimit(resource = "literule.rule_batch.deleteRule", threshold = 50)
  @Operation(summary = "删除规则（软删除）", description = "将规则状态置为 ARCHIVED 并禁用，保留版本历史，同步清理画布")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @ApiResponse(responseCode = "200", description = "成功")
  @DeleteMapping("/{ruleCode}")
  @AuthApiPermission(apiCodes = "execution:rule:delete")
  public YdszResponse<Void> deleteRule(
      @PathVariable String ruleCode,
      @RequestHeader(value = "X-Operator", defaultValue = "SYSTEM") String operator) {
    RuleDefinitionDTO def = ruleAdminService.getByCode(ruleCode);
    if (def == null) {
      return YdszResponse.error(LiteruleExceptionCode.RULE_NOT_FOUND, "Rule not found: " + ruleCode);
    }
    RuleStatus current = parseStatusSafely(def.getStatus());
    if (current == null) {
      return YdszResponse.error(
          LiteruleExceptionCode.RULE_STATUS_INVALID, "Rule status is invalid: " + def.getStatus());
    }
    if (!current.canTransitionTo(RuleStatus.ARCHIVED)) {
      return YdszResponse.error(
          LiteruleExceptionCode.RULE_STATUS_INVALID,
          "Current status " + current.getI18nKey() + " does not allow delete, only DRAFT/REVIEW/PUBLISHED/DISABLED can be deleted");
    }
    def.setStatus(RuleStatus.ARCHIVED.name());
    def.setEnabled(false);
    ruleAdminService.save(def, operator, "[删除] 软删除规则 status=ARCHIVED");
    // 同步删除画布
    ruleChainGraphProvider.delete(ruleCode);
    log.info("[LiteRule] 规则已删除: ruleCode={}, operator={}", ruleCode, operator);
    return YdszResponse.success();
  }

  /**
   * 安全解析规则状态，无效值返回 null 而非伪装成 PUBLISHED
   *
   * <p>解析失败时返回 null，由调用方决定如何处理（抛出明确业务异常）。
   *
   * @param status 状态字符串
   * @return {@link RuleStatus}；无法解析时返回 null
   */
  private RuleStatus parseStatusSafely(String status) {
    return fallbackSupport.orNull(
        () -> RuleStatus.valueOf(status), "规则状态解析失败, status=" + status);
  }

  /**
   * 批量启停规则
   *
   * <p>P0-5 关键修复：列表加 checkbox 后批量操作接口。 启用时同时校验 status=PUBLISHED，未发布的规则不能启用。
   *
   * @param dto 批量启停请求参数（包含规则编码列表和启停状态）
   * @param operator 操作人
   * @return 成功与失败明细
   */
  @Idempotent(key = "ruleAdmin:batchToggle", ttlSeconds = 5, message = "请勿重复提交")
  @Audit(
      module = "规则管理",
      type = AuditType.OPERATION,
      action = AuditAction.CREATE,
      content = "'postmapping'")
  @RateLimit(resource = "literule.rule_batch.batchToggle", threshold = 50)
  @Operation(summary = "批量启停规则", description = "对多条规则执行启用或停用操作，启用时校验规则状态必须为 PUBLISHED")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @ApiResponse(responseCode = "200", description = "成功")
  @PostMapping("/batch-toggle")
  @AuthApiPermission(apiCodes = "execution:rule:toggle")
  public YdszResponse<Map<String, Object>> batchToggle(
      @Valid @RequestBody RuleBatchToggleDTO dto,
      @RequestHeader(value = "X-Operator", defaultValue = "SYSTEM") String operator) {
    List<String> ruleCodes = dto.getRuleCodes();
    Boolean enabled = dto.getIsEnabled();
    // @NotEmpty + @NotNull 已校验非空，移除手动校验
    int success = 0;
    List<String> failed = new ArrayList<>(COLLECTION_CAPACITY);
    for (String code : ruleCodes) {
      // 单条异常降级为跳过本条（不把异常消息写回响应）
      String failure =
          fallbackSupport.orDefault(
              () -> toggleOne(code, enabled, operator),
              () -> code,
              "[LiteRule] 批量启停操作异常, code=" + code);
      if (failure == null) {
        success++;
      } else {
        failed.add(failure);
      }
    }
    Map<String, Object> result = new LinkedHashMap<>(COLLECTION_CAPACITY);
    result.put("success", success);
    result.put("failed", failed);
    return YdszResponse.success(result);
  }

  /**
   * 单条规则启停，返回失败明细；成功返回 null。
   *
   * @param code 规则编码
   * @param enabled 是否启用
   * @param operator 操作人
   * @return 失败明细；成功返回 null
   */
  private String toggleOne(String code, Boolean enabled, String operator) {
    RuleDefinitionDTO def = ruleAdminService.getByCode(code);
    if (def == null) {
      return code + ": 不存在";
    }
    if (Boolean.TRUE.equals(enabled) && !"PUBLISHED".equals(def.getStatus())) {
      return code + ": 未发布的规则不能启用";
    }
    def.setEnabled(enabled);
    ruleAdminService.save(def, operator, "[批量] " + (enabled ? "启用" : "停用"));
    return null;
  }

  /**
   * 批量调整规则优先级
   *
   * @param dto 批量调整优先级请求参数（包含规则编码列表和优先级偏移量）
   * @param operator 操作人
   * @return 成功与失败明细
   */
  @Idempotent(key = "ruleAdmin:batchPriority", ttlSeconds = 5, message = "请勿重复提交")
  @Audit(
      module = "规则管理",
      type = AuditType.OPERATION,
      action = AuditAction.CREATE,
      content = "'postmapping'")
  @RateLimit(resource = "literule.rule_batch.batchPriority", threshold = 50)
  @Operation(summary = "批量调整规则优先级", description = "对多条规则按偏移量调整优先级，结果钳制在 0-100 范围内")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @ApiResponse(responseCode = "200", description = "成功")
  @PostMapping("/batch-priority")
  public YdszResponse<Map<String, Object>> batchPriority(
      @Valid @RequestBody RuleBatchPriorityDTO dto,
      @RequestHeader(value = "X-Operator", defaultValue = "SYSTEM") String operator) {
    List<String> ruleCodes = dto.getRuleCodes();
    Integer delta = dto.getDelta();
    // @NotEmpty + @NotNull 已校验非空；delta==0 需保留手动校验（JSR-303 无原生非零约束）
    if (delta == 0) {
      return YdszResponse.error(YdszResultCode.VALIDATION_FAILED, "delta must not be 0");
    }
    int success = 0;
    List<String> failed = new ArrayList<>(COLLECTION_CAPACITY);
    for (String code : ruleCodes) {
      // 单条异常降级为跳过本条（不把异常消息写回响应）
      String failure =
          fallbackSupport.orDefault(
              () -> adjustPriorityOne(code, delta, operator),
              () -> code,
              "[LiteRule] 批量优先级调整操作异常, code=" + code);
      if (failure == null) {
        success++;
      } else {
        failed.add(failure);
      }
    }
    Map<String, Object> result = new LinkedHashMap<>(COLLECTION_CAPACITY);
    result.put("success", success);
    result.put("failed", failed);
    return YdszResponse.success(result);
  }

  /**
   * 单条规则优先级调整，返回失败明细；成功返回 null。
   *
   * @param code 规则编码
   * @param delta 优先级偏移量
   * @param operator 操作人
   * @return 失败明细；成功返回 null
   */
  private String adjustPriorityOne(String code, int delta, String operator) {
    RuleDefinitionDTO def = ruleAdminService.getByCode(code);
    if (def == null) {
      return code + ": 不存在";
    }
    int newPriority = def.getPriority() + delta;
    // 钳制 0-100 范围
    newPriority = Math.max(0, Math.min(100, newPriority));
    def.setPriority(newPriority);
    ruleAdminService.save(def, operator, "[批量] 优先级调整 " + (delta > 0 ? "+" : "") + delta);
    return null;
  }

  /**
   * 批量调整规则分类
   *
   * @param operator 操作人
   * @param dto 批量调整分类请求参数（包含规则编码列表和目标分类路径）
   * @return 成功与失败明细
   */
  @Idempotent(key = "ruleAdmin:batchCategory", ttlSeconds = 5, message = "请勿重复提交")
  @Audit(
      module = "规则管理",
      type = AuditType.OPERATION,
      action = AuditAction.CREATE,
      content = "'postmapping'")
  @RateLimit(resource = "literule.rule_batch.batchCategory", threshold = 50)
  @Operation(summary = "批量调整规则分类", description = "将多条规则批量移动到指定的分类路径下")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @ApiResponse(responseCode = "200", description = "成功")
  @PostMapping("/batch-category")
  public YdszResponse<Map<String, Object>> batchCategory(
      @Valid @RequestBody RuleBatchCategoryDTO dto,
      @RequestHeader(value = "X-Operator", defaultValue = "SYSTEM") String operator) {
    List<String> ruleCodes = dto.getRuleCodes();
    String category = dto.getCategory();
    // @NotEmpty + @NotBlank 已校验非空，移除手动校验
    int success = 0;
    List<String> failed = new ArrayList<>(COLLECTION_CAPACITY);
    for (String code : ruleCodes) {
      // 单条异常降级为跳过本条（不把异常消息写回响应）
      String failure =
          fallbackSupport.orDefault(
              () -> adjustCategoryOne(code, category, operator),
              () -> code,
              "[LiteRule] 批量分类调整操作异常, code=" + code);
      if (failure == null) {
        success++;
      } else {
        failed.add(failure);
      }
    }
    Map<String, Object> result = new LinkedHashMap<>(COLLECTION_CAPACITY);
    result.put("success", success);
    result.put("failed", failed);
    return YdszResponse.success(result);
  }

  /**
   * 单条规则分类调整，返回失败明细；成功返回 null。
   *
   * @param code 规则编码
   * @param category 目标分类路径
   * @param operator 操作人
   * @return 失败明细；成功返回 null
   */
  private String adjustCategoryOne(String code, String category, String operator) {
    RuleDefinitionDTO def = ruleAdminService.getByCode(code);
    if (def == null) {
      return code + ": 不存在";
    }
    def.setCategory(category);
    ruleAdminService.save(def, operator, "[批量] 分类调整为 " + category);
    return null;
  }
}
