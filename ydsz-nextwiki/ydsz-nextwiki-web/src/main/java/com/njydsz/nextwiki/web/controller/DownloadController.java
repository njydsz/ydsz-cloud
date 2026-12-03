package com.njydsz.nextwiki.web.controller;

import java.io.IOException;
import java.io.InputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.njydsz.common.auth.annotation.AuthApiPermission;
import com.njydsz.common.auth.constant.AuthHeaderConstants;
import com.njydsz.common.auth.constant.PermissionCodes;
import com.njydsz.common.base.api.ApiVersion;
import com.njydsz.common.core.response.YdszResponse;
import com.njydsz.common.exception.custom.BusinessException;
import com.njydsz.common.file.storage.IFileStorage;
import com.njydsz.common.safe.idempotent.annotation.Idempotent;
import com.njydsz.common.util.net.ClientIpResolver;
import com.njydsz.common.web.support.ControllerFallbackSupport;
import com.njydsz.nextwiki.domain.enums.NextwikiExceptionCode;
import com.njydsz.nextwiki.domain.vo.FileNodeVO;
import com.njydsz.nextwiki.server.metrics.NextwikiMetrics;
import com.njydsz.nextwiki.server.service.DownloadApplicationService;
import com.njydsz.nextwiki.server.service.DownloadApplicationService.DownloadContext;
import com.njydsz.nextwiki.server.service.DownloadApplicationService.SignedDownloadContext;

/**
 * 文件下载 REST API Controller。
 *
 * <p>提供文件下载能力，集成下载限流、防盗链验证、断点续传、签名 URL 等关键能力：
 *
 * <ul>
 *   <li>单文件下载：{@code POST /download/{nodeId}} - 支持 HTTP Range 断点续传
 *   <li>文件夹打包下载：{@code POST /download/folder/{folderId}} - 递归打包为 ZIP
 *   <li>签名 URL 生成：{@code POST /download/{nodeId}/signed-url} - 生成带时效/IP 绑定的下载链接
 *   <li>签名 URL 下载：{@code GET /download/signed/{sign}?expires=...} - 通过签名链接下载
 * </ul>
 *
 * <h3>核心能力</h3>
 *
 * <ul>
 *   <li>限流防盗链：每个 IP 维度的下载频率限制，超额后拒绝
 *   <li>断点续传：支持 HTTP {@code Range} 请求头，实现大文件分片下载/断点续传
 *   <li>签名 URL：生成包含 HMAC 签名的临时下载链接，可指定过期时间和绑定 IP
 *   <li>ZIP 打包：递归遍历文件夹并将所有文件打包为 ZIP 流式输出
 * </ul>
 *
 * <h3>安全与稳定性</h3>
 *
 * <ul>
 *   <li>所有接口均加 {@link Idempotent} 防重（5s TTL）
 *   <li>所有接口均加 {@link AuthApiPermission} 权限码校验（NEXTWIKI_DOWNLOAD）
 *   <li>下载限流：基于 {@link DownloadApplicationService} 实现 IP 维度的限流
 *   <li>防盗链：校验 {@code Referer} 头，拒绝外部站点直接引用
 * </ul>
 *
 * <h3>接口路径</h3>
 *
 * <pre>
 *   POST /api/nextwiki/download/{nodeId}                  - 单文件下载
 *   POST /api/nextwiki/download/folder/{folderId}         - 文件夹 ZIP 打包下载
 *   POST /api/nextwiki/download/{nodeId}/signed-url       - 生成签名 URL
 *   GET  /api/nextwiki/download/signed/{sign}?expires=... - 签名 URL 下载
 * </pre>
 *
 * <h3>架构位置</h3>
 *
 * <pre>
 *   前端 (PC Web) → ydsz-gateway → ydsz-nextwiki-web (本 Controller)
 *                                            ↓
 *                                   ydsz-nextwiki-server.DownloadApplicationService
 *                                            ↓
 *                                   ydsz-nextwiki-domain.FileNodeRepository（接口）
 *                                   ydsz-common-safe (ClientIpResolver / 限流)
 *                                   ydsz-common-file (IFileStorage 抽象)
 *                                            ↓
 *                                   ydsz-nextwiki-infra Mapper
 * </pre>
 *
 * @author ydsz-team
 * @since 26.10.01
 */
@ApiVersion("26.10.01")
@Slf4j
@RestController
@RequestMapping("/nextwiki/download")
@RequiredArgsConstructor
@Tag(name = "文件下载", description = "文件下载、签名URL生成、限流防盗链、Range 断点续传")
public class DownloadController {

