package com.njydsz.cronjob.web.controller.job;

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
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.njydsz.common.audit.annotation.Audit;
import com.njydsz.common.audit.enums.AuditAction;
import com.njydsz.common.audit.enums.AuditType;
import com.njydsz.common.auth.annotation.AuthApiPermission;
import com.njydsz.common.auth.constant.PermissionCodes;
import com.njydsz.common.base.api.ApiVersion;
import com.njydsz.common.core.response.PageResponse;
import com.njydsz.common.core.response.YdszResponse;
import com.njydsz.common.safe.idempotent.annotation.Idempotent;
import com.njydsz.common.safe.ratelimit.annotation.RateLimit;
import com.njydsz.cronjob.domain.dto.post.JobWebhookPostDTO;
import com.njydsz.cronjob.domain.dto.put.JobWebhookPutDTO;
import com.njydsz.cronjob.domain.enums.CronjobExceptionCode;
import com.njydsz.cronjob.domain.service.JobWebhookService;
import com.njydsz.cronjob.domain.vo.JobWebhookVO;

/**
 * WebHook 事件订阅管理 Controller（P3-13）。
 *
 * <p>提供 WebHook 订阅的增删改查接口，支持按事件类型和任务 KEY 订阅。 任务执行过程中产生的关键事件（成功/失败/超时/开始/结束）会通过 {@code
 * WebhookEventDispatcher} 异步推送到已注册的 WebHook。
 *
 * <h3>核心能力</h3>
 *
 * <ul>
 *   <li>CRUD：创建 / 更新 / 删除 / 详情 / 分页查询
 *   <li>过滤：按 eventType 和 jobKey 组合过滤
 *   <li>测试：{@link #testWebhook} 主动发送测试事件
 * </ul>
 *
 * @author ydsz-team
 * @since 26.10.01
 */
@Tag(name = "WebHook 事件订阅", description = "订阅 CRUD、过滤查询、测试推送")
@Slf4j
@ApiVersion("26.10.01")
@RestController
@RequestMapping("/cronjob/webhook")
@RequiredArgsConstructor
public class JobWebhookController {

  /** WebHook Service（DDD 分层：Controller → Service → Repository） */
  private final JobWebhookService jobWebhookService;

  /**
   * 新增 WebHook 订阅。
   *
   * <p>订阅创建后立即生效（{@code status=ACTIVE}）。默认 HTTP 方法 POST，可通过入参覆盖。 订阅的 eventType 支持通配（{@code *}
   * 表示订阅所有事件）。
   *
   * @param dto WebHook 配置（url/eventType/jobKey/httpMethod/headers/secret）
   * @return 新订阅 ID
   */
  @Operation(summary = "新增 WebHook 订阅")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @AuthApiPermission(apiCodes = PermissionCodes.CRONJOB_JOB_UPDATE)
  @Idempotent(key = "ydsz:cronjob:JobWebhookController:create:lock", ttlSeconds = 5)
  @Audit(
      module = "WebHook",
      type = AuditType.OPERATION,
      action = AuditAction.CREATE,
      content = "'create'")
  @RateLimit(resource = "cronjob.jobwebhook.create", threshold = 50)
  @PostMapping
  public YdszResponse<String> create(@Valid @RequestBody JobWebhookPostDTO dto) {
    // 通过 Service 新增（Service 处理 DTO→VO 转换 + Repository 写入）
    String newId = jobWebhookService.create(dto);
    return YdszResponse.success(newId);
  }

  /**
   * 更新 WebHook 订阅。
   *
   * <p>修改 url/headers/secret 等配置。eventType/jobKey 不允许变更（应删除重建）。
   *
   * @param dto WebHook 更新请求体（必须含 id）
   * @return 统一响应结果
   */
  @Operation(summary = "更新 WebHook 订阅")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @AuthApiPermission(apiCodes = PermissionCodes.CRONJOB_JOB_UPDATE)
  @Idempotent(key = "ydsz:cronjob:JobWebhookController:update:lock", ttlSeconds = 5)
  @Audit(
      module = "WebHook",
      type = AuditType.OPERATION,
      action = AuditAction.UPDATE,
      content = "'update'")
  @RateLimit(resource = "cronjob.jobwebhook.update", threshold = 50)
  @PutMapping
  public YdszResponse<Void> update(@Valid @RequestBody JobWebhookPutDTO dto) {
    // 通过 Service 更新（Service → Repository）
    jobWebhookService.update(dto);
    return YdszResponse.success();
  }

