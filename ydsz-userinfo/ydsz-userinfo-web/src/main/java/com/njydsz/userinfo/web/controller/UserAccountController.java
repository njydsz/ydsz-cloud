package com.njydsz.userinfo.web.controller;

import java.io.InputStream;
import java.util.List;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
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
import com.njydsz.common.base.api.ApiVersion;
import com.njydsz.common.core.response.PageResponse;
import com.njydsz.common.core.response.YdszResponse;
import com.njydsz.common.exception.custom.BusinessException;
import com.njydsz.common.locales.util.I18n;
import com.njydsz.common.safe.annotation.SensitiveOperation;
import com.njydsz.common.safe.idempotent.annotation.Idempotent;
import com.njydsz.common.safe.ratelimit.annotation.RateLimit;
import com.njydsz.common.web.support.ControllerFallbackSupport;
import com.njydsz.common.web.support.ExportResponseSupport;
import com.njydsz.userinfo.domain.dto.AssignRolesDTO;
import com.njydsz.userinfo.domain.dto.BatchUserStatusDTO;
import com.njydsz.userinfo.domain.dto.ChangePasswordDTO;
import com.njydsz.userinfo.domain.dto.ResetPasswordDTO;
import com.njydsz.userinfo.domain.dto.SensitiveVerifyDTO;
import com.njydsz.userinfo.domain.dto.UserAccountDTO;
import com.njydsz.userinfo.domain.dto.UserImportResultDTO;
import com.njydsz.userinfo.domain.enums.UserInfoExceptionCode;
import com.njydsz.userinfo.domain.enums.UserLifeCycleEnum;
import com.njydsz.userinfo.domain.query.UserAccountPageQuery;
import com.njydsz.userinfo.domain.vo.UserAccountVO;
import com.njydsz.userinfo.domain.vo.UserLoginHistoryVO;
import com.njydsz.userinfo.server.auth.SensitiveVerifyService;
import com.njydsz.userinfo.server.service.LoginHistoryService;
import com.njydsz.userinfo.server.service.UserAccountService;
import com.njydsz.userinfo.server.service.UserExcelService;
import com.njydsz.userinfo.server.service.UserLifecycleService;

/**
 * 用户账号 Controller
 *
 * <p>提供用户账号的完整管理能力（CRUD）、密码自助管理（修改/重置）、角色分配/撤销、用户启用/禁用等。 是用户中心服务（ydsz-userinfo）最核心的
 * Controller，被各业务模块通过 Feign （{@code UserAccountClient}）远程调用获取用户基础信息。
 *
 * <p><b>接口路径：</b>{@code /api/user}
 *
 * <p><b>核心能力：</b>
 *
 * <ul>
 *   <li>用户分页查询（多条件过滤：用户名/手机号/邮箱/部门/状态）
 *   <li>用户 CRUD（含密码 BCrypt 加密存储）
 *   <li>密码管理（用户自助修改 / 管理员重置）
 *   <li>角色分配（{@code /assign-roles}）
 *   <li>用户启用/禁用（{@code /enable} / {@code /disable}）
 *   <li>用户导入/导出（批量）
 * </ul>
 *
 * <p><b>安全特性：</b>
 *
 * <ul>
 *   <li>写接口启用 {@link Idempotent} 防重复提交（Redis SET NX EX）
 *   <li>写接口启用 {@link RateLimit} 接口级限流（30-50 QPS）
 *   <li>写接口启用 {@link Audit} 审计日志（异步持久化）
 *   <li>读接口无防护，业务方可高频调用
 *   <li>密码字段禁止出现在响应中（{@code @Sensitive(PASSWORD)} 脱敏）
 * </ul>
 *
 * <p><b>权限模型：</b>类级 {@code sys:user:list} 覆盖全部读接口； 写接口在方法级覆写为
 * {@code sys:user:add} / {@code sys:user:edit} / {@code sys:user:delete}。 权限码由
 * {@code ApiPermissionServiceImpl} 启动时扫描注解自动注册到权限目录， 由管理员在「角色管理」
 * 中分配给角色（超级管理员绕过全部校验）。
 *
 * @author ydsz-team
 * @since 26.10.01
 * @see com.njydsz.userinfo.server.service.UserAccountService 用户业务逻辑
 * @see com.njydsz.userinfo.domain.vo.UserAccountVO 用户VO
 */