  /** HTTP Range 头 "bytes=" 前缀长度 */
  private static final int RANGE_PREFIX_LENGTH = 6;

  /** 下载缓冲区大小（8KB） */
  private static final int BUFFER_SIZE = 8192;

  /** 下载应用服务（封装下载上下文准备、签名 URL 生成、限流等） */
  private final DownloadApplicationService downloadApplicationService;

  /** Micrometer 指标采集（记录下载次数） */
  private final NextwikiMetrics nextwikiMetrics;

  /** Controller 降级与参数解析支持 */
  private final ControllerFallbackSupport fallbackSupport;

  /**
   * 将指定文件夹递归打包为 ZIP 流式下载。
   *
   * <p>遍历文件夹下所有文件和子文件夹，通过 {@link ZipOutputStream} 实时打包并写入 HTTP 响应流。
   * 单个文件读取/写入失败不会中断整个打包流程，仅跳过该文件并记录日志。
   *
   * @param folderId 文件夹节点 ID
   * @param userId 当前用户 ID
   * @param response HTTP 响应对象（用于流式写入 ZIP 内容）
   */
  @Idempotent(key = "ydsz:nextwiki:DownloadController:downloadFolder:lock", ttlSeconds = 5)
  @PostMapping("/folder/{folderId}")
  @Operation(summary = "打包下载文件夹", description = "将整个文件夹打包为 ZIP 下载")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @AuthApiPermission(apiCodes = PermissionCodes.NEXTWIKI_DOWNLOAD)
  public void downloadFolder(
      @PathVariable String folderId,
      @RequestHeader(AuthHeaderConstants.X_USER_ID) String userId,
      HttpServletResponse response) {

    FileNodeVO folder = downloadApplicationService.findFolderForDownload(folderId);

    String zipName = folder.getName() + ".zip";
    setDownloadHeaders(response, zipName, "application/zip");

    Boolean packaged =
        fallbackSupport.orNull(
            () -> {
              try (ZipOutputStream zos =
                  new ZipOutputStream(response.getOutputStream(), StandardCharsets.UTF_8)) {
                downloadFolderFromFlatList(folder, zos, userId);
                zos.finish();
                zos.flush();
              }
              return Boolean.TRUE;
            },
            "[DownloadController] 文件夹打包下载失败: folderId=" + folderId);
    if (packaged == null) {
      throw new BusinessException(NextwikiExceptionCode.FILE_DOWNLOAD_FAILED);
    }

    nextwikiMetrics.recordDownload();
    log.info("[DownloadController] 文件夹打包下载: folderId={}, userId={}", folderId, userId);
  }

  /**
   * P0-2: 基于一次查询全量后代节点的文件夹打包下载（替代递归 N+1 查询）。
   *
   * <p>通过 {@link FileNodeRepository#findAllDescendants} 一次性加载全部子节点，
   * 按 {@code path} 字段在内存中组装 ZIP 目录结构，消除深层嵌套场景下的数据库往返。
   *
   * @param folder 当前处理的文件夹节点
   * @param zos ZIP 输出流
   * @param userId 当前用户 ID
   */
  private void downloadFolderFromFlatList(
      FileNodeVO folder, ZipOutputStream zos, String userId) {

    List<FileNodeVO> allDescendants;
    allDescendants = downloadApplicationService.findFolderDescendants(folder.getId());
    if (allDescendants.isEmpty()) {
      return;
    }

    String folderBasePath = folder.getPath();
    IFileStorage storage = downloadApplicationService.resolveStorageForDownload();

    for (FileNodeVO node : allDescendants) {
      String relativePath = computeRelativePath(folderBasePath, node.getPath(), node.getName());
      if (node.isFolder()) {
        fallbackSupport.orNull(
            () -> {
              zos.putNextEntry(new ZipEntry(relativePath + "/"));
              zos.closeEntry();
              return Boolean.TRUE;
            },
            "[DownloadController] 添加目录条目失败: " + relativePath);
      } else {
        fallbackSupport.orNull(
            () -> {
              zos.putNextEntry(new ZipEntry(relativePath));
              if (storage != null && node.getStorageKey() != null) {
                try (InputStream is =
                    storage.downloadAsStream(node.getBucketName(), node.getStorageKey())) {
                  is.transferTo(zos);
                }
              }
              zos.closeEntry();
              return Boolean.TRUE;
            },
            "[DownloadController] 添加文件条目失败: " + relativePath);
      }
    }
  }

