package com.njydsz.message.web.controller.config;

import java.util.List;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.njydsz.common.audit.annotation.Audit;
import com.njydsz.common.audit.enums.AuditAction;
import com.njydsz.common.audit.enums.AuditType;
import com.njydsz.common.auth.annotation.AuthApiPermission;
import com.njydsz.common.auth.constant.PermissionCodes;
import com.njydsz.common.auth.context.AuthContextUtils;
import com.njydsz.common.base.api.ApiVersion;
import com.njydsz.common.core.response.YdszResponse;
import com.njydsz.common.safe.idempotent.annotation.Idempotent;
import com.njydsz.common.safe.ratelimit.annotation.RateLimit;
import com.njydsz.message.domain.dto.UserChannelBindingDTO;
import com.njydsz.message.domain.vo.MsgUserChannelVO;
import com.njydsz.message.server.service.config.UserChannelBindingService;

/**
 * 用户通道绑定（User-Channel Binding）Controller。
 *
 * <p>提供<b>用户与具体通道联系方式的绑定关系</b>管理 API。 与「通道类型」不同，本 Controller 管理的是<b>具体账号</b>（手机号、邮箱、IM 账号）与用户的绑定关系，
 * 是消息真正发送时的寻址依据。
 *
 * <p><b>接口路径：</b>{@code /api/message/user-channels/**}
 *
 * <p><b>核心能力：</b>
 *
 * <ul>
 *   <li><b>新增/更新绑定</b>：{@code POST /} — 绑定用户的某通道联系方式（如手机号 / 邮箱 / IM userId）
 *   <li><b>我的绑定</b>：{@code GET /mine} — 查询当前登录用户的全部绑定（用于「我的通知设置」页面）
 *   <li><b>用户绑定</b>：{@code GET /user/{userId}} — 管理员查询某用户的全部绑定
 *   <li><b>删除绑定</b>：{@code DELETE /{id}} — 解除某条绑定
 * </ul>
 *
 * <p><b>与 PreferenceController 的区别：</b>
 *
 * <ul>
 *   <li>本 Controller：<b>通道联系方式</b>（用户「绑定」到该通道的具体账号）
 *   <li>PreferenceController：<b>接收偏好</b>（用户在该通道上「是否愿意接收」）
 * </ul>
 *
 * <p><b>典型数据：</b>{@code MsgUserChannel} 包含字段：
 *
 * <ul>
 *   <li>{@code userId}：用户 ID
 *   <li>{@code channel}：通道类型（SMS / EMAIL / DINGTALK / FEISHU / WECOM）
 *   <li>{@code contact}：具体联系方式（手机号 / 邮箱地址 / IM userId 等）
 *   <li>{@code isPrimary}：是否主联系方式（短信验证码等关键通知优先使用主联系方式）
 *   <li>{@code isVerified}：是否已验证（未验证的联系通道不能用于发送）
 * </ul>
 *
 * <p><b>多租户隔离：</b>所有绑定按 {@code tenantId} 隔离，跨租户绑定不可见。
 *
 * <p><b>安全特性：</b>
 *
 * <ul>
 *   <li>写接口（upsert/delete）启用 {@link Idempotent} 5s 防重
 *   <li>写接口（upsert/delete）启用 {@link RateLimit} 50 QPS 限流
 *   <li>写接口（upsert/delete）启用 {@link Audit} 审计日志（异步持久化）
 *   <li>权限模型：通过 {@code @AuthApiPermission} 校验 {@link PermissionCodes#NOTIF_MESSAGE_SEND} 权限码
 *   <li>邮箱 / 手机号等敏感联系方式在落库前自动脱敏（{@code @Sensitive} 注解）
 * </ul>
 *
 * @author ydsz-team
 * @since 26.10.01
 * @see com.njydsz.message.server.service.config.UserChannelBindingService 用户通道绑定服务
 * @see com.njydsz.message.domain.entity.config.MsgUserChannel 绑定实体
 */
@Tag(name = "用户通道绑定", description = "用户通道联系方式绑定/查询/删除")
@Slf4j
@ApiVersion("26.10.01")
@RestController
@RequestMapping("/message/user-channels")
@RequiredArgsConstructor
public class UserChannelBindingController {

