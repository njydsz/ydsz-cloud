package com.njydsz.literule.web.controller;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.annotation.Resource;
import jakarta.validation.Valid;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.njydsz.common.audit.annotation.Audit;
import com.njydsz.common.audit.enums.AuditAction;
import com.njydsz.common.audit.enums.AuditType;
import com.njydsz.common.auth.annotation.AuthApiPermission;
import com.njydsz.common.auth.constant.PermissionCodes;
import com.njydsz.common.base.api.ApiVersion;
import com.njydsz.common.core.code.YdszResultCode;
import com.njydsz.common.core.response.YdszResponse;
import com.njydsz.common.safe.idempotent.annotation.Idempotent;
import com.njydsz.common.safe.ratelimit.annotation.RateLimit;
import com.njydsz.common.web.support.ControllerFallbackSupport;
import com.njydsz.literule.domain.vo.InstallResultVO;
import com.njydsz.literule.domain.vo.PackDiffVO;
import com.njydsz.literule.domain.vo.PackUpdateInfoVO;
import com.njydsz.literule.domain.vo.RulePackVO;
import com.njydsz.literule.server.benchmark.RuleStressTestService;
import com.njydsz.literule.server.converter.LiteruleWebConverter;
import com.njydsz.literule.server.spi.RulePackProvider;
import com.njydsz.literule.server.spi.RulePackProvider.InstallResult;