  /**
   * 根据节点完整路径和根文件夹路径计算 ZIP 内部相对路径。
   *
   * @param rootPath 根文件夹的 path
   * @param nodePath 节点的完整 path
   * @param nodeName 节点名称（兜底拼接）
   * @return ZIP 条目相对路径
   */
  private String computeRelativePath(String rootPath, String nodePath, String nodeName) {
    if (nodePath == null || nodePath.isEmpty() || rootPath == null || rootPath.equals(nodePath)) {
      return nodeName;
    }
    if (nodePath.startsWith(rootPath + "/")) {
      return nodePath.substring(rootPath.length() + 1);
    }
    return nodePath.replaceFirst(".*/", "") ;
  }

  /**
   * 下载文件（支持 HTTP Range 断点续传）。
   *
   * <p>根据请求是否携带 {@code Range} 头走两条路径：
   *
   * <ul>
   *   <li>有 Range 头 → 调用 {@link #handleRangeDownload} 返回 206 Partial Content
   *   <li>无 Range 头 → 走全量下载路径
   * </ul>
   *
   * <p>下载前会通过 {@link DownloadApplicationService#prepareDownload} 校验限流与权限。
   *
   * @param nodeId 文件节点 ID
   * @param userId 当前用户 ID
   * @param request HTTP 请求
   * @param response HTTP 响应（用于写入文件流）
   */
  @Idempotent(key = "ydsz:nextwiki:DownloadController:download:lock", ttlSeconds = 5)
  @PostMapping("/{nodeId}")
  @Operation(summary = "下载文件", description = "支持断点续传（Range 请求），下载前校验限流和防盗链")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @AuthApiPermission(apiCodes = PermissionCodes.NEXTWIKI_DOWNLOAD)
  public void download(
      @PathVariable String nodeId,
      @RequestHeader(AuthHeaderConstants.X_USER_ID) String userId,
      HttpServletRequest request,
      HttpServletResponse response) {

    String ip = getClientIp(request);

    DownloadContext context = downloadApplicationService.prepareDownload(nodeId, userId, ip);
    IFileStorage storage = context.getStorage();
    if (storage == null) {
      throw new BusinessException(NextwikiExceptionCode.FILE_STORAGE_NOT_CONFIGURED);
    }

    FileNodeVO node = context.getNode();

    // P0-3: 支持 HTTP Range 断点续传
    String rangeHeader = request.getHeader("Range");
    boolean downloadServed = true;
    if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
      downloadServed = handleRangeDownload(storage, node, rangeHeader, response);
    } else {
      setDownloadHeaders(response, node.getName(), node.getMimeType());
      if (node.getSize() != null) {
        response.setHeader(HttpHeaders.CONTENT_LENGTH, String.valueOf(node.getSize()));
      }
      response.setHeader(HttpHeaders.ACCEPT_RANGES, "bytes");
      storage.download(node.getBucketName(), node.getStorageKey(), response);
    }