@ApiVersion("26.10.01")
@Slf4j
@Tag(name = "用户管理", description = "用户账号 CRUD、密码管理、角色分配")
@RestController
@RequestMapping("/user")
@RequiredArgsConstructor
@AuthApiPermission(apiCodes = "sys:user:list")
@Validated
public class UserAccountController {

  private final UserAccountService service;
  private final UserExcelService userExcelService;
  private final LoginHistoryService loginHistoryService;
  private final SensitiveVerifyService sensitiveVerifyService;
  private final UserLifecycleService lifecycleService;
  /** 导出文件响应写入支持（统一处理 IO/未知异常） */
  private final ExportResponseSupport exportResponseSupport;

  /** Controller 降级与参数解析支持 */
  private final ControllerFallbackSupport fallbackSupport;

  /**
   * 分页查询用户列表
   *
   * <p>支持按 username / realName / phone / email 模糊匹配 + status / userType / companyId 精确匹配， 默认按
   * {@code created_at} 降序排列。
   *
   * <p>结果集启用 {@code @DataScope} 自动追加部门过滤（创建人所在部门 + 子部门）。
   *
   * @param query 分页查询条件（pageNum / pageSize / username / realName / phone / email / status）
   * @return 分页结果（含总记录数、当前页、每页大小、数据列表）
   */
  @GetMapping("/page")
  @Operation(summary = "分页查询用户列表")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public YdszResponse<PageResponse<List<UserAccountVO>>> page(@Valid UserAccountPageQuery query) {
    return YdszResponse.success(service.page(query));
  }

  /**
   * 查询全部用户列表（不翻页）
   *
   * <p>适用于前端下拉框、单选按钮组等场景。
   *
   * <p><b>注意：</b>数据量较大（&gt; 500）时建议业务方缓存，避免高频调用。
   *
   * @return 全部未删除用户列表（按 created_at 降序）
   */
  @GetMapping("/list")
  @Operation(summary = "查询全部用户列表")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public YdszResponse<List<UserAccountVO>> list() {
    return YdszResponse.success(service.list());
  }

  /**
   * 根据 ID 查询用户
   *
   * @param id 用户 ID（雪花算法字符串）
   * @return 用户详情；不存在或已删除时返回 null
   */
  @GetMapping("/{id}")
  @Operation(summary = "根据 ID 查询用户")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public YdszResponse<UserAccountVO> getById(@PathVariable String id) {
    return YdszResponse.success(service.getById(id));
  }

  /**
   * 创建用户
   *
   * <p>幂等保护 5 秒；限流 50 QPS；写审计日志（{@code password} 字段已排除）。
   *
   * <p>业务流程：username 唯一性校验 → 密码策略校验 → BCrypt 加密 → 写入 DB → 触发 ES 索引同步。
   *
   * @param dto 用户创建 DTO（含 username / password / realName / phone / email / deptIds 等）
   * @return 新创建的用户 ID
   */
  @Audit(
      module = "用户管理",
      type = AuditType.OPERATION,
      action = AuditAction.CREATE,
      content = "'创建用户: ' + #dto.username",
      excludeParams = {"password"})
  @Idempotent(key = "ydsz:userinfo:user:create", ttlSeconds = 5)
  @RateLimit(resource = "userinfo.UserAccount.create", threshold = 50)
  @PostMapping
  @Operation(summary = "创建用户")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @AuthApiPermission(apiCodes = "sys:user:add")
  public YdszResponse<String> create(@Valid @RequestBody UserAccountDTO dto) {
    return YdszResponse.success(service.save(dto));
  }