/**
 * 规则集市场 Controller
 *
 * <p>业务背景：规则集（Pack）是将一组相关规则打包发布的单元，支持版本管理、 一键安装、版本对比、回滚等能力。规则集市场提供官方/社区规则集的浏览、
 * 搜索、安装、评分等能力，类似应用市场。同时集成规则压测工具，用于规则 变更前的性能回归验证。
 *
 * <p>核心能力：
 *
 * <ul>
 *   <li>规则集市场：列表、搜索、版本管理、安装、回滚、差异对比
 *   <li>规则集管理：发布、删除、标记官方、评分
 *   <li>规则压测：线程池并发 Dry-run，统计 QPS、P50/P95/P99、错误率
 *   <li>知识包更新提醒：检查已安装包的版本更新并批量升级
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
@Tag(name = "规则集市场", description = "规则集发布、安装、版本管理与压测")
@AuthApiPermission(apiCodes = PermissionCodes.LITERULE_RULE_VIEW)
public class RulePackController {
  /** 集合初始容量 */
  private static final int COLLECTION_CAPACITY = 16;

  /** 规则包服务（SPI，由 project 模块提供实现） */
  private final RulePackProvider rulePackProvider;

  /** 规则压测服务（P2-9）：可选注入，未装配时为 null */
  private final ObjectProvider<RuleStressTestService> ruleStressTestServiceProvider;

  /** Controller 降级与参数解析支持 */
  private final ControllerFallbackSupport fallbackSupport;

  /** Web 层转换器（Spring 单例注入） */
  @Resource
  private LiteruleWebConverter literuleWebConverter;

  /**
   * 手写构造器：将 RulePackProvider 第一个参数改为 ObjectProvider + null 保护，
   * 避免启动时因找不到该 Bean 而崩溃。
   *
   * @param rulePackProviderProvider 规则包服务提供者（可选）
   * @param ruleStressTestServiceProvider 规则压测服务提供者（可选）
   * @param fallbackSupport Controller 降级与参数解析支持
   */
  public RulePackController(
      ObjectProvider<RulePackProvider> rulePackProviderProvider,
      ObjectProvider<RuleStressTestService> ruleStressTestServiceProvider,
      ControllerFallbackSupport fallbackSupport) {
    this.rulePackProvider = rulePackProviderProvider.getIfAvailable();
    this.ruleStressTestServiceProvider = ruleStressTestServiceProvider;
    this.fallbackSupport = fallbackSupport;
  }

  /**
   * 列出全部规则集（市场首页）
   *
   * <p>查询所有已发布的规则集，按发布时间倒序排列。
   *
   * @return 规则集列表（按发布时间倒序）
   */
  @GetMapping("/packs")
  @Operation(summary = "查询规则集列表", description = "分页/全量返回已发布的规则集（知识包）")
  public YdszResponse<List<RulePackVO>> listPacks() {
    return YdszResponse.success(
        rulePackProvider.listAll().stream().map(literuleWebConverter::entityToVO).toList());
  }

  /**
   * 搜索规则集
   *
   * <p>按关键词对规则集名称与描述进行模糊匹配搜索。
   *
   * @param keyword 搜索关键词（支持名称/描述模糊匹配）
   * @return 匹配的规则集列表
   */
  @GetMapping("/packs/search")
  @Operation(summary = "搜索规则集", description = "按关键字搜索规则集名称与描述")
  public YdszResponse<List<RulePackVO>> searchPacks(
      @RequestParam(value = "keyword", required = false) String keyword) {
    return YdszResponse.success(
        rulePackProvider.search(keyword).stream()
            .map(literuleWebConverter::entityToVO)
            .toList());
  }

  /**
   * 查询规则集最新版本
   *
   * @param packCode 规则集唯一编码
   * @return 最新版本规则集信息
   */
  @GetMapping("/packs/{packCode}/latest")
  @Operation(summary = "查询规则集最新版本", description = "返回指定规则集的最新发布版本")
  public YdszResponse<RulePackVO> getLatestPack(@PathVariable String packCode) {
    return YdszResponse.success(
        literuleWebConverter.entityToVO(rulePackProvider.getLatest(packCode)));
  }

  /**
   * 查询规则集的所有版本
   *
   * @param packCode 规则集唯一编码
   * @return 版本列表（按版本号倒序）
   */
  @GetMapping("/packs/{packCode}/versions")
  @Operation(summary = "查询规则集版本列表", description = "返回指定规则集的全部历史版本")
  public YdszResponse<List<RulePackVO>> listPackVersions(@PathVariable String packCode) {
    return YdszResponse.success(
        rulePackProvider.listVersions(packCode).stream()
            .map(literuleWebConverter::entityToVO)
            .toList());
  }

  /**
   * 查询规则集指定版本（含规则定义快照，P2-8）
   *
   * @param packCode 规则集唯一编码
   * @param version 版本号字符串
   * @return 指定版本的规则集信息
   */
  @GetMapping("/packs/{packCode}/versions/{version}")
  @Operation(summary = "查询指定版本", description = "按版本号返回规则集的特定版本详情")
  public YdszResponse<RulePackVO> getPackVersion(
      @PathVariable String packCode, @PathVariable String version) {
    return YdszResponse.success(
        literuleWebConverter.entityToVO(rulePackProvider.getVersion(packCode, version)));
  }

  /**
   * 知识包版本回滚（P2-8）：将该版本固化的规则定义整体恢复到在线规则表
   *
   * <p>将历史版本的规则定义固化为在线规则。差异规则将以版本覆盖方式安装，覆盖已有规则定义。
   *
   * @param packCode 规则集唯一编码
   * @param version 回滚目标版本号
   * @param operator 操作人用户名
   * @return 回滚安装结果
   */
  @AuthApiPermission(apiCodes = PermissionCodes.LITERULE_RULE_EDIT)
  @Audit(
      module = "规则管理",
      type = AuditType.OPERATION,
      action = AuditAction.CREATE,
      content = "'rollbackPack'")
  @RateLimit(resource = "literule.rule_pack.rollbackPack", threshold = 50)
  @PostMapping("/packs/{packCode}/rollback")
  @Operation(summary = "回滚规则集版本", description = "将已安装规则集回滚到指定历史版本")
  public YdszResponse<InstallResultVO> rollbackPack(
      @PathVariable String packCode,
      @RequestParam(value = "version") String version,
      @RequestHeader(value = "X-Operator", defaultValue = "SYSTEM") String operator) {
    return YdszResponse.success(
        literuleWebConverter.entityToVO(
            rulePackProvider.rollback(packCode, version, operator)));
  }

  /**
   * 知识包版本差异对比（P2-8）：对比两个版本规则编码与内容差异
   *
   * <p>对比同一规则集的两个版本，识别新增、删除、修改的规则。
   *
   * @param packCode 规则集唯一编码
   * @param fromVersion 基准版本号
   * @param toVersion 目标版本号
   * @return 版本差异信息
   */
  @GetMapping("/packs/{packCode}/diff")
  @Operation(summary = "规则集版本差异对比", description = "对比两个版本之间的规则内容差异")
  public YdszResponse<PackDiffVO> diffPack(
      @PathVariable String packCode,
      @RequestParam(value = "from") String fromVersion,
      @RequestParam(value = "to") String toVersion) {
    return YdszResponse.success(
        literuleWebConverter.entityToVO(
            rulePackProvider.diff(packCode, fromVersion, toVersion)));
  }

  /**
   * 发布规则集到市场
   *
   * <p>将规则集正式发布到规则市场，发布后其他租户可浏览和安装。
   *
   * @param pack 待发布的规则集信息
   * @param operator 操作人用户名
   * @return 发布后的规则集信息
   */
  @Idempotent(key = "ruleAdmin:publishPack", ttlSeconds = 5, message = "请勿重复提交")
  @AuthApiPermission(apiCodes = PermissionCodes.LITERULE_RULE_EDIT)
  @Audit(
      module = "规则管理",
      type = AuditType.OPERATION,
      action = AuditAction.CREATE,
      content = "'publishPack'")
  @RateLimit(resource = "literule.rule_pack.publishPack", threshold = 50)
  @PostMapping("/packs")
  @Operation(summary = "发布规则集", description = "创建并发布新的规则集版本")
  public YdszResponse<RulePackVO> publishPack(
      @Valid @RequestBody RulePackVO pack,
      @RequestHeader(value = "X-Operator", defaultValue = "SYSTEM") String operator) {
    return YdszResponse.success(
        literuleWebConverter.entityToVO(rulePackProvider.publish(pack, operator)));
  }

  /**
   * 安装规则集（一键导入）
   *
   * <p>将规则集版本包含的规则定义批量安装到当前租户。已按版本安装过的规则将跳过。
   *
   * @param packCode 规则集唯一编码
   * @param version 指定版本号（为空则安装最新版本）
   * @param operator 操作人用户名
   * @return 安装结果（含成功/失败计数）
   */
  @AuthApiPermission(apiCodes = PermissionCodes.LITERULE_RULE_EDIT)
  @Audit(
      module = "规则管理",
      type = AuditType.OPERATION,
      action = AuditAction.CREATE,
      content = "'installPack'")
  @RateLimit(resource = "literule.rule_pack.installPack", threshold = 50)
  @PostMapping("/packs/{packCode}/install")
  @Operation(summary = "安装规则集", description = "从市场安装指定规则集到当前租户")
  public YdszResponse<InstallResultVO> installPack(
      @PathVariable String packCode,
      @RequestParam(value = "version", required = false) String version,
      @RequestHeader(value = "X-Operator", defaultValue = "SYSTEM") String operator) {
    return YdszResponse.success(
        literuleWebConverter.entityToVO(
            rulePackProvider.install(packCode, version, operator)));
  }

  /**
   * 删除规则集
   *
   * <p>从规则市场中删除规则集，但不影响已安装的规则实例。
   *
   * @param id 规则集唯一标识
   * @return 无返回内容
   */
  @Idempotent(key = "ruleAdmin:deletePack", ttlSeconds = 5, message = "请勿重复提交")
  @AuthApiPermission(apiCodes = PermissionCodes.LITERULE_RULE_EDIT)
  @Audit(
      module = "规则管理",
      type = AuditType.OPERATION,
      action = AuditAction.DELETE,
      content = "'deletePack'")
  @RateLimit(resource = "literule.rule_pack.deletePack", threshold = 50)
  @DeleteMapping("/packs/{id}")
  @Operation(summary = "删除规则集", description = "删除指定规则集（逻辑删除）")
  public YdszResponse<Void> deletePack(@PathVariable String id) {
    rulePackProvider.delete(id);
    return YdszResponse.success();
  }

  /**
   * 标记为官方
   *
   * <p>将规则集标记为官方认证或取消官方标识。官方规则集在市场中有特殊标识。
   *
   * @param id 规则集唯一标识
   * @param official 是否官方（true/false）
   * @return 无返回内容
   */
  @Idempotent(key = "ruleAdmin:markOfficialPack", ttlSeconds = 5, message = "请勿重复提交")
  @AuthApiPermission(apiCodes = PermissionCodes.LITERULE_RULE_EDIT)
  @Audit(
      module = "规则管理",
      type = AuditType.OPERATION,
      action = AuditAction.UPDATE,
      content = "'markOfficialPack'")
  @RateLimit(resource = "literule.rule_pack.markOfficialPack", threshold = 50)
  @PutMapping("/packs/{id}/official")
  @Operation(summary = "标记官方规则集", description = "将规则集标记为官方推荐版本")
  public YdszResponse<Void> markOfficialPack(
      @PathVariable String id,
      @RequestParam(value = "official", defaultValue = "true") boolean official) {
    rulePackProvider.markOfficial(id, official);
    return YdszResponse.success();
  }

  /**
   * 评分（0-5）
   *
   * <p>用户对规则集进行评分。多次评分取最新值。
   *
   * @param id 规则集唯一标识
   * @param rating 评分值（0.0-5.0）
   * @return 无返回内容
   */
  @Idempotent(key = "ruleAdmin:ratePack", ttlSeconds = 5, message = "请勿重复提交")
  @AuthApiPermission(apiCodes = PermissionCodes.LITERULE_RULE_EDIT)
  @Audit(
      module = "规则管理",
      type = AuditType.OPERATION,
      action = AuditAction.UPDATE,
      content = "'ratePack'")
  @RateLimit(resource = "literule.rule_pack.ratePack", threshold = 50)
  @PutMapping("/packs/{id}/rate")
  @Operation(summary = "规则集评分", description = "对规则集进行星级评分")
  public YdszResponse<Void> ratePack(
      @PathVariable String id, @RequestParam(value = "rating") double rating) {
    rulePackProvider.rate(id, rating);
    return YdszResponse.success();
  }

  /**
   * 规则压测
   *
   * <p>使用线程池并发执行 Dry-run，统计 QPS、P50/P95/P99 耗时、错误率等指标， 用于规则变更前的性能回归验证与容量评估。
   *
   * <p>请求体示例：
   *
   * <pre>
   * POST /rules/stress-test
   * {
   *   "ruleCode": null,
   *   "factsList": [{"budgetUsedRatio":0.95}, {"budgetUsedRatio":0.5}],
   *   "threads": 10,
   *   "iterations": 1000,
   *   "warmupIterations": 100
   * }
   * </pre>
   *
   * @param request 压测请求
   * @return 压测结果（含 QPS、分位数耗时、错误率、直方图）
   */
  @AuthApiPermission(apiCodes = PermissionCodes.LITERULE_RULE_EDIT)
  @Audit(
      module = "规则管理",
      type = AuditType.OPERATION,
      action = AuditAction.CREATE,
      content = "'stressTest'")
  @RateLimit(resource = "literule.rule_pack.stressTest", threshold = 50)
  @PostMapping("/stress-test")
  @Operation(summary = "规则压测", description = "使用线程池并发执行 Dry-run，统计 QPS、P50/P95/P99 耗时、错误率")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public YdszResponse<RuleStressTestService.StressTestResult> stressTest(
      @RequestBody Map<String, Object> request) {
    RuleStressTestService svc = ruleStressTestServiceProvider.getIfAvailable();
    if (svc == null) {
      return YdszResponse.error(YdszResultCode.FORBIDDEN, "Rule stress test service is not enabled");
    }
    String ruleCode = (String) request.get("ruleCode");
    if (ruleCode != null && ruleCode.isBlank()) {
      ruleCode = null;
    }
    List<Map<String, Object>> factsList = new ArrayList<>(COLLECTION_CAPACITY);
    Object rawList = request.get("factsList");
    if (rawList instanceof List<?> list) {
      for (Object item : list) {
        if (item instanceof Map<?, ?> rawMap) {
          Map<String, Object> facts = new HashMap<>(COLLECTION_CAPACITY);
          rawMap.forEach((k, v) -> facts.put(String.valueOf(k), v));
          factsList.add(facts);
        }
      }
    }
    int threads = toInt(request.get("threads"), 10);
    int iterations = toInt(request.get("iterations"), 1000);
    int warmupIterations = toInt(request.get("warmupIterations"), 100);
    if (factsList == null || factsList.isEmpty()) {
      return YdszResponse.error(YdszResultCode.VALIDATION_FAILED, "factsList must not be empty");
    }
    return YdszResponse.success(
        svc.run(ruleCode, factsList, threads, iterations, warmupIterations));
  }

  /**
   * 安全转换为 int
   *
   * <p>将 Object 安全转为 int。null 或非数字时返回默认值，避免 NumberFormatException。
   *
   * @param v 待转换值
   * @param defaultValue 默认值
   * @return int 值
   */
  private int toInt(Object v, int defaultValue) {
    if (v == null) {
      return defaultValue;
    }
    if (v instanceof Number n) {
      return n.intValue();
    }
    // 预期行为：数值解析失败时降级返回默认值，非异常场景
    return fallbackSupport.parseInt(v.toString(), defaultValue);
  }

  /**
   * 检查已安装知识包的版本更新
   *
   * <p>查询当前租户已安装的知识包列表，对比每个包的已安装版本与市场最新版本， 返回有更新可用的包列表。
   *
   * @return 更新检查结果列表
   */
  @GetMapping("/packs/update-check")
  @Operation(summary = "知识包更新检查", description = "对比已安装知识包与市场最新版本，返回有更新的包列表")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public YdszResponse<List<PackUpdateInfoVO>> checkPackUpdates() {
    return YdszResponse.success(
        rulePackProvider.checkPackUpdates().stream()
            .map(literuleWebConverter::entityToVO)
            .toList());
  }

  /**
   * 批量更新知识包到最新版本
   *
   * @param packCodes 待更新的规则集编码列表
   * @param operator 操作人用户名
   * @return 每个包的更新结果
   */
  @AuthApiPermission(apiCodes = PermissionCodes.LITERULE_RULE_EDIT)
  @Audit(
      module = "规则管理",
      type = AuditType.OPERATION,
      action = AuditAction.CREATE,
      content = "'batchUpdatePacks'")
  @RateLimit(resource = "literule.rule_pack.batchUpdatePacks", threshold = 50)
  @PostMapping("/packs/batch-update")
  @Operation(summary = "批量更新知识包", description = "将指定知识包列表更新到最新版本")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public YdszResponse<List<InstallResultVO>> batchUpdatePacks(
      @RequestBody List<String> packCodes,
      @RequestHeader(value = "X-Operator", defaultValue = "SYSTEM") String operator) {
    if (packCodes == null || packCodes.isEmpty()) {
      return YdszResponse.success(List.of());
    }
    List<InstallResult> results = new ArrayList<>(COLLECTION_CAPACITY);
    for (String packCode : packCodes) {
      // 单条异常降级为跳过本条
      fallbackSupport.runQuietly(
          () -> results.add(rulePackProvider.install(packCode, null, operator)),
          "[RuleAdmin] 批量更新知识包失败: packCode=" + packCode);
    }
    return YdszResponse.success(
        results.stream().map(literuleWebConverter::entityToVO).toList());
  }
}
