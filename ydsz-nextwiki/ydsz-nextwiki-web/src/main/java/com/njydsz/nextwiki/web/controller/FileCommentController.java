package com.njydsz.nextwiki.web.controller;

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
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.njydsz.common.audit.annotation.Audit;
import com.njydsz.common.audit.enums.AuditAction;
import com.njydsz.common.audit.enums.AuditType;
import com.njydsz.common.auth.annotation.AuthApiPermission;
import com.njydsz.common.auth.constant.AuthHeaderConstants;
import com.njydsz.common.auth.constant.PermissionCodes;
import com.njydsz.common.base.api.ApiVersion;
import com.njydsz.common.core.response.YdszResponse;
import com.njydsz.common.safe.idempotent.annotation.Idempotent;
import com.njydsz.common.util.id.SnowflakeIdGenerator;
import com.njydsz.nextwiki.domain.dto.FileCommentDTO;
import com.njydsz.nextwiki.domain.vo.FileCommentVO;
import com.njydsz.nextwiki.server.mention.MentionService;
import com.njydsz.nextwiki.server.service.FileCommentService;

/**
 * 文件评论 REST API Controller（P1-5）。
 *
 * <p>提供网盘文件的评论、回复、批注、解决标记能力，是网盘"协作审阅"特性的核心接口：
 *
 * <ul>
 *   <li>{@code GET /comments/file/{fileNodeId}} - 查询文件的所有评论（含回复）
 *   <li>{@code POST /comments} - 添加评论或回复（支持 {@code parentCommentId} 嵌套回复）
 *   <li>{@code DELETE /comments/{id}} - 删除评论
 *   <li>{@code POST /comments/{id}/resolve} - 标记评论已解决
 * </ul>
 *
 * <h3>核心能力</h3>
 *
 * <ul>
 *   <li>嵌套回复：通过 {@code parentCommentId} 实现评论的树形回复结构
 *   <li>位置批注：{@code position} 字段支持文档内位置定位（行号/偏移量），用于精确批注
 *   <li>解决状态：评论可标记为 resolved（已解决），便于审阅流程闭环
 *   <li>编辑追踪：{@code edited} / {@code revision} 字段记录编辑历史
 * </ul>
 *
 * <h3>安全与稳定性</h3>
 *
 * <ul>
 *   <li>所有写操作均加 {@link Idempotent} 防重（5s TTL）
 *   <li>所有写操作均加 {@link Audit} 异步落库审计日志
 *   <li>所有接口加 {@link AuthApiPermission} 权限码校验（NEXTWIKI_FILE_*）
 *   <li>评论软删除（{@code is_deleted=1}），保留审计追溯
 * </ul>
 *
 * <h3>接口路径</h3>
 *
 * <pre>
 *   GET    /api/nextwiki/comments/file/{fileNodeId} - 评论列表
 *   POST   /api/nextwiki/comments                  - 添加评论/回复
 *   DELETE /api/nextwiki/comments/{id}             - 删除评论
 *   POST   /api/nextwiki/comments/{id}/resolve     - 标记已解决
 * </pre>
 *
 * <h3>架构位置</h3>
 *
 * <pre>
 *   前端 (PC Web) → ydsz-gateway → ydsz-nextwiki-web (本 Controller)
 *                                            ↓
 *                                   ydsz-nextwiki-server.FileCommentService
 *                                            ↓
 *                                   ydsz-nextwiki-domain.FileCommentRepository（接口）
 *                                            ↓
 *                                   ydsz-nextwiki-infra Mapper
 *                                            ↓
 *                                   ydsz_file_file_comment
 * </pre>
 *
 * <h3>实现状态</h3>
 *
 * <p>当前为 stub 实现，infra 层 {@link FileCommentRepository} 仅有空壳 Bean， 所有接口写操作会返回 501 错误。详见 P1-5 待排期。
 *
 * <p>TODO: 待接入 {@code ydsz_file_file_comment} 表 + FileCommentMapper 后启用完整评论能力
 *
 * @author ydsz-team
 * @since 26.10.01
 */
@ApiVersion("26.10.01")
@Slf4j
@RestController
@RequestMapping("/nextwiki/comments")
@RequiredArgsConstructor
@Tag(name = "文件评论", description = "文件级评论、回复、批注、解决标记")
public class FileCommentController {

  /** 分布式 ID 生成器 */
  private final SnowflakeIdGenerator snowflakeIdGenerator;

  /** 文件评论服务（封装评论的 CRUD + 解决标记） */
  private final FileCommentService fileCommentService;

  /** @ 提及服务（S4-P3-04） */
  private final MentionService mentionService;

  /**
   * 查询文件的所有评论（按时间升序）。
   *
   * <p>返回所有未删除的评论，包括顶级评论和它们的回复（前端自行组装树形结构）。
   *
   * @param fileNodeId 文件节点 ID
   * @return 统一响应结果，data 为 {@link FileCommentVO} 列表
   */
  @GetMapping("/file/{fileNodeId}")
  @Operation(summary = "查询文件的评论列表")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @AuthApiPermission(apiCodes = PermissionCodes.NEXTWIKI_FILE_VIEW)
  public YdszResponse<List<FileCommentVO>> listComments(@PathVariable String fileNodeId) {
    return YdszResponse.success(fileCommentService.listComments(fileNodeId));
  }