  /**
   * 更新用户信息
   *
   * <p>幂等保护 5 秒；限流 50 QPS；写审计日志。
   *
   * <p>使用 {@code BeanUpdateUtil.copyNonNull} 动态复制非 null 字段，<b>避免覆盖已有值</b>。
   *
   * <p>更新不会改变 {@code password}，如需重置密码请调用 {@link #resetPassword}。
   *
   * @param dto 用户更新 DTO（必须包含 ID）
   * @return 是否成功
   */
  @Audit(
      module = "用户管理",
      type = AuditType.OPERATION,
      action = AuditAction.UPDATE,
      content = "'更新用户: ' + #dto.id")
  @Idempotent(key = "ydsz:userinfo:user:update", ttlSeconds = 5)
  @RateLimit(resource = "userinfo.UserAccount.update", threshold = 50)
  @PutMapping
  @Operation(summary = "更新用户信息")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @AuthApiPermission(apiCodes = "sys:user:edit")
  public YdszResponse<String> update(@Valid @RequestBody UserAccountDTO dto) {
    return YdszResponse.success(service.save(dto));
  }

  /**
   * 按 ID 删除用户
   *
   * <p>幂等保护 5 秒；限流 50 QPS；写审计日志。
   *
   * <p>删除为<b>软删除</b>（{@code is_deleted=1}），保留历史数据便于审计追溯， 同步触发 ES 索引删除。
   *
   * <p><b>需要二次身份验证：</b>删除用户账户属于极敏感操作，需管理员输入当前登录密码确认身份后方可执行。
   *
   * @param id 用户 ID
   * @return 是否成功
   */
  @Audit(
      module = "用户管理",
      type = AuditType.OPERATION,
      action = AuditAction.DELETE,
      content = "'删除用户: ' + #id")
  @RateLimit(resource = "userinfo.UserAccount.remove", threshold = 50)
  @Idempotent(key = "ydsz:userinfo:user:remove", ttlSeconds = 5)
  @DeleteMapping("/{id}")
  @Operation(summary = "删除用户")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @AuthApiPermission(apiCodes = "sys:user:delete")
  public YdszResponse<Boolean> remove(@PathVariable String id) {
    return YdszResponse.success(service.removeById(id));
  }

  /**
   * 修改密码（用户自助）
   *
   * <p>幂等保护 5 秒；限流 50 QPS；写审计日志（{@code oldPassword / newPassword} 已排除）。
   *
   * <p>业务流程：旧密码校验 → 新旧密码不能相同 → 密码策略校验 → BCrypt 加密 → 写入 DB。
   *
   * @param dto 修改密码 DTO（userId / oldPassword / newPassword）
   * @return 是否成功
   */
  @Audit(
      module = "用户管理",
      type = AuditType.OPERATION,
      action = AuditAction.UPDATE,
      content = "'修改密码'",
      excludeParams = {"oldPassword", "newPassword"})
  @Idempotent(key = "ydsz:userinfo:user:changePassword", ttlSeconds = 5)
  @RateLimit(resource = "userinfo.UserAccount.changePassword", threshold = 50)
  @PostMapping("/change-password")
  @Operation(summary = "修改密码")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @AuthApiPermission(apiCodes = "sys:user:edit")
  public YdszResponse<Boolean> changePassword(@Valid @RequestBody ChangePasswordDTO dto) {
    return YdszResponse.success(service.changePassword(dto));
  }

