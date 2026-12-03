package com.njydsz.literule.web.controller;

import java.util.List;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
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
import com.njydsz.common.core.response.YdszResponse;
import com.njydsz.common.exception.custom.BusinessException;
import com.njydsz.common.safe.idempotent.annotation.Idempotent;
import com.njydsz.common.safe.ratelimit.annotation.RateLimit;
import com.njydsz.literule.domain.dto.RuleDependencyAddDTO;
import com.njydsz.literule.domain.vo.RuleDependencyVO;
import com.njydsz.literule.domain.vo.StringVO;
import com.njydsz.literule.server.spi.RuleDependencyProvider;

/**
 * 规则依赖 Controller
 *
 * <p>业务背景：复杂业务场景下规则之间存在依赖关系（如规则 A 触发后才能执行规则 B）， 通过显式声明依赖关系，规则引擎可在禁用规则时自动级联禁用下游规则，避免误判。
 *
 * <p>核心能力：
 *
 * <ul>
 *   <li>添加/删除规则依赖
 *   <li>查询正向依赖（依赖了哪些规则）与反向依赖（被哪些规则依赖）
 *   <li>级联禁用影响分析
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
@Validated
@Tag(name = "规则依赖", description = "规则间依赖关系管理与级联禁用分析")
@AuthApiPermission(apiCodes = "rule:dependency:list")
public class RuleDependencyController {

  /** 规则依赖服务（SPI，由 project 模块提供实现，可选依赖） */
  private final RuleDependencyProvider ruleDependencyProvider;

  /**
   * 手写构造器（替代 @RequiredArgsConstructor），将 RuleDependencyProvider 改为 ObjectProvider 注入 + null 保护，
   * 避免因缺少 RuleDependencyProvider Bean 导致启动失败。
   *
   * @param ruleDependencyProviderProvider SPI 提供者（可选）
   */
  public RuleDependencyController(
      ObjectProvider<RuleDependencyProvider> ruleDependencyProviderProvider) {
    this.ruleDependencyProvider = ruleDependencyProviderProvider.getIfAvailable();
  }

  /**
   * 校验 SPI 提供者是否可用，null 时抛出业务异常。
   */
  private RuleDependencyProvider requireProvider() {
    if (ruleDependencyProvider == null) {
      throw BusinessException.builder()
          .key("literule.rule.dependency.provider.not.implemented")
          .build();
    }
    return ruleDependencyProvider;
  }

  /**
   * 添加规则依赖
   *
   * <p>声明一条规则间的依赖关系，下游规则依赖上游规则的执行结果，
   * 禁用上游规则时可根据 cascadeOnDisable 自动级联禁用下游规则。
   *
   * @param ruleCode 当前规则编码（依赖方）
   * @param dto 依赖关系请求数据，包含被依赖规则编码、依赖类型、级联禁用开关与描述
   * @param operator 操作人用户名
   * @return 添加后的依赖关系信息
   */
  @Idempotent(key = "ruleAdmin:addDependency", ttlSeconds = 5, message = "请勿重复提交")
  @Audit(
      module = "规则管理",
      type = AuditType.OPERATION,
      action = AuditAction.CREATE,
      content = "'addDependency'")
  @RateLimit(resource = "literule.rule_dependency.addDependency", threshold = 50)
  @Operation(summary = "添加规则依赖")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @PostMapping("/{ruleCode}/dependencies")
  @AuthApiPermission(apiCodes = "rule:dependency:add")
  public YdszResponse<RuleDependencyVO> addDependency(
      @PathVariable String ruleCode,
      @Valid @RequestBody RuleDependencyAddDTO dto,
      @RequestHeader(value = "X-Operator", defaultValue = "SYSTEM") String operator) {
    String dependsOn = dto.getDependsOnRuleCode();
    String depType = dto.getDependencyType() == null ? "EXECUTE" : dto.getDependencyType();
    Boolean cascade = dto.getIsCascadeOnDisable() == null ? false : dto.getIsCascadeOnDisable();
    String description = dto.getDescription();
    return YdszResponse.success(
        requireProvider().add(
            ruleCode, dependsOn, depType, cascade, description, operator));
  }

  /**
   * 删除规则依赖
   *
   * <p>解除一条已声明的规则依赖关系。删除后上游规则被禁用时不再级联影响下游。
   *
   * @param ruleCode 当前规则编码（依赖方）
   * @param dependsOnRuleCode 被依赖规则编码
   * @return 无返回内容
   */
  @Idempotent(key = "ruleAdmin:removeDependency", ttlSeconds = 5, message = "请勿重复提交")
  @Audit(
      module = "规则管理",
      type = AuditType.OPERATION,
      action = AuditAction.DELETE,
      content = "'removeDependency'")
  @RateLimit(resource = "literule.rule_dependency.removeDependency", threshold = 50)
  @Operation(summary = "删除规则依赖")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @DeleteMapping("/{ruleCode}/dependencies/{dependsOnRuleCode}")
  @AuthApiPermission(apiCodes = "rule:dependency:delete")
  public YdszResponse<Void> removeDependency(
      @PathVariable String ruleCode, @PathVariable String dependsOnRuleCode) {
    requireProvider().remove(ruleCode, dependsOnRuleCode);
    return YdszResponse.success();
  }

  /**
   * 查询规则的依赖（正向：依赖了哪些规则）
   *
   * @param ruleCode 规则唯一编码
   * @return 正向依赖列表
   */
  @Operation(summary = "查询规则正向依赖")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @GetMapping("/{ruleCode}/dependencies")
  public YdszResponse<List<RuleDependencyVO>> listDependencies(@PathVariable String ruleCode) {
    return YdszResponse.success(requireProvider().listDependencies(ruleCode));
  }

  /**
   * 查询被依赖（反向：被哪些规则依赖）
   *
   * @param ruleCode 规则唯一编码
   * @return 反向依赖列表
   */
  @Operation(summary = "查询规则反向依赖")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @GetMapping("/{ruleCode}/dependents")
  public YdszResponse<List<RuleDependencyVO>> listDependents(@PathVariable String ruleCode) {
    return YdszResponse.success(requireProvider().listDependents(ruleCode));
  }

  /**
   * 查询级联禁用影响（disable ruleCode 时，需要级联禁用的规则列表）
   *
   * <p>分析禁用指定规则后，根据已声明的级联依赖关系，递归计算受影响的下游规则集合。
   *
   * @param ruleCode 规则唯一编码
   * @return 需要级联禁用的规则编码列表
   */
  @Operation(summary = "查询级联禁用影响")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @GetMapping("/{ruleCode}/cascading-disable")
  public YdszResponse<List<StringVO>> cascadingDisable(@PathVariable String ruleCode) {
    return YdszResponse.success(
        requireProvider().cascadingDisable(ruleCode).stream().map(StringVO::new).toList());
  }
}
