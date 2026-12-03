package com.njydsz.cronjob.web.controller.job;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.njydsz.common.audit.annotation.Audit;
import com.njydsz.common.audit.enums.AuditAction;
import com.njydsz.common.audit.enums.AuditType;
import com.njydsz.common.base.api.ApiVersion;
import com.njydsz.common.core.response.YdszResponse;
import com.njydsz.common.exception.code.CoreExceptionCode;
import com.njydsz.common.exception.custom.SysException;
import com.njydsz.common.locales.util.I18n;
import com.njydsz.common.safe.idempotent.annotation.Idempotent;
import com.njydsz.common.safe.ratelimit.annotation.RateLimit;
import com.njydsz.common.web.support.ControllerFallbackSupport;
import com.njydsz.cronjob.domain.dto.post.JobPostDTO;
import com.njydsz.cronjob.domain.vo.JobVO;
import com.njydsz.cronjob.server.service.job.JobService;

/**
 * 集群漂移内部接收端 Controller（P2-5）。
 *
 * <p>目标集群暴露此接口，接收源集群通过 {@code ClusterMigrationClient} 发送的注册/注销请求。
 *
 * <h3>安全</h3>
 *
 * <ul>
 *   <li>本端点受 {@code InternalTokenFilter} 保护（校验 X-Ydsz-Internal-Token）
 *   <li>不走 @AuthApiPermission（节点间内部通信）
 *   <li>注册请求幂等（重复注册会覆盖）
 * </ul>
 *
 * @author ydsz-team
 * @since 26.10.01
 */
@Slf4j
@Tag(name = "集群漂移（内部接收端）", description = "接收远程集群的漂移注册/注销请求")
@ApiVersion("26.10.01")
@RestController
@RequestMapping("/cronjob/internal/migrate")
@RequiredArgsConstructor
public class ClusterMigrationInternalController {

  private final JobService jobService;

  /** Controller 降级与参数解析支持 */
  private final ControllerFallbackSupport fallbackSupport;

  /**
   * 接收远程集群的任务注册请求。
   *
   * <p>将任务注册到本机调度器。如果任务已存在则覆盖（幂等）。
   *
   * @param jobVO 任务完整信息（源集群序列化的 JobVO JSON）
   * @return 注册结果
   */
  @Operation(summary = "接收漂移任务注册")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @Idempotent(key = "ydsz:cronjob:migrate:register:lock", ttlSeconds = 10)
  @Audit(
      module = "集群漂移",
      type = AuditType.OPERATION,
      action = AuditAction.CREATE,
      content = "'migrateRegister'")
  @RateLimit(resource = "cronjob.migrate.register", threshold = 100)
  @PostMapping("/register")
  public YdszResponse<Boolean> register(@Valid @RequestBody JobVO jobVO) {
    Boolean result =
        fallbackSupport.orNull(
            () -> {
              // 将 JobVO 转换为 JobPostDTO 后注册
              JobPostDTO dto = new JobPostDTO();
              dto.setJobKey(jobVO.getJobKey());
              dto.setJobName(jobVO.getJobName());
              dto.setJobGroup(jobVO.getJobGroup());
              dto.setScheduleType(jobVO.getScheduleType());
              dto.setCronExpression(jobVO.getCronExpression());
              dto.setFixedRateMs(jobVO.getFixedRateMs());
              dto.setFixedDelayMs(jobVO.getFixedDelayMs());
              dto.setHandler(jobVO.getHandler());
              dto.setParamsJson(jobVO.getParamsJson());
              dto.setShardTotal(jobVO.getShardTotal());
              dto.setSlowThresholdMs(jobVO.getSlowThresholdMs());
              dto.setCluster(jobVO.getCluster());
              dto.setTimezone(jobVO.getTimezone());
              dto.setStatus(jobVO.getStatus());
              return jobService.register(dto);
            },
            "[ClusterMigration] 接收注册失败: jobKey=" + jobVO.getJobKey());
    if (result == null) {
      // 不把 e.getMessage() 返回给客户端：可能含底层异常细节
      throw SysException.builder()
          .resultCode(CoreExceptionCode.SYSTEM_ERROR)
          .message(
              I18n.message(
                  "cronjob.cluster.registration_failed", new Object[] {jobVO.getJobKey()}))
          .build();
    }
    return YdszResponse.success(result);
  }

  /**
   * 接收远程集群的任务注销请求。
   *
   * <p>从本机调度器注销任务（停止调度）。
   *
   * @param request 注销请求（含 jobKey）
   * @return 注销结果
   */
  @Operation(summary = "接收漂移任务注销")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @Audit(
      module = "集群漂移",
      type = AuditType.OPERATION,
      action = AuditAction.DELETE,
      content = "'migrateUnregister'")
  @PostMapping("/unregister")
  public YdszResponse<Boolean> unregister(@Valid @RequestBody UnregisterRequest request) {
    Boolean result =
        fallbackSupport.orNull(
            () -> jobService.unregister(request.getJobKey()),
            "[ClusterMigration] 接收注销失败: jobKey=" + request.getJobKey());
    if (result == null) {
      // 不把 e.getMessage() 返回给客户端：可能含底层异常细节
      throw SysException.builder()
          .resultCode(CoreExceptionCode.SYSTEM_ERROR)
          .message(
              I18n.message(
                  "cronjob.cluster.deregistration_failed", new Object[] {request.getJobKey()}))
          .build();
    }
    return YdszResponse.success(result);
  }

  /**
   * 注销请求 DTO。
   *
   * @param jobKey 任务唯一标识
   */
  public record UnregisterRequest(String jobKey) {
    public String getJobKey() {
      return jobKey;
    }
  }
}