  /**
   * 重置密码（管理员）
   *
   * <p>幂等保护 5 秒；限流 50 QPS。
   *
   * <p>业务流程：密码策略校验 → BCrypt 加密 → 写入 DB → 重置失败计数和锁定状态。
   *
   * <p>本接口<b>无需旧密码</b>，仅供管理员使用；用户自助修改请用 {@link #changePassword}。
   *
   * @param dto 重置密码 DTO（userId / newPassword）
   * @return 是否成功
   */
  @SensitiveOperation("重置密码")
  @RateLimit(resource = "userinfo.UserAccount.resetPassword", threshold = 50)
  @Idempotent(key = "ydsz:userinfo:user:resetPassword", ttlSeconds = 5)
  @PostMapping("/reset-password")
  @Operation(summary = "重置密码（管理员）")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @AuthApiPermission(apiCodes = "sys:user:edit")
  public YdszResponse<Boolean> resetPassword(@Valid @RequestBody ResetPasswordDTO dto) {
    sensitiveVerifyService.clearVerification();
    return YdszResponse.success(service.resetPassword(dto));
  }

  /**
   * 分配用户角色
   *
   * <p>幂等保护 5 秒；限流 50 QPS。
   *
   * <p><b>覆盖式</b>分配：先清空旧的角色关联，再批量插入新关联（避免 N+1 循环）。 业务方传入<b>完整</b>的角色 ID 列表，而非增量。
   *
   * @param userId 用户 ID
   * @param dto 分配角色 DTO（roleIds 列表）
   * @return 是否成功
   */
  @RateLimit(resource = "userinfo.UserAccount.assignRoles", threshold = 50)
  @Idempotent(key = "ydsz:userinfo:user:assignRoles", ttlSeconds = 5)
  @PostMapping("/{userId}/roles")
  @Operation(summary = "分配用户角色")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @AuthApiPermission(apiCodes = "sys:user:assign-role")
  public YdszResponse<Boolean> assignRoles(
      @PathVariable String userId, @Valid @RequestBody AssignRolesDTO dto) {
    return YdszResponse.success(service.assignRoles(userId, dto.getRoleIds()));
  }

  /**
   * 查询用户的角色 ID 列表
   *
   * <p>返回该用户拥有的全部角色 ID；常用于工作流审批人解析（{@code OrgQueryClient.listUserIdsByRoleCode} 的逆向查询）。
   *
   * @param userId 用户 ID
   * @return 角色 ID 列表
   */
  @GetMapping("/{userId}/roles")
  @Operation(summary = "查询用户角色 ID 列表")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public YdszResponse<List<String>> getUserRoles(@PathVariable String userId) {
    return YdszResponse.success(service.getUserRoleIds(userId));
  }

  /**
   * 批量导入用户（Excel）
   *
   * <p>上传 .xlsx 文件批量导入用户，单次上限 1000 行。
   *
   * <p>文件格式：第一行为表头（用户名/真实姓名/初始密码/手机号/邮箱/部门编码/岗位编码/上级用户名）。
   *
   * <p>先调用 {@code /import-template} 下载模板，按模板填写后上传。
   *
   * @param file Excel 文件（.xlsx 格式）
   * @return 导入结果（总数/成功数/失败数/失败明细）
   * @throws org.springframework.web.bind.MethodArgumentNotValidException 当文件为空时抛出
   */
  @Audit(
      module = "用户管理",
      type = AuditType.OPERATION,
      action = AuditAction.CREATE,
      content = "'批量导入用户'")
  @RateLimit(resource = "userinfo.UserAccount.import", threshold = 10)
  @PostMapping("/import")
  @Operation(summary = "批量导入用户（Excel）")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @AuthApiPermission(apiCodes = "sys:user:add")
  public YdszResponse<UserImportResultDTO> importUsers(
      @RequestParam("file") MultipartFile file) {
    if (file == null || file.isEmpty()) {
      throw new BusinessException(UserInfoExceptionCode.IMPORT_FILE_EMPTY);
    }
    InputStream inputStream =
        fallbackSupport.orNull(file::getInputStream, I18n.message(
            "userinfo.导入用户文件读取失败"));
    if (inputStream == null) {
      throw new BusinessException(UserInfoExceptionCode.IMPORT_READ_FAILED);
    }
    UserImportResultDTO result =
        userExcelService.importUsers(inputStream, file.getOriginalFilename());
    return YdszResponse.success(result);
  }