  private final UserChannelBindingService userChannelBindingService;

  /**
   * 新增或更新用户通道绑定。
   *
   * <p>绑定/覆盖用户的某通道具体联系方式（手机号 / 邮箱 / IM userId 等）； 敏感联系方式落库前自动脱敏。需 {@code NOTIF_MESSAGE_SEND} 权限， 启用
   * 5s 幂等防重与 50 QPS 限流，并异步记录审计日志。
   *
   * @param dto 绑定信息（经 {@code @Valid} 校验，不可为 null）
   * @return 绑定后的脱敏 VO
   */
  @Operation(summary = "新增或更新通道绑定")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @AuthApiPermission(apiCodes = PermissionCodes.NOTIF_MESSAGE_SEND)
  @Audit(
      module = "通道绑定",
      type = AuditType.OPERATION,
      action = AuditAction.CREATE,
      content = "'upsert'")
  @RateLimit(resource = "message.userchannelbinding.upsert", threshold = 50)
  @Idempotent(key = "ydsz:message:UserChannelBindingController:upsert:lock", ttlSeconds = 5)
  @PostMapping
  public YdszResponse<MsgUserChannelVO> upsert(@Valid @RequestBody UserChannelBindingDTO dto) {
    return YdszResponse.success(userChannelBindingService.upsert(dto));
  }

  /**
   * 查询当前登录用户的全部通道绑定（用于「我的通知设置」页面）。
   *
   * <p>按 {@link AuthContextUtils#getUserId()} 当前用户寻址，结果已转为脱敏 VO。 需 {@code NOTIF_MESSAGE_LIST} 权限。
   *
   * @return 当前用户的绑定 VO 列表（无绑定时为空列表，非 null）
   */
  @Operation(summary = "查询当前用户所有通道绑定")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @AuthApiPermission(apiCodes = PermissionCodes.NOTIF_MESSAGE_LIST)
  @GetMapping("/mine")
  public YdszResponse<List<MsgUserChannelVO>> listMine() {
    return YdszResponse.success(
        userChannelBindingService.listByUser(AuthContextUtils.getUserId()));
  }

  /**
   * 按用户 ID 查询其全部通道绑定（管理员视角）。
   *
   * <p>按传入 {@code userId} 寻址，结果已转为脱敏 VO。需 {@code NOTIF_MESSAGE_LIST} 权限。
   *
   * @param userId 目标用户 ID（路径变量，非空）
   * @return 该用户的绑定 VO 列表（无绑定时为空列表，非 null）
   */
  @Operation(summary = "按用户ID查询通道绑定")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @AuthApiPermission(apiCodes = PermissionCodes.NOTIF_MESSAGE_LIST)
  @GetMapping("/user/{userId}")
  public YdszResponse<List<MsgUserChannelVO>> listByUser(@PathVariable String userId) {
    return YdszResponse.success(
        userChannelBindingService.listByUser(userId));
  }

  /**
   * 删除指定通道绑定。
   *
   * <p>解除某条用户通道绑定关系；需 {@code NOTIF_MESSAGE_SEND} 权限， 启用 5s 幂等防重与 50 QPS 限流，并异步记录审计日志。 {@code id}
   * 不存在时由服务层按未找到处理（不抛客户端异常）。
   *
   * @param id 绑定记录 ID（路径变量，非空）
   * @return 成功响应（无业务数据）
   */
  @Operation(summary = "删除通道绑定")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @AuthApiPermission(apiCodes = PermissionCodes.NOTIF_MESSAGE_SEND)
  @Audit(
      module = "通道绑定",
      type = AuditType.OPERATION,
      action = AuditAction.DELETE,
      content = "'delete'")
  @RateLimit(resource = "message.userchannelbinding.delete", threshold = 50)
  @Idempotent(key = "ydsz:message:UserChannelBindingController:delete:lock", ttlSeconds = 5)
  @DeleteMapping("/{id}")
  public YdszResponse<Void> delete(@PathVariable String id) {
    userChannelBindingService.delete(id);
    return YdszResponse.success();
  }
}
