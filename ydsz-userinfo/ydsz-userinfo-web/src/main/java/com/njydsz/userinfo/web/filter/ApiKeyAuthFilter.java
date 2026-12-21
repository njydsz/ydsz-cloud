package com.njydsz.userinfo.web.filter;

import java.io.IOException;
import java.util.List;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import com.njydsz.common.core.response.YdszResponse;
import com.njydsz.common.exception.custom.BusinessException;
import com.njydsz.common.json.YdszJson;
import com.njydsz.common.locales.util.I18n;
import com.njydsz.userinfo.domain.enums.UserInfoExceptionCode;
import com.njydsz.userinfo.domain.vo.ApiKeyVO;
import com.njydsz.userinfo.server.service.ApiKeyService;

/**
 * API Key 认证过滤器（P1-2 API Key 授权体系）。
 *
 * <p>对 {@code /api/apikey/verify} 等需要 API Key 认证的路径进行认证。
 * 认证流程：
 *
 * <ol>
 *   <li>从 Authorization 请求头提取 Bearer Token</li>
 *   <li>判断 Token 是否以 {@code ak_} 前缀开头（API Key 专属标识）</li>
 *   <li>调用 {@link ApiKeyService#validateKey} 验证有效性</li>
 *   <li>验证通过后将 ApiKeyVO 注入 Request Attribute，供后续使用</li>
 * </ol>
 *
 * <p><b>优先级：</b>{@link Ordered#HIGHEST_PRECEDENCE} + 40，在 ApiSignatureFilter 之后执行，
 * 避免与内部调用签名校验冲突。
 *
 * <p><b>使用方式：</b>
 *
 * <pre>
 * curl -H "Authorization: Beara kay_xxxxxxxxxxxx" https://api.example.com/api/some-endpoint
 * </pre>
 *
 * <p><b>安全设计：</b>
 *
 * <ul>
 *   <li>仅当 Authorization 头以 {@code ak_} 前缀开头时才进行 API Key 认证</li>
 *   <li>验证失败返回 401 JSON 标准错误响应</li>
 *   <li>非 {@code ak_} 前缀的 Token 跳过此过滤器（由其他认证过滤器处理）</li>
 * </ul>
 *
 * @author ydsz-team
 * @since 26.09.07
 * 业务特异过滤器（YDIZ-ARCH-004 例外）：ydsz 专有 API Key 校验（DB-backed ak_ <REDACTED>），不可下沉至 common-safe。Order=HIGHEST_PRECEDENCE+40。
 */
@Slf4j
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 40)
@RequiredArgsConstructor
public class ApiKeyAuthFilter extends OncePerRequestFilter {

  /** API Key 前缀标识 */
  private static final String API_KEY_PREFIX = "ak_";

  /** Authorization 请求头前缀 */
  private static final String BEARER_PREFIX = "Bearer ";

  /** Bearer 前缀长度 */
  private static final int BEARER_PREFIX_LENGTH = 7;

  /** API Key 在 Request Attribute 中的 Key */
  public static final String API_KEY_ATTRIBUTE = "CURRENT_API_KEY";

  /** 无需 API Key 认证的路径 */
  private static final List<String> EXCLUDE_PATHS = List.of(
      "/api/apikey",      // API Key 管理端点本身（通过 Session 认证）
      "/api/auth",        // 认证端点
      "/actuator",
      "/swagger-ui",
      "/v3/api-docs"
  );

  private final ApiKeyService apiKeyService;

  @Override
  protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
      FilterChain filterChain) throws ServletException, IOException {
    String authorization = request.getHeader("Authorization");

    // 判断是否为 API Key 认证（以 Bearer ak_ 开头）
    if (authorization != null && authorization.startsWith(BEARER_PREFIX)) {
      String token = authorization.substring(BEARER_PREFIX_LENGTH);
      if (token.startsWith(API_KEY_PREFIX)) {
        // 需要进行 API Key 认证
        try {
          ApiKeyVO apiKey = apiKeyService.validateKey(token);
          request.setAttribute(API_KEY_ATTRIBUTE, apiKey);
        } catch (BusinessException e) {
          // 鉴权类失败（无效 / 已禁用 / 已过期）：回 401，使用固定文案，不回显内部细节
          log.warn("API Key 认证失败: {}", e.getMessage());
          writeUnauthorizedResponse(response);
          return;
        } catch (Exception e) {
          // 基础设施故障（Redis / DB 不可用等）不得报为认证失败：
          // 否则会掩盖根因并把内部异常消息泄露给客户端。回 503，交运维告警。
          log.error("API Key 校验服务异常，暂无法完成认证", e);
          writeServiceUnavailableResponse(response);
          return;
        }
      }
    }

    filterChain.doFilter(request, response);
  }

  @Override
  protected boolean shouldNotFilter(HttpServletRequest request) {
    String path = request.getRequestURI();
    return EXCLUDE_PATHS.stream().anyMatch(path::startsWith);
  }

  /**
   * 写入 401 响应（API Key 鉴权失败）。
   *
   * <p>26.11.06 安全修正：不再回显底层异常消息（{@code e.getMessage()} 可能含 SQL、
   * Redis key、堆栈片段等内部信息），统一使用 i18n 固定文案。
   *
   * @param response HTTP 响应
   * @throws IOException 写响应失败
   */
  private void writeUnauthorizedResponse(HttpServletResponse response) throws IOException {
    response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
    response.setContentType("application/json;charset=UTF-8");
    YdszResponse<Void> errorResponse =
        YdszResponse.error(
            UserInfoExceptionCode.API_KEY_INVALID.getCode(),
            I18n.message("userinfo.apikey.invalid"));
    response.getWriter().write(YdszJson.toJson(errorResponse));
  }

  /**
   * 写入 503 响应（认证依赖的基础设施故障）。
   *
   * @param response HTTP 响应
   * @throws IOException 写响应失败
   */
  private void writeServiceUnavailableResponse(HttpServletResponse response) throws IOException {
    response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
    response.setContentType("application/json;charset=UTF-8");
    YdszResponse<Void> errorResponse =
        YdszResponse.error(
            UserInfoExceptionCode.API_KEY_INVALID.getCode(),
            I18n.message("userinfo.apikey.service.unavailable"));
    response.getWriter().write(YdszJson.toJson(errorResponse));
  }
}