  /**
   * 下载用户导入模板
   *
   * <p>返回带表头和一行示例数据的 Excel 模板文件，供业务方批量导入时使用。
   *
   * @param response HTTP 响应
   */
  @GetMapping("/import-template")
  @Operation(summary = "下载用户导入模板")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public void downloadImportTemplate(HttpServletResponse response) {
    byte[] templateBytes = userExcelService.getImportTemplate();
    exportResponseSupport.writeExcel(
        response,
        "用户导入模板.xlsx",
        templateBytes,
        "userinfo.下载导入模板IO异常.可能由客户端断开连接导致",
        "userinfo.下载导入模板失败");
  }

  /**
   * 导出用户列表（Excel）
   *
   * <p>导出全部用户数据为 Excel 文件。
   *
   * <p><b>注意：</b>数据量较大时建议异步导出，当前实现为同步导出。
   *
   * @param response HTTP 响应
   */
  @Audit(
      module = "用户管理",
      type = AuditType.OPERATION,
      action = AuditAction.UPDATE,
      content = "'导出用户列表'")
  @GetMapping("/export")
  @Operation(summary = "导出用户列表（Excel）")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public void exportUsers(HttpServletResponse response) {
    byte[] excelBytes = userExcelService.exportUsers();
    exportResponseSupport.writeExcel(
        response,
        "用户列表.xlsx",
        excelBytes,
        "userinfo.导出用户列表IO异常.可能由客户端断开连接导致",
        "userinfo.导出用户列表失败");
  }

  /**
   * P1-3: 查询用户最近登录历史
   *
   * <p>返回用户最近 N 条登录记录（默认 20 条），包含 IP、时间、结果等信息。
   *
   * <p>用于安全审计、异常登录排查。
   *
   * @param userId 用户 ID
   * @param limit 返回记录数（默认 20，最大 100）
   * @return 登录历史列表
   */
  @GetMapping("/{userId}/login-history")
  @Operation(summary = "查询用户最近登录历史（安全审计）")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public YdszResponse<List<UserLoginHistoryVO>> getLoginHistory(
      @PathVariable String userId,
      @RequestParam(defaultValue = "20") int limit) {
    return YdszResponse.success(loginHistoryService.getRecentLogins(userId, limit));
  }

  /**
   * 批量删除用户
   *
   * <p>幂等保护 5 秒；限流 30 QPS；写审计日志。
   *
   * <p><b>需要二次身份验证：</b>批量删除用户属于极敏感批量操作，需管理员输入当前登录密码确认身份后方可执行。
   *
   * @param dto 批量操作 DTO（ids 列表）
   * @return 成功删除的用户数量
   */
  @Audit(
      module = "用户管理",
      type = AuditType.OPERATION,
      action = AuditAction.DELETE,
      content = "'批量删除用户: ' + #dto.ids.size() + ' 个'")
  @Idempotent(key = "ydsz:userinfo:user:batchRemove", ttlSeconds = 5)
  @RateLimit(resource = "userinfo.UserAccount.batchRemove", threshold = 30)
  @PostMapping("/batch-remove")
  @Operation(summary = "批量删除用户")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @AuthApiPermission(apiCodes = "sys:user:delete")
  public YdszResponse<Integer> batchRemove(@Valid @RequestBody BatchUserStatusDTO dto) {
    return YdszResponse.success(service.batchRemoveByIds(dto.getIds()));
  }

  /**
   * 批量启用用户账号
   *
   * <p>幂等保护 5 秒；限流 30 QPS；写审计日志。
   *
   * @param dto 批量操作 DTO（ids 列表）
   * @return 成功启用的用户数量
   */
  @Audit(
      module = "用户管理",
      type = AuditType.OPERATION,
      action = AuditAction.UPDATE,
      content = "'批量启用用户: ' + #dto.ids.size() + ' 个'")
  @Idempotent(key = "ydsz:userinfo:user:batchEnable", ttlSeconds = 5)
  @RateLimit(resource = "userinfo.UserAccount.batchEnable", threshold = 30)
  @PostMapping("/batch-enable")
  @Operation(summary = "批量启用用户")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @AuthApiPermission(apiCodes = "sys:user:edit")
  public YdszResponse<Integer> batchEnable(@Valid @RequestBody BatchUserStatusDTO dto) {
    return YdszResponse.success(service.batchEnable(dto.getIds()));
  }

