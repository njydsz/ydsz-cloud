package com.njydsz.cronjob.web.controller.job;

import java.util.List;
import java.util.Map;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.njydsz.common.auth.annotation.AuthApiPermission;
import com.njydsz.common.auth.constant.PermissionCodes;
import com.njydsz.common.base.api.ApiVersion;
import com.njydsz.common.core.response.PageResponse;
import com.njydsz.common.core.response.YdszResponse;
import com.njydsz.cronjob.domain.service.JobTaskQueryService;
import com.njydsz.cronjob.domain.vo.JobTaskVO;

/**
 * MapReduce 子任务查询 Controller（P0-4）。
 *
 * <p>提供按 logId 查询子任务列表、分页查询子任务、查询子任务执行进度等 HTTP 接口， 供前端展示 MapReduce 任务的子任务执行明细。
 *
 * <h3>核心能力</h3>
 *
 * <ul>
 *   <li>{@link #list} - 查询指定执行日志的全部子任务（无分页）
 *   <li>{@link #page} - 分页查询子任务（按 created_at 升序）
 *   <li>{@link #progress} - 查询子任务执行进度（各状态数量汇总 + 进度百分比）
 * </ul>
 *
 * <p>注意：子任务分片策略由 {@code MapTaskExecutor} 决定，本 Controller 仅负责查询。
 *
 * @author ydsz-team
 * @since 26.10.01
 */
@Tag(name = "MapReduce 子任务查询", description = "子任务列表/分页/进度汇总")
@Slf4j
@ApiVersion("26.10.01")
@RestController
@RequestMapping("/cronjob/task")
@RequiredArgsConstructor
@Validated
public class JobTaskController {
  /** 子任务查询 Service（DDD 分层：Controller → Service → Repository） */
  private final JobTaskQueryService jobTaskQueryService;

  /**
   * 查询指定执行日志的子任务列表。
   *
   * <p>无分页，适用于子任务数量较少的场景（建议 &lt;1000 条）； 大量子任务请使用 {@link #page} 分页查询。
   *
   * @param logId 执行日志 ID
   * @return 子任务列表（按 created_at 升序）
   */
  @Operation(summary = "查询子任务列表")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @AuthApiPermission(apiCodes = PermissionCodes.CRONJOB_JOB_VIEW)
  @GetMapping("/list")
  public YdszResponse<List<JobTaskVO>> list(@RequestParam String logId) {
    // 通过 Service 查询子任务列表（Service → Repository）
    return YdszResponse.success(jobTaskQueryService.findByLogId(logId));
  }

  /**
   * 分页查询子任务。
   *
   * <p>按 created_at 升序排列，最先生成的子任务排在前面（便于复现执行顺序）。 软删除的子任务（{@code is_deleted=1}）会被过滤。
   *
   * @param logId 执行日志 ID
   * @param page 页码（默认 1，最小 1）
   * @param size 每页条数（默认 20，最大 100）
   * @return 子任务分页数据
   */
  @Operation(summary = "分页查询子任务")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @AuthApiPermission(apiCodes = PermissionCodes.CRONJOB_JOB_VIEW)
  @GetMapping("/page")
  public YdszResponse<PageResponse<List<JobTaskVO>>> page(
      @RequestParam String logId,
      @RequestParam(defaultValue = "1")
          @Min(value = 1, message = "{validation.cronjob.msg_e648fb78}")
          int page,
      @RequestParam(defaultValue = "20")
          @Min(value = 1, message = "{validation.cronjob.msg_15154512}")
          @Max(100)
          int size) {
    // 通过 Service 分页查询（Service → Repository）
    PageResponse<List<JobTaskVO>> result = jobTaskQueryService.pageByLogId(logId, page, size);
    return YdszResponse.success(result);
  }

  /**
   * P0-A3: 查询子任务执行进度。
   *
 * <p>返回各状态子任务数量汇总（total/pending/running/success/failed）以及完成百分比， 便于前端渲染进度条。
   *
   * @param logId 执行日志 ID
   * @return 进度汇总（total/pending/running/success/failed/progressPercent）
   */
  @Operation(summary = "查询子任务执行进度")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @AuthApiPermission(apiCodes = PermissionCodes.CRONJOB_JOB_VIEW)
  @GetMapping("/progress")
  public YdszResponse<Map<String, Object>> progress(@RequestParam String logId) {
    // 通过 Service 获取子任务执行进度（Service → Repository）
    return YdszResponse.success(jobTaskQueryService.getProgress(logId));
  }
}