  /**
   * 添加评论或回复。
   *
   * <p>支持两种用法：
   *
   * <ul>
   *   <li>顶级评论：不传 {@code parentCommentId}
   *   <li>回复评论：传 {@code parentCommentId} 指向被回复的评论
   * </ul>
   *
   * <p>评论内容中支持 {@code @username} 格式提及用户，被提及用户将收到 WebSocket 通知。
   *
   * <p>{@code position} 字段支持文档内位置定位（如行号 10、字符偏移 100）。
   *
   * @param request 评论请求（fileNodeId / content / parentCommentId / position）
   * @param userId 评论人 ID
   * @param userName 评论人名称（用于 @ 提及通知）
   * @return 统一响应结果，data 为保存后的 {@link FileCommentVO}
   */
  @Audit(
      module = "文件评论",
      type = AuditType.OPERATION,
      action = AuditAction.CREATE,
      content = "'addComment'")
  @Idempotent(key = "ydsz:nextwiki:FileCommentController:addComment:lock", ttlSeconds = 5)
  @PostMapping
  @Operation(summary = "添加评论/回复")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @AuthApiPermission(apiCodes = PermissionCodes.NEXTWIKI_FILE_UPLOAD)
  public YdszResponse<FileCommentVO> addComment(
      @Valid @RequestBody AddCommentRequest request,
      @RequestHeader(AuthHeaderConstants.X_USER_ID) String userId,
      @RequestHeader(value = AuthHeaderConstants.X_USER_NAME, required = false) String userName) {

    // 提取 @ 提及（S4-P3-04）
    List<String> mentions = mentionService.extractMentions(request.getContent());

    FileCommentDTO comment =
        FileCommentDTO.builder()
            .id(String.valueOf(snowflakeIdGenerator.nextId()))
            .fileNodeId(request.getFileNodeId())
            .content(request.getContent())
            .parentCommentId(request.getParentCommentId())
            .position(request.getPosition())
            .isResolved(false)
            .isEdited(false)
            .mentions(mentions.isEmpty() ? null : mentions)
            .build();

    FileCommentVO saved = fileCommentService.addComment(comment);

    // 发送 @ 提及通知（S4-P3-04）
    if (!mentions.isEmpty()) {
      mentionService.sendMentionNotifications(
          saved.getId(),
          request.getFileNodeId(),
          userId,
          userName,
          request.getContent(),
          mentions);
    }

    log.info(
        "[FileCommentController] 添加评论: fileNodeId={}, commentId={}, mentions={}",
        request.getFileNodeId(),
        saved.getId(),
        mentions.size());
    return YdszResponse.success(saved);
  }

  /**
   * 删除评论（软删除，{@code is_deleted=1}）。
   *
   * <p>软删除而非物理删除，便于审计追溯和上下文保留。 子评论（回复）不会被级联删除，但会随父评论在列表中隐藏。
   *
   * @param commentId 评论 ID
   * @param userId 操作人 ID
   * @return 统一响应结果
   */
  @Audit(
      module = "文件评论",
      type = AuditType.OPERATION,
      action = AuditAction.DELETE,
      content = "'deleteComment'")
  @Idempotent(key = "ydsz:nextwiki:FileCommentController:deleteComment:lock", ttlSeconds = 5)
  @DeleteMapping("/{commentId}")
  @Operation(summary = "删除评论")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @AuthApiPermission(apiCodes = PermissionCodes.NEXTWIKI_FILE_DELETE)
  public YdszResponse<Void> deleteComment(
      @PathVariable String commentId, @RequestHeader(AuthHeaderConstants.X_USER_ID) String userId) {
    fileCommentService.deleteComment(commentId);
    return YdszResponse.success();
  }

  /**
   * 标记评论为已解决。
   *
   * <p>由评论作者或文件所有者触发；标记后评论会从"未解决"列表中移除。 解决操作记录 resolvedBy / resolvedAt 字段。
   *
   * @param commentId 评论 ID
   * @param userId 操作人 ID
   * @return 统一响应结果
   */
  @Audit(
      module = "文件评论",
      type = AuditType.OPERATION,
      action = AuditAction.CREATE,
      content = "'resolveComment'")
  @Idempotent(key = "ydsz:nextwiki:FileCommentController:resolveComment:lock", ttlSeconds = 5)
  @PostMapping("/{commentId}/resolve")
  @Operation(summary = "标记评论已解决")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @AuthApiPermission(apiCodes = PermissionCodes.NEXTWIKI_FILE_UPLOAD)
  public YdszResponse<Void> resolveComment(
      @PathVariable String commentId, @RequestHeader(AuthHeaderConstants.X_USER_ID) String userId) {
    fileCommentService.resolveComment(commentId, userId);
    return YdszResponse.success();
  }

  /** 添加评论请求体（顶级评论 / 回复）。 */
  public static class AddCommentRequest {
    /** 文件节点 ID */
    private String fileNodeId;

    /** 评论内容（纯文本/Markdown） */
    private String content;

    /** 父评论 ID（回复时填写，顶级评论为空） */
    private String parentCommentId;

    /** 文档内位置（如行号/偏移量，可选） */
    private String position;

    public String getFileNodeId() {
      return fileNodeId;
    }

    public void setFileNodeId(String fileNodeId) {
      this.fileNodeId = fileNodeId;
    }

    public String getContent() {
      return content;
    }

    public void setContent(String content) {
      this.content = content;
    }

    public String getParentCommentId() {
      return parentCommentId;
    }

    public void setParentCommentId(String parentCommentId) {
      this.parentCommentId = parentCommentId;
    }

    public String getPosition() {
      return position;
    }

    public void setPosition(String position) {
      this.position = position;
    }
  }
}
