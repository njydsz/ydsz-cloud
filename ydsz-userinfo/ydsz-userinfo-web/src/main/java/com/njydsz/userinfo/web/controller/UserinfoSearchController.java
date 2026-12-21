package com.njydsz.userinfo.web.controller;

import java.util.Arrays;
import java.util.List;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.njydsz.common.audit.annotation.Audit;
import com.njydsz.common.audit.enums.AuditAction;
import com.njydsz.common.auth.annotation.AuthApiPermission;
import com.njydsz.common.auth.constant.AuthHeaderConstants;
import com.njydsz.common.auth.constant.PermissionCodes;
import com.njydsz.common.base.api.ApiVersion;
import com.njydsz.common.core.context.TenantContextHolder;
import com.njydsz.common.core.response.YdszResponse;
import com.njydsz.common.locales.util.I18n;
import com.njydsz.common.search.api.SearchRequest;
import com.njydsz.common.search.api.SearchResponse;
import com.njydsz.common.search.service.UnifiedSearchService;
import com.njydsz.userinfo.domain.dto.UserSearchQuery;

/**
 * 用户搜索 Controller
 *
 * <p>基于统一搜索服务（{@link UnifiedSearchService}）， 提供用户维度的全文检索能力，支持权限感知与多租户隔离。
 *
 * <p><b>接口路径：</b>{@code /api/userinfo/search}
 *
 * <p><b>核心能力：</b>
 *
 * <ul>
 *   <li>{@code GET /} — 用户全文检索（高亮 + 模糊匹配 + 权限过滤）
 *   <li>{@code Post /rebuild} — 重建/失效用户搜索索引（运维用）
 * </ul>
 *
 * <p><b>权限模型：</b>
 *
 * <ul>
 *   <li>仅拥有 {@link PermissionCodes#USERINFO_SEARCH} 权限码的角色可调用
 *   <li>非管理员用户的搜索结果会被 {@code UnifiedSearchService} 按部门 / 数据范围过滤
 *   <li>跨租户搜索由 {@code X-Tenant-Id} 头自动隔离
 * </ul>
 *
 * <p><b>与全局搜索的区别：</b>{@code GlobalSearchController} 跨所有实体类型搜索， 本 Controller 仅搜索用户类型（{@code
 * types=["user"]}），性能更优、排序更贴合用户搜索场景。
 *
 * <p><b>安全特性：</b>
 *
 * <ul>
 *   <li>启用 {@link AuthApiPermission} 接口级鉴权（细粒度权限码）
 *   <li>启用 {@link Audit} 审计日志（搜索行为合规追溯）
 *   <li>索引重建接口仅运维可调用，建议通过单独角色限制
 * </ul>
 *
 * @author ydsz-team
 * @since 26.10.01
 * @see com.njydsz.system.web.controller.GlobalSearchController 全局搜索（跨实体）
 * @see UnifiedSearchService 统一搜索服务
 */
@Slf4j
@ApiVersion("26.10.01")
@RestController
@RequestMapping("/userinfo/search")
@RequiredArgsConstructor
@Tag(name = "用户搜索", description = "用户全文搜索")
@Validated
public class UserinfoSearchController {

  /** 用户部门 ID 请求头 */
  private static final String USER_DEPT_HEADER = "X-User-Dept";

  /** 用户管理员标记请求头 */
  private static final String USER_ADMIN_HEADER = "X-User-Admin";

  private final UnifiedSearchService unifiedSearchService;

  /**
   * 搜索用户
   *
   * <p>业务流程：参数装配 → {@link SearchRequest} 构建 → {@link UnifiedSearchService#search} 并发执行 所有匹配的 {@code
   * SearchProvider} → 聚合结果 → 权限过滤后返回。
   *
   * <p>默认开启<b>高亮</b>和<b>模糊匹配</b>，可显著提升搜索体验。
   *
   * <p>所有搜索操作记入审计日志（{@link Audit}），便于合规追溯。
   *
   * <p>仅搜索 {@code types=["user"]} 类型；如需跨类型搜索请使用 {@code GlobalSearchController}。
   *
   * @param query 搜索查询参数（keyword / page / pageSize）
   * @param request HTTP 请求（从中读取用户上下文请求头：X-User-Id / X-Tenant-Id / X-User-Roles / X-User-Dept / X-User-Admin）
   * @return 搜索响应（含分页结果、高亮片段、聚合信息等）
   */
  @GetMapping
  @Operation(summary = "搜索用户")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @Audit(action = AuditAction.QUERY, module = "USERINFO", content = "搜索用户")
  @AuthApiPermission(apiCodes = PermissionCodes.USERINFO_SEARCH)
  public YdszResponse<SearchResponse> search(
      @Valid UserSearchQuery query, HttpServletRequest request) {

    SearchRequest requestBody =
        SearchRequest.builder()
            .keyword(query.getKeyword())
            .types(List.of("user"))
            .page(query.getPage())
            .pageSize(query.getPageSize())
            .userId(request.getHeader(AuthHeaderConstants.X_USER_ID))
            .tenantId(TenantContextHolder.getTenantId())
            .roles(parseRolesHeader(request.getHeader(AuthHeaderConstants.X_USER_ROLES)))
            .deptId(request.getHeader(USER_DEPT_HEADER))
            .isAdmin("true".equalsIgnoreCase(request.getHeader(USER_ADMIN_HEADER)))
            .isHighlight(true)
            .isFuzzy(true)
            .build();

    return YdszResponse.success(unifiedSearchService.search(requestBody));
  }

  /**
   * 解析角色列表请求头（逗号分隔）。
   *
   * @param rolesHeader 角色头值（可为 null）
   * @return 角色列表；无角色时返回空列表
   */
  private static List<String> parseRolesHeader(String rolesHeader) {
    if (rolesHeader == null || rolesHeader.isBlank()) {
      return List.of();
    }
    return Arrays.asList(rolesHeader.split(","));
  }

  /**
   * 重建用户索引（运维端点）
   *
   * <p>清空搜索缓存并触发索引重建（具体重建由 {@link UnifiedSearchService} 异步调度）。
   *
   * <p><b>使用场景：</b>
   *
   * <ul>
   *   <li>用户基础数据批量导入后
   *   <li>ES 索引出现数据漂移需要重建时
   *   <li>搜索服务重启后
   * </ul>
   *
   * <p>该接口建议通过独立运维角色调用，避免被普通用户误触。
   *
   * @param userId 触发重建的用户 ID（来自请求头 {@code X-User-Id}，记入审计日志）
   * @return 成功响应（无业务数据）
   */
  @PostMapping("/rebuild")
  @AuthApiPermission(apiCodes = PermissionCodes.USERINFO_SEARCH)
  @Operation(summary = "重建用户索引")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @Audit(action = AuditAction.UPDATE, module = "USERINFO", content = "重建用户搜索索引")
  public YdszResponse<Void> rebuildIndex(
      @RequestHeader(value = AuthHeaderConstants.X_USER_ID, required = false) String userId) {

    unifiedSearchService.clearCache();
    log.info(I18n.message("userinfo.UserinfoSearch.索引缓存已清除.userId=", new Object[]{userId}));
    return YdszResponse.success();
  }
}