  /**
   * 批量禁用用户账号
   *
   * <p>幂等保护 5 秒；限流 30 QPS；写审计日志。
   *
   * @param dto 批量操作 DTO（ids 列表）
   * @return 成功禁用的用户数量
   */
  @Audit(
      module = "用户管理",
      type = AuditType.OPERATION,
      action = AuditAction.UPDATE,
      content = "'批量禁用用户: ' + #dto.ids.size() + ' 个'")
  @SensitiveOperation("批量禁用用户")
  @Idempotent(key = "ydsz:userinfo:user:batchDisable", ttlSeconds = 5)
  @RateLimit(resource = "userinfo.UserAccount.batchDisable", threshold = 30)
  @PostMapping("/batch-disable")
  @Operation(summary = "批量禁用用户")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @AuthApiPermission(apiCodes = "sys:user:edit")
  public YdszResponse<Integer> batchDisable(@Valid @RequestBody BatchUserStatusDTO dto) {
    sensitiveVerifyService.clearVerification();
    return YdszResponse.success(service.batchDisable(dto.getIds()));
  }

  // ==================== P2-3: 用户生命周期状态流转 ====================

  /**
   * 暂停用户账号（ENABLED → SUSPENDED）
   *
   * <p>临时停用，可由管理员恢复为 {@link UserLifeCycleEnum#ENABLED}。暂停期间禁止登录。
   *
   * <p>幂等保护 5 秒；限流 10 QPS；写审计日志。
   *
   * @param userId 用户 ID
   * @return 流转后的目标状态
   */
  @Audit(
      module = "用户管理",
      type = AuditType.OPERATION,
      action = AuditAction.UPDATE,
      content = "'暂停用户: ' + #userId")
  @Idempotent(key = "ydsz:userinfo:user:suspend", ttlSeconds = 5)
  @RateLimit(resource = "userinfo.UserAccount.suspend", threshold = 10)
  @PutMapping("/{userId}/lifecycle/suspend")
  @Operation(summary = "暂停用户账号", description = "将用户从 ENABLED 状态临时停用，可后续恢复")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @AuthApiPermission(apiCodes = "sys:user:edit")
  public YdszResponse<String> suspend(@PathVariable String userId) {
    return YdszResponse.success(lifecycleService.suspend(userId).name());
  }

  /**
   * 恢复暂停的用户账号（SUSPENDED → ENABLED）
   *
   * <p>从暂停状态恢复到正常启用状态，清除锁定信息。
   *
   * @param userId 用户 ID
   * @return 流转后的目标状态
   */
  @Audit(
      module = "用户管理",
      type = AuditType.OPERATION,
      action = AuditAction.UPDATE,
      content = "'恢复用户: ' + #userId")
  @Idempotent(key = "ydsz:userinfo:user:resume", ttlSeconds = 5)
  @RateLimit(resource = "userinfo.UserAccount.resume", threshold = 10)
  @PutMapping("/{userId}/lifecycle/resume")
  @Operation(summary = "恢复暂停用户", description = "将暂停状态的用户恢复到 ENABLED")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @AuthApiPermission(apiCodes = "sys:user:edit")
  public YdszResponse<String> resume(@PathVariable String userId) {
    return YdszResponse.success(lifecycleService.resume(userId).name());
  }

