package com.njydsz.cronjob.web.controller.event;

import java.util.List;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.njydsz.common.auth.annotation.AuthApiPermission;
import com.njydsz.common.auth.constant.PermissionCodes;
import com.njydsz.common.base.api.ApiVersion;
import com.njydsz.common.core.response.PageResponse;
import com.njydsz.common.core.response.YdszResponse;
import com.njydsz.cronjob.domain.event.JobEvent;
import com.njydsz.cronjob.domain.query.EventStoreQuery;
import com.njydsz.cronjob.server.service.event.EventStoreService;

/**
 * 事件存储查询 Controller（P3-1 Event Sourcing）。
 *
 * <p>提供领域事件流的查询接口，用于审计追溯和状态重建。
 *
 * @author ydsz-team
 * @since 26.10.01
 */
@Tag(name = "事件存储", description = "Event Sourcing 事件流查询")
@Slf4j
@ApiVersion("26.10.01")
@RestController
@RequestMapping("/cronjob/events")
@RequiredArgsConstructor
@Validated
public class EventStoreController {

  private final EventStoreService eventStoreService;

  /**
   * 查询任务的事件流（按时间升序）。
   *
   * <p>返回指定任务的完整事件历史，用于审计追溯和状态重建。
   *
   * @param jobId 任务 ID
   * @return 事件列表
   */
  @Operation(summary = "查询任务事件流")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @AuthApiPermission(apiCodes = PermissionCodes.CRONJOB_JOB_VIEW)
  @GetMapping("/job/{jobId}")
  public YdszResponse<List<JobEvent>> getJobEventStream(@PathVariable String jobId) {
    return YdszResponse.success(eventStoreService.getJobEventStream(jobId));
  }

  /**
   * 按事件类型分页查询。
   *
   * @param query 分页查询参数（含 eventType/pageNum/pageSize）
   * @return 分页事件列表
   */
  @Operation(summary = "按类型分页查询事件")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @AuthApiPermission(apiCodes = PermissionCodes.CRONJOB_JOB_VIEW)
  @GetMapping("/page")
  public YdszResponse<PageResponse<List<JobEvent>>> pageByType(@Valid EventStoreQuery query) {
    return YdszResponse.success(eventStoreService.pageByType(query));
  }
}
