package com.njydsz.cronjob.web.controller.glue;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

import com.njydsz.common.base.api.ApiVersion;

/**
 * GLUE 编辑器页面视图 Controller（P2-1）。
 *
 * <p>返回 GLUE 代码编辑器静态页面。
 *
 * @author ydsz-team
 * @since 26.10.01
 */
@ApiVersion("26.10.01")
@Controller
public class GlueEditorViewController {

  /** GLUE 编辑器页面路径 */
  private static final String GLUE_EDITOR_PAGE = "forward:/static/glue-editor/index.html";

  /**
   * 返回 GLUE 编辑器页面。
   *
   * @return 页面转发路径
   */
  @Operation(summary = "GLUE编辑器页面")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @GetMapping("/cronjob/glue-editor.html")
  public String index() {
    return GLUE_EDITOR_PAGE;
  }
}