    // 仅在实际发出文件内容后计数；416 拒绝路径不计入下载指标
    if (downloadServed) {
      nextwikiMetrics.recordDownload();
    }
    log.info(
        "[DownloadController] 文件下载: nodeId={}, userId={}, ip={}, range={}",
        nodeId,
        userId,
        ip,
        rangeHeader);
  }

  /**
   * 处理 HTTP Range 请求，实现断点续传 / 分片下载。
   *
   * <p>解析 {@code bytes=start-end} 格式的 Range 头，将文件指定区间的内容写入响应。 异常情况（如 start > end / start 越界）返回 416
   * Requested Range Not Satisfiable。
   *
   * @param storage 文件存储抽象
   * @param node 文件节点（含 size / storageKey / mimeType 等）
   * @param rangeHeader HTTP Range 头（含 {@code bytes=} 前缀）
   * @param response HTTP 响应
   */
  private boolean handleRangeDownload(
      IFileStorage storage, FileNodeVO node, String rangeHeader, HttpServletResponse response) {
    long fileSize = node.getSize() != null ? node.getSize() : 0;
    String rangeValue = rangeHeader.substring(RANGE_PREFIX_LENGTH); // strip "bytes="
    String[] parts = rangeValue.split("-");
    String startValue = parts.length > 0 ? parts[0].trim() : "";
    String endValue = parts.length > 1 ? parts[1].trim() : "";
    boolean endProvided = parts.length > 1 && !endValue.isEmpty();
    long parsedStart = fallbackSupport.parseLong(startValue, Long.MIN_VALUE);
    long parsedEnd = fallbackSupport.parseLong(endValue, Long.MIN_VALUE);
    if (parsedStart == Long.MIN_VALUE || (endProvided && parsedEnd == Long.MIN_VALUE)) {
      // 预期行为：Range 头格式非法时返回 416（RFC 7233），非异常场景，无需日志
      response.setStatus(HttpServletResponse.SC_REQUESTED_RANGE_NOT_SATISFIABLE);
      return false;
    }
    long start = parsedStart;
    long end = endProvided ? parsedEnd : fileSize - 1;
    if (start > end || start >= fileSize) {
      response.setHeader(HttpHeaders.CONTENT_RANGE, "bytes */" + fileSize);
      response.setStatus(HttpServletResponse.SC_REQUESTED_RANGE_NOT_SATISFIABLE);
      return false;
    }
    if (end >= fileSize) {
      end = fileSize - 1;
    }
    long contentLength = end - start + 1;
    final long rangeStart = start;
    response.setStatus(HttpServletResponse.SC_PARTIAL_CONTENT);
    response.setHeader(HttpHeaders.CONTENT_RANGE, "bytes " + start + "-" + end + "/" + fileSize);
    response.setHeader(HttpHeaders.ACCEPT_RANGES, "bytes");
    response.setHeader(HttpHeaders.CONTENT_LENGTH, String.valueOf(contentLength));
    setDownloadHeaders(response, node.getName(), node.getMimeType());
    Boolean downloaded =
        fallbackSupport.orNull(
            () -> {
              try (InputStream is =
                  storage.downloadAsStream(node.getBucketName(), node.getStorageKey())) {
                // P0-5: InputStream.skip 不保证一次跳过指定字节数（可能返回更小值），
                // 使用循环跳过确保大文件 Range 下载不丢字节
                skipFully(is, rangeStart);
                long remaining = contentLength;
                byte[] buffer = new byte[BUFFER_SIZE];
                while (remaining > 0) {
                  int toRead = (int) Math.min(buffer.length, remaining);
                  int read = is.read(buffer, 0, toRead);
                  if (read == -1) {
                    break;
                  }
                  response.getOutputStream().write(buffer, 0, read);
                  remaining -= read;
                }
                response.getOutputStream().flush();
                return Boolean.TRUE;
              }
            },
            "[DownloadController] Range 下载失败: nodeId=" + node.getId());
    if (downloaded == null) {
      throw new BusinessException(NextwikiExceptionCode.FILE_DOWNLOAD_FAILED);
    }
    return true;
  }

  /**
   * 循环跳过指定字节数（处理 {@link InputStream#skip} 不保证一次跳够的问题）。
   *
   * <p>单次 skip 可能返回 0 或小于请求的字节数（尤其网络流/自定义流实现）， 循环直至跳够或在 EOF 处停止。
   *
   * @param is 输入流
   * @param bytes 需要跳过的字节数
   * @throws java.io.IOException 读取失败时抛出
   */
  private void skipFully(InputStream is, long bytes) throws IOException {
    long remaining = bytes;
    while (remaining > 0) {
      long skipped = is.skip(remaining);
      if (skipped > 0) {
        remaining -= skipped;
      } else if (is.read() == -1) {
        // 已到 EOF，跳过结束
        return;
      } else {
        // skip 返回 0 但读到一个字节，消耗该字节继续
        remaining--;
      }
    }
  }

  /**
   * 生成带时效和 IP 绑定的签名下载 URL。
   *
   * <p>URL 包含 HMAC 签名，访问时校验：
   *
   * <ul>
   *   <li>签名是否合法（防篡改）
   *   <li>是否在有效期内（{@code expires}）
   *   <li>客户端 IP 是否匹配（防链接外传）
   * </ul>
   *
   * @param nodeId 文件节点 ID
   * @param userId 当前用户 ID
   * @param request HTTP 请求（用于获取客户端 IP）
   * @return 统一响应结果，data 为签名 URL 字符串
   */
  @Idempotent(key = "ydsz:nextwiki:DownloadController:generateSignedUrl:lock", ttlSeconds = 5)
  @PostMapping("/{nodeId}/signed-url")
  @Operation(summary = "生成签名下载URL", description = "生成带时效性和IP绑定的签名下载链接")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @AuthApiPermission(apiCodes = PermissionCodes.NEXTWIKI_DOWNLOAD)
  public YdszResponse<String> generateSignedUrl(
      @PathVariable String nodeId,
      @RequestHeader(AuthHeaderConstants.X_USER_ID) String userId,
      HttpServletRequest request) {

    String ip = getClientIp(request);
    String signedUrl = downloadApplicationService.generateSignedUrl(nodeId, userId, ip);

    log.info("[DownloadController] 生成签名URL: nodeId={}, userId={}", nodeId, userId);
    return YdszResponse.success(signedUrl);
  }

  /**
   * 通过签名 URL 下载文件（公开接口，无需登录）。
   *
   * <p>校验签名的合法性、有效期、IP 绑定后，将文件流式写入 HTTP 响应。 用于对接外部系统（IM 机器人、邮件附件链接等）安全分发文件。
   *
   * @param sign 签名片段（URL 路径段）
   * @param expireTime 过期时间戳（毫秒）
   * @param request HTTP 请求
   * @param response HTTP 响应
   */
  @GetMapping("/signed/{sign}")
  @Operation(summary = "通过签名URL下载文件")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @AuthApiPermission(apiCodes = PermissionCodes.NEXTWIKI_DOWNLOAD)
  public void downloadBySignedUrl(
      @PathVariable String sign,
      @RequestParam("expires") long expireTime,
      HttpServletRequest request,
      HttpServletResponse response) {

    SignedDownloadContext context =
        downloadApplicationService.resolveSignedDownload(sign, expireTime);
    IFileStorage storage = context.getStorage();
    if (storage == null) {
      throw new BusinessException(NextwikiExceptionCode.FILE_STORAGE_NOT_CONFIGURED);
    }

    String storageKey = context.getStorageKey();
    String fileName = extractFileNameFromStorageKey(storageKey);
    setDownloadHeaders(response, fileName, MediaType.APPLICATION_OCTET_STREAM_VALUE);

    Boolean downloaded =
        fallbackSupport.orNull(
            () -> {
              try (InputStream is = storage.downloadAsStream(null, storageKey)) {
                is.transferTo(response.getOutputStream());
                response.getOutputStream().flush();
              }
              return Boolean.TRUE;
            },
            "[DownloadController] 签名URL下载失败: sign=" + sign);
    if (downloaded == null) {
      throw new BusinessException(NextwikiExceptionCode.FILE_DOWNLOAD_FAILED);
    }

    log.info("[DownloadController] 签名URL下载: sign={}", sign);
  }

  // ==================== 私有方法（HTTP 层处理） ====================

  /**
   * 解析客户端真实 IP。
   *
   * <p>统一使用 common-safe 模块的 {@link ClientIpResolver} 解析。
   *
   * @param request HTTP 请求
   * @return 客户端 IP
   */
  private String getClientIp(HttpServletRequest request) {
    return ClientIpResolver.getClientIp(request);
  }

  /**
   * 设置下载响应头（{@code Content-Disposition} + {@code Content-Type}）。
   *
   * <p>采用双形式文件名（普通 + RFC 5987 {@code filename*}）以兼容主流浏览器。
   *
   * @param response HTTP 响应
   * @param fileName 文件名（用于 {@code Content-Disposition}，可包含中文）
   * @param mimeType MIME 类型（可空，空时使用 {@code application/octet-stream}）
   */
  private void setDownloadHeaders(HttpServletResponse response, String fileName, String mimeType) {
    String encodedName =
        URLEncoder.encode(fileName != null ? fileName : "download", StandardCharsets.UTF_8)
            .replace("+", "%20");
    response.setHeader(
        HttpHeaders.CONTENT_DISPOSITION,
        "attachment; filename=\"" + encodedName + "\"; filename*=UTF-8''" + encodedName);
    response.setContentType(mimeType != null ? mimeType : MediaType.APPLICATION_OCTET_STREAM_VALUE);
  }

  /**
   * 从 storageKey 中提取文件名。
   *
   * <p>取路径最后一段；空字符串或 null 时返回默认 {@code download}。
   *
   * @param storageKey 对象存储的 key 路径
   * @return 文件名
   */
  private String extractFileNameFromStorageKey(String storageKey) {
    if (storageKey == null || storageKey.isEmpty()) {
      return "download";
    }
    int lastSlash = storageKey.lastIndexOf('/');
    String name = lastSlash >= 0 ? storageKey.substring(lastSlash + 1) : storageKey;
    return name.isEmpty() ? "download" : name;
  }
}
