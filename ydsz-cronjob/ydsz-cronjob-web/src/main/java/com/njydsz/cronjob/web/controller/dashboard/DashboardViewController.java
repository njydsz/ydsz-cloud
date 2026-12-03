package com.njydsz.cronjob.web.controller.dashboard;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

import com.njydsz.common.base.api.ApiVersion;

/**
 * Dashboard 页面视图 Controller（P2-6）。
 *
 * <p>返回运维 Dashboard 静态页面，使用 ECharts 按需引入方式渲染图表。
 *
 * @author ydsz-team
 * @since 26.10.01
 */
@ApiVersion("26.10.01")
@Controller
public class DashboardViewController {

  /** Dashboard 页面路径 */
  private static final String DASHBOARD_PAGE = "forward:/static/dashboard/index.html";

  /**
   * 返回 Dashboard 页面。
   *
   * @return 页面转发路径
   */
  @Operation(summary = "Dashboard页面")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @GetMapping("/cronjob/dashboard.html")
  public String index() {
    return DASHBOARD_PAGE;
  }
}
