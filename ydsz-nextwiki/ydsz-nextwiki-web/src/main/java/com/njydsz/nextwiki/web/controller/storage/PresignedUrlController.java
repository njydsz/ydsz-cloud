package com.njydsz.nextwiki.web.controller.storage;

import java.time.Duration;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.njydsz.common.auth.annotation.AuthApiPermission;
import com.njydsz.common.auth.constant.AuthHeaderConstants;
import com.njydsz.common.auth.constant.PermissionCodes;
import com.njydsz.common.base.api.ApiVersion;
import com.njydsz.common.core.response.YdszResponse;
import com.njydsz.common.file.storage.IFileStorage;
import com.njydsz.nextwiki.domain.dto.NextwikiDto;

/**
 * 存储直传（Presigned URL）REST API Controller。
 *
 * <p>提供文件上传/下载的预签名 URL 生成能力，前端可凭此 URL 直接与云存储交互，无需经过服务端中转。
 *
 * <ul>
 *   <li>{@code POST /storage/presigned-upload} - 生成上传预签名 URL
 *   <li>{@code POST /storage/presigned-download} - 生成下载预签名 URL
 * </ul>
 *
 * <p>使用场景：
 *
 * <ul>
 *   <li>大文件直传：减轻服务端带宽压力
 *   <li>客户端上传：移动端/Web 端直接上传到对象存储
 *   <li>临时分享：生成临时下载链接
 * </ul>
 *
 * @author ydsz-team
 * @since 26.10.01
 */
@ApiVersion("26.10.01")
@Slf4j
@RestController
@RequestMapping("/nextwiki/storage")
@Tag(name = "存储直传", description = "Presigned URL 生成、直传凭证")
public class PresignedUrlController {

  /** 默认预签名 URL 过期时间（秒）。 */
  private static final int DEFAULT_EXPIRE_SECONDS = 3600;

  /** 文件存储实现 */
  private final IFileStorage fileStorage;

  /**
   * 手写构造器：将 IFileStorage 改为 ObjectProvider + null 保护，
   * 避免启动时因找不到文件存储 Bean 而崩溃。
   *
   * @param fileStorageProvider 文件存储提供者（可选）
   */
  public PresignedUrlController(ObjectProvider<IFileStorage> fileStorageProvider) {
    this.fileStorage = fileStorageProvider.getIfAvailable();
  }

  /**
   * 生成上传预签名 URL。
   *
   * <p>前端可凭此 PUT URL 直接上传文件到对象存储，上传完成后回调服务端确认。
   *
   * @param request 预签名请求（objectKey / expireSeconds）
   * @param userId 当前用户 ID
   * @return 预签名上传 URL
   */
  @PostMapping("/presigned-upload")
  @Operation(summary = "生成上传预签名 URL")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @AuthApiPermission(apiCodes = PermissionCodes.NEXTWIKI_FILE_UPLOAD)
  public YdszResponse<PresignedUrlResponse> generateUploadUrl(
      @Valid @RequestBody NextwikiDto.PresignedUrlRequest request,
      @RequestHeader(AuthHeaderConstants.X_USER_ID) String userId) {

    String url =
        fileStorage.generatePresignedUploadUrl(
            null,
            request.getObjectKey(),
            Duration.ofSeconds(
                request.getExpireSeconds() != null ? request.getExpireSeconds() : DEFAULT_EXPIRE_SECONDS));

    PresignedUrlResponse response = new PresignedUrlResponse();
    response.setPresignedUrl(url);
    response.setObjectKey(request.getObjectKey());
    response.setExpireSeconds(
        request.getExpireSeconds() != null ? request.getExpireSeconds() : DEFAULT_EXPIRE_SECONDS);
    response.setMethod("PUT");

    return YdszResponse.success(response);
  }

  /**
   * 生成下载预签名 URL。
   *
   * <p>前端可凭此 GET URL 直接从对象存储下载文件，无需服务端中转。
   *
   * @param request 预签名请求（objectKey / expireSeconds）
   * @param userId 当前用户 ID
   * @return 预签名下载 URL
   */
  @PostMapping("/presigned-download")
  @Operation(summary = "生成下载预签名 URL")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @AuthApiPermission(apiCodes = PermissionCodes.NEXTWIKI_FILE_DOWNLOAD)
  public YdszResponse<PresignedUrlResponse> generateDownloadUrl(
      @Valid @RequestBody NextwikiDto.PresignedUrlRequest request,
      @RequestHeader(AuthHeaderConstants.X_USER_ID) String userId) {

    String url =
        fileStorage.generatePresignedUrl(
            request.getObjectKey(),
            request.getExpireSeconds() != null ? request.getExpireSeconds() : DEFAULT_EXPIRE_SECONDS);

    PresignedUrlResponse response = new PresignedUrlResponse();
    response.setPresignedUrl(url);
    response.setObjectKey(request.getObjectKey());
    response.setExpireSeconds(
        request.getExpireSeconds() != null ? request.getExpireSeconds() : DEFAULT_EXPIRE_SECONDS);
    response.setMethod("GET");

    return YdszResponse.success(response);
  }

  /** 预签名 URL 响应。 */
  @lombok.Data
  public static class PresignedUrlResponse {
    /** 预签名 URL */
    private String presignedUrl;

    /** 对象存储键 */
    private String objectKey;

    /** 过期时间（秒） */
    private Integer expireSeconds;

    /** HTTP 方法（PUT/GET） */
    private String method;
  }
}
