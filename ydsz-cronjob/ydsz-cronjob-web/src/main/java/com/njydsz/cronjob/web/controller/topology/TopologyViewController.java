package com.njydsz.cronjob.web.controller.topology;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

import com.njydsz.common.base.api.ApiVersion;

/**
 * 任务全局拓扑页面视图 Controller（P2-3）。
 *
 * <p>返回任务全局拓扑可视化静态页面，展示所有任务节点及其依赖关系。
 *
 * @author ydsz-team
 * @since 26.10.01
 */
@ApiVersion("26.10.01")
@Controller
public class TopologyViewController {

  /** 全局拓扑页面路径 */
  private static final String TOPOLOGY_PAGE = "forward:/static/topology/index.html";

  /**
   * 返回任务全局拓扑页面。
   *
   * @return 页面转发路径
   */
  @Operation(summary = "任务拓扑页面")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @GetMapping("/cronjob/topology.html")
  public String index() {
    return TOPOLOGY_PAGE;
  }
}