  /**
   * 删除 WebHook 订阅（逻辑删除）。
   *
   * <p>将 {@code is_deleted=1} 标记为软删除，不再接收事件推送。 历史事件记录保留，便于审计追溯。
   *
   * @param id WebHook ID
   * @return 统一响应结果
   */
  @Operation(summary = "删除 WebHook 订阅")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @AuthApiPermission(apiCodes = PermissionCodes.CRONJOB_JOB_UPDATE)
  @Idempotent(key = "ydsz:cronjob:JobWebhookController:delete:lock", ttlSeconds = 5)
  @Audit(
      module = "WebHook",
      type = AuditType.OPERATION,
      action = AuditAction.DELETE,
      content = "'delete'")
  @RateLimit(resource = "cronjob.jobwebhook.delete", threshold = 50)
  @DeleteMapping("/{id}")
  public YdszResponse<Void> delete(@PathVariable String id) {
    // 通过 Service 删除（Service → Repository）
    jobWebhookService.delete(id);
    return YdszResponse.success();
  }

  /**
   * 分页查询 WebHook 订阅列表。
   *
   * <p>按 created_at 倒序排列。eventType/jobKey 为可选过滤条件，二者可组合（AND 关系）。
   *
   * @param pageNum 页码（默认 1）
   * @param size 每页条数（默认 20）
   * @param eventType 事件类型过滤（可选）
   * @param jobKey 任务 KEY 过滤（可选）
   * @return WebHook 分页数据
   */
  @Operation(summary = "分页查询 WebHook 订阅")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @GetMapping("/page")
  public YdszResponse<PageResponse<List<JobWebhookVO>>> page(
      @RequestParam(defaultValue = "1") int pageNum,
      @RequestParam(defaultValue = "20") int size,
      @RequestParam(required = false) String eventType,
      @RequestParam(required = false) String jobKey) {
    // 通过 Service 分页查询（Service → Repository）
    PageResponse<List<JobWebhookVO>> result = jobWebhookService.page(pageNum, size, eventType, jobKey);
    return YdszResponse.success(result);
  }

  /**
   * 查询 WebHook 详情。
   *
   * @param id WebHook ID
   * @return WebHook 配置详情 VO
   */
  @Operation(summary = "查询 WebHook 详情")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @GetMapping("/{id}")
  public YdszResponse<JobWebhookVO> getById(@PathVariable String id) {
    // 通过 Service 查询详情（Service → Repository）
    return jobWebhookService.findById(id)
        .map(YdszResponse::success)
        .orElse(YdszResponse.error(CronjobExceptionCode.WEBHOOK_NOT_FOUND, "WebHook not found"));
  }

  /**
   * 测试 WebHook 推送（发送测试事件）。
   *
   * <p>P0-F3: 主动发送一个 {@code TEST_WEBHOOK} 类型的合成事件，用于验证 WebHook 配置正确性。
   * 原实现方法体为空（仅 return success），现通过 {@link WebhookEventDispatcher#sendTest} 真实推送。
   * 同步执行并返回推送结果：失败时返回业务错误，方便前端提示。
   *
   * @param id WebHook ID
   * @return 统一响应结果（success=推送成功；error=推送失败）
   */
  @Operation(summary = "测试 WebHook 推送")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @AuthApiPermission(apiCodes = PermissionCodes.CRONJOB_JOB_UPDATE)
  @Idempotent(key = "ydsz:cronjob:JobWebhookController:testWebhook:lock", ttlSeconds = 5)
  @Audit(
      module = "WebHook",
      type = AuditType.OPERATION,
      action = AuditAction.CREATE,
      content = "'testWebhook'")
  @RateLimit(resource = "cronjob.jobwebhook.testWebhook", threshold = 50)
  @PostMapping("/{id}/test")
  public YdszResponse<Void> testWebhook(@PathVariable String id) {
    // 通过 Service 执行测试推送（Service: WebhookRepository + WebhookEventDispatcher）
    boolean sent = jobWebhookService.testWebhook(id);
    if (!sent) {
      return YdszResponse.error(
          CronjobExceptionCode.WEBHOOK_NOT_FOUND, "WebHook not found or send failed");
    }
    return YdszResponse.success();
  }
}