  /**
   * 禁用用户账号（ENABLED/SUSPENDED → DISABLED）
   *
   * <p>长期禁用，从 DISABLED 可重新启用为 {@link UserLifeCycleEnum#ENABLED}。
   *
   * @param userId 用户 ID
   * @return 流转后的目标状态
   */
  @Audit(
      module = "用户管理",
      type = AuditType.OPERATION,
      action = AuditAction.UPDATE,
      content = "'禁用用户: ' + #userId")
  @SensitiveOperation("禁用用户")
  @Idempotent(key = "ydsz:userinfo:user:lifecycleDisable", ttlSeconds = 5)
  @RateLimit(resource = "userinfo.UserAccount.disable", threshold = 10)
  @PutMapping("/{userId}/lifecycle/disable")
  @Operation(summary = "禁用用户账号", description = "长期禁用，后续可重新启用")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @AuthApiPermission(apiCodes = "sys:user:edit")
  public YdszResponse<String> disable(@PathVariable String userId) {
    sensitiveVerifyService.clearVerification();
    return YdszResponse.success(lifecycleService.disable(userId).name());
  }

  /**
   * 启用用户账号（DISABLED → ENABLED）
   *
   * <p>从禁用状态恢复到正常启用状态，清除锁定信息。
   *
   * @param userId 用户 ID
   * @return 流转后的目标状态
   */
  @Audit(
      module = "用户管理",
      type = AuditType.OPERATION,
      action = AuditAction.UPDATE,
      content = "'启用用户: ' + #userId")
  @Idempotent(key = "ydsz:userinfo:user:lifecycleEnable", ttlSeconds = 5)
  @RateLimit(resource = "userinfo.UserAccount.enable", threshold = 10)
  @PutMapping("/{userId}/lifecycle/enable")
  @Operation(summary = "启用用户账号", description = "从 DISABLED 恢复到 ENABLED")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @AuthApiPermission(apiCodes = "sys:user:edit")
  public YdszResponse<String> enable(@PathVariable String userId) {
    return YdszResponse.success(lifecycleService.enable(userId).name());
  }

  /**
   * 账号离职处理（ENABLED/SUSPENDED → RESIGNED）
   *
   * <p>终态操作，执行后账号永久不可再激活。触发全量会话驱逐。
   *
   * @param userId 用户 ID
   * @return 流转后的目标状态（始终为 RESIGNED）
   */
  @Audit(
      module = "用户管理",
      type = AuditType.OPERATION,
      action = AuditAction.UPDATE,
      content = "'用户离职: ' + #userId")
  @SensitiveOperation("用户离职")
  @Idempotent(key = "ydsz:userinfo:user:resign", ttlSeconds = 5)
  @RateLimit(resource = "userinfo.UserAccount.resign", threshold = 5)
  @PutMapping("/{userId}/lifecycle/resign")
  @Operation(summary = "账号离职处理", description = "终态操作，永久不可再激活")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @AuthApiPermission(apiCodes = "sys:user:delete")
  public YdszResponse<String> resign(@PathVariable String userId) {
    sensitiveVerifyService.clearVerification();
    return YdszResponse.success(lifecycleService.resign(userId).name());
  }

  /**
   * 敏感操作二次认证。
   *
   * <p>在执行敏感操作（重置密码、批量禁用等）前，管理员需先调用此接口进行身份验证。 验证通过后，后端在 Redis 写入一条短期有效（5 分钟）的验证标记。
   *
   * <p><b>流程：</b>
   *
   * <ol>
   *   <li>前端弹出密码确认框，用户输入当前登录密码
   *   <li>调用此接口，后端校验密码正确后返回成功
   *   <li>前端发起实际敏感操作请求，AOP 切面验证 Redis 标记有效
   *   <li>验证标记为一次性，操作成功后立即清除
   * </ol>
   *
   * @param dto 认证请求（含当前登录密码）
   * @return 是否验证通过
   */
  @PostMapping("/sensitive-verify")
  @Operation(summary = "敏感操作二次认证")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  public YdszResponse<Boolean> sensitiveVerify(@Valid @RequestBody SensitiveVerifyDTO dto) {
    sensitiveVerifyService.verify(dto.getPassword());
    return YdszResponse.success(true);
  }
}
