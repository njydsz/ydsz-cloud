package com.njydsz.literule.web.controller;

import java.util.List;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.annotation.Resource;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.njydsz.common.audit.annotation.Audit;
import com.njydsz.common.audit.enums.AuditAction;
import com.njydsz.common.audit.enums.AuditType;
import com.njydsz.common.auth.annotation.AuthApiPermission;
import com.njydsz.common.base.api.ApiVersion;
import com.njydsz.common.core.response.YdszResponse;
import com.njydsz.common.safe.idempotent.annotation.Idempotent;
import com.njydsz.common.safe.ratelimit.annotation.RateLimit;
import com.njydsz.literule.domain.vo.RuleDefinitionVO;
import com.njydsz.literule.domain.vo.RuleTemplateVO;
import com.njydsz.literule.server.converter.LiteruleWebConverter;
import com.njydsz.literule.server.spi.RuleTemplateProvider;

/**
 * 规则模板市场 Controller
 *
 * <p>业务背景：规则引擎内置一套可复用的规则模板市场，按类别/行业组织， 业务人员可一键导入模板为规则定义，避免从零开始编写规则。
 *
 * <p>核心能力：
 *
 * <ul>
 *   <li>查询全部规则模板
 *   <li>按类别/行业筛选模板
 *   <li>一键导入模板为规则定义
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
@Tag(name = "规则模板市场", description = "规则模板查询与一键导入")
@AuthApiPermission(apiCodes = "rule:template:list")
public class RuleTemplateController {

  /** 规则模板服务（SPI，由 project 模块提供实现） */
  private final RuleTemplateProvider ruleTemplateProvider;

  /** Web 层转换器（Spring 单例注入） */
  @Resource
  private LiteruleWebConverter literuleWebConverter;

  /**
   * 查询全部规则模板
   *
   * <p>返回规则市场中所有可用的规则模板列表，供前端模板浏览页展示。
   *
   * @return 模板列表
   */
  @Operation(summary = "查询全部规则模板")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @GetMapping("/templates")
  public YdszResponse<List<RuleTemplateVO>> listTemplates() {
    return YdszResponse.success(ruleTemplateProvider.listAll());
  }

  /**
   * 按类别查询规则模板
   *
   * @param category 模板类别
   * @return 模板列表
   */
  @Operation(summary = "按类别查询规则模板")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @GetMapping("/templates/category/{category}")
  public YdszResponse<List<RuleTemplateVO>> listTemplatesByCategory(@PathVariable String category) {
    return YdszResponse.success(ruleTemplateProvider.listByCategory(category));
  }

  /**
   * 按行业查询规则模板
   *
   * <p>按行业维度（如金融、零售）筛选模板，便于行业用户快速定位适用模板。
   *
   * @param industry 行业编码
   * @return 模板列表
   */
  @Operation(summary = "按行业查询规则模板")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @GetMapping("/templates/industry/{industry}")
  public YdszResponse<List<RuleTemplateVO>> listTemplatesByIndustry(@PathVariable String industry) {
    return YdszResponse.success(ruleTemplateProvider.listByIndustry(industry));
  }

  /**
   * 一键导入模板为规则定义
   *
   * <p>从规则市场中选取模板，一键生成为规则定义。生成的规则状态为 DRAFT，可由运营进一步调整后发布。
   *
   * @param templateCode 模板编码
   * @param operator 操作人（从 Header 获取）
   * @return 保存后的规则定义
   */
  @Idempotent(key = "ruleAdmin:importTemplate", ttlSeconds = 5, message = "请勿重复提交")
  @Audit(
      module = "规则管理",
      type = AuditType.OPERATION,
      action = AuditAction.CREATE,
      content = "'importTemplate'")
  @RateLimit(resource = "literule.rule_template.importTemplate", threshold = 50)
  @Operation(summary = "一键导入模板为规则定义")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @PostMapping("/templates/{templateCode}/import")
  @AuthApiPermission(apiCodes = "rule:template:add")
  public YdszResponse<RuleDefinitionVO> importTemplate(
      @PathVariable String templateCode,
      @RequestHeader(value = "X-Operator", defaultValue = "SYSTEM") String operator) {
    return YdszResponse.success(
        literuleWebConverter.entityToVO(
            ruleTemplateProvider.importTemplate(templateCode, operator)));
  }
}
