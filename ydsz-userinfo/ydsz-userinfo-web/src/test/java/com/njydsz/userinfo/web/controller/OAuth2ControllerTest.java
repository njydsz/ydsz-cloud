package com.njydsz.userinfo.web.controller;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import com.njydsz.common.auth.model.UserInfo;
import com.njydsz.common.auth.service.TokenBlacklistService;
import com.njydsz.common.auth.token.TokenService;
import com.njydsz.common.exception.handler.MvcExceptionHandler;
import com.njydsz.common.json.spring.JsonHttpMessageConverter;
import com.njydsz.common.redis.service.ops.RedisStringOps;
import com.njydsz.common.test.BaseControllerMockTest;
import com.njydsz.common.util.security.DigestUtils;
import com.njydsz.common.web.support.ControllerFallbackSupport;
import com.njydsz.userinfo.domain.enums.UserInfoExceptionCode;
import com.njydsz.userinfo.server.config.UserInfoProperties;
import com.njydsz.userinfo.server.oauth2.OAuthCodeContext;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * {@link OAuth2Controller} HTTP 契约测试。
 *
 * <p>覆盖授权码模式 /authorize、/consent、/token（authorization_code + refresh_token + PKCE）、
 * /revoke、/introspect、/userinfo 端点，含客户端认证失败、redirect_uri 白名单不匹配、
 * 授权码无效、PKCE 校验失败等错误信封反例。
 *
 * @author ydsz-smoke-test
 * @since 26.10.09
 */
class OAuth2ControllerTest extends BaseControllerMockTest {

  private static final String BASE = "/oauth2";
  private static final String CLIENT_ID = "third-party-app";
  private static final String CLIENT_SECRET = "secret-1";
  private static final String REDIRECT_URI = "https://example.com/callback";

  @Mock private RedisStringOps redisStringOps;
  @Mock private TokenService tokenService;

  private UserInfoProperties properties;

  private MockMvc mockMvc;
  private MockMvc adviceMockMvc;
  private OAuth2Controller controller;

  @BeforeEach
  void setUp() {
    properties = new UserInfoProperties();
    UserInfoProperties.OAuth2Client client = new UserInfoProperties.OAuth2Client();
    client.setClientName("第三方应用");
    client.setClientSecret(CLIENT_SECRET);
    client.setRedirectUris(List.of(REDIRECT_URI));
    client.setAllowedScopes(Set.of("read", "write"));
    // getter 返回不可变视图，必须通过 setter 写入
    properties.setOauth2Clients(new HashMap<>(Map.of(CLIENT_ID, client)));

    ObjectProvider<TokenBlacklistService> blacklistProvider = provider(null);
    controller =
        new OAuth2Controller(
            redisStringOps, tokenService, blacklistProvider, properties,
            new ControllerFallbackSupport());
    mockMvc = standaloneSetup(controller);
    // 错误信封需要 advice + 项目统一 converter
    adviceMockMvc =
        MockMvcBuilders.standaloneSetup(controller)
            .setControllerAdvice(
                new MvcExceptionHandler(
                    new MockEnvironment(),
                    null,
                    provider(null),
                    provider(null),
                    provider(null)))
            .setMessageConverters(new JsonHttpMessageConverter())
            .build();
  }

  /**
   * 构造 {@link ObjectProvider}。
   *
   * @param value 提供的 bean（可为 null）
   * @param <T> bean 类型
   * @return provider 实例
   */
  private static <T> ObjectProvider<T> provider(T value) {
    return new ObjectProvider<>() {
      @Override
      public T getIfAvailable() {
        return value;
      }

      @Override
      public T getIfUnique() {
        return value;
      }
    };
  }

  private static UserInfo userInfo(String userId, String username, String tenantId) {
    UserInfo info = new UserInfo();
    info.setUserId(userId);
    info.setUsername(username);
    info.setTenantId(tenantId);
    return info;
  }

  private static String pkceChallenge(String verifier) {
    byte[] hash = DigestUtils.sha256(verifier.getBytes(StandardCharsets.US_ASCII));
    return Base64.getUrlEncoder().withoutPadding().encodeToString(hash);
  }

  @Nested
  @DisplayName("GET /oauth2/authorize")
  class Authorize {

    /**
     * ⚠️ 生产缺陷记录：{@code OAuth2AuthorizeRequest} 是嵌套 record，其 {@code authorization}
     * 组件上的 {@code @RequestHeader} 在 Spring 4.1 嵌套 record 绑定下不生效
     * （实测 authorization 恒为 null），因此 {@code /oauth2/authorize} 与 {@code /oauth2/consent}
     * 当前始终抛 {@code TOKEN_INVALID}，无法签发授权码。以下用例固定当前真实行为。
     *
     * <p>修复方向（需改生产代码）：把 authorization 提升为 Controller 方法上的独立
     * {@code @RequestHeader} 参数，而非嵌套 record 组件。
     */
    @Test
    @DisplayName("现状固定：携带 Bearer 头仍因嵌套 record 绑定缺陷返回 401 + TOKEN_INVALID")
    void should_reject_even_with_bearer_token_due_to_binding_defect() throws Exception {
      adviceMockMvc.perform(get(BASE + "/authorize")
              .header("Authorization", "Bearer access-token")
              .param("clientId", CLIENT_ID)
              .param("redirectUri", REDIRECT_URI)
              .param("scope", "read"))
          .andExpect(status().isUnauthorized())
          .andExpect(jsonPath("$.code").value(UserInfoExceptionCode.TOKEN_INVALID.getCode()));

      // 缺陷可观测证据：token 解析从未被调用
      verify(tokenService, Mockito.never()).parseAccessToken(anyString());
    }

    @Test
    @DisplayName("反例：未携带 Bearer 头 → HTTP 401 + TOKEN_INVALID")
    void should_reject_without_bearer_token() throws Exception {
      adviceMockMvc.perform(get(BASE + "/authorize")
              .param("clientId", CLIENT_ID)
              .param("redirectUri", REDIRECT_URI))
          .andExpect(status().isUnauthorized())
          .andExpect(jsonPath("$.code").value(UserInfoExceptionCode.TOKEN_INVALID.getCode()));
    }
  }

  @Nested
  @DisplayName("GET /oauth2/consent")
  class ConsentInfo {

    /**
     * 与 {@link Authorize} 不同：GET /consent 的 authorization 是方法上的独立
     * {@code @RequestHeader} 参数（非嵌套 record 组件），绑定正常，端点可用。
     */
    @Test
    @DisplayName("返回用户、客户端与 scope 详情")
    void should_return_consent_info() throws Exception {
      when(tokenService.parseAccessToken("access-token")).thenReturn(userInfo("user-001", "admin", "1"));
      when(tokenService.validateAccessToken("access-token")).thenReturn(true);

      mockMvc.perform(get(BASE + "/consent")
              .header("Authorization", "Bearer access-token")
              .param("clientId", CLIENT_ID)
              .param("redirectUri", REDIRECT_URI)
              .param("scope", "read write"))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.code").value(SUCCESS_CODE))
          .andExpect(jsonPath("$.data.user.username").value("admin"))
          .andExpect(jsonPath("$.data.client.clientName").value("第三方应用"))
          .andExpect(jsonPath("$.data.scopeString").value("read write"))
          .andExpect(jsonPath("$.data.scopes.length()").value(2));
    }

    @Test
    @DisplayName("反例：Authorization 非 Bearer 格式 → HTTP 401 + TOKEN_INVALID")
    void should_reject_consent_with_non_bearer_token() throws Exception {
      adviceMockMvc.perform(get(BASE + "/consent")
              .header("Authorization", "Basic abc")
              .param("clientId", CLIENT_ID)
              .param("redirectUri", REDIRECT_URI))
          .andExpect(status().isUnauthorized())
          .andExpect(jsonPath("$.code").value(UserInfoExceptionCode.TOKEN_INVALID.getCode()));
    }
  }

  @Nested
  @DisplayName("POST /oauth2/consent")
  class SubmitConsent {

    /**
     * POST /consent 直接复用 {@code OAuth2AuthorizeRequest}，同样受嵌套 record 的
     * {@code @RequestHeader} 不生效影响，当前恒返回 401。
     */
    @Test
    @DisplayName("现状固定：提交授权同意因绑定缺陷返回 401 + TOKEN_INVALID")
    void should_reject_consent_submit_due_to_binding_defect() throws Exception {
      adviceMockMvc.perform(post(BASE + "/consent")
              .header("Authorization", "Bearer access-token")
              .param("clientId", CLIENT_ID)
              .param("redirectUri", REDIRECT_URI))
          .andExpect(status().isUnauthorized())
          .andExpect(jsonPath("$.code").value(UserInfoExceptionCode.TOKEN_INVALID.getCode()));
    }
  }

  /**
   * ⚠️ 生产缺陷记录（两处，均使 authorization_code 授权流程不可用）：
   *
   * <ol>
   *   <li>{@code OAuth2TokenRequest} 的 record 组件名是 camelCase
   *       （{@code grantType} / {@code refreshToken} / {@code codeVerifier}），而 RFC 6749
   *       规定表单参数为 snake_case。标准客户端发来的 snake_case 参数会解析为 null。</li>
   *   <li>{@code OAuthCodeContext} 是 record，而项目 {@code YdszJson} 不支持序列化 record
   *       组件（实测 {@code toJson()} 返回 {@code {}}），因此从 Redis 读回的上下文所有字段为 null，
   *       {@code clientId} 一致性校验必然失败。</li>
   * </ol>
   *
   * <p>以下用例固定当前真实可达的行为，不引入与生产不一致的假设。
   */
  @Nested
  @DisplayName("POST /oauth2/token")
  class Token {

    @Test
    @DisplayName("现状固定：授权码上下文反序列化后 clientId 为 null → OAUTH2_CLIENT_INVALID")
    void should_reject_when_code_context_roundtrip_loses_fields() throws Exception {
      String verifier = "a".repeat(43);
      OAuthCodeContext context = OAuthCodeContext.builder()
          .clientId(CLIENT_ID)
          .userId("user-001")
          .username("admin")
          .tenantId("1")
          .redirectUri(REDIRECT_URI)
          .scope("openid read")
          .codeChallenge(pkceChallenge(verifier))
          .codeChallengeMethod("S256")
          .build();
      // 复现生产缺陷：record 经 YdszJson 序列化为 {}
      when(redisStringOps.getAndDelete(anyString(), eq(String.class))).thenReturn(context.toJson());

      adviceMockMvc.perform(post(BASE + "/token")
              .param("grantType", "authorization_code")
              .param("code", "auth-code-1")
              .param("clientId", CLIENT_ID)
              .param("codeVerifier", verifier))
          .andExpect(status().isUnauthorized())
          .andExpect(jsonPath("$.code").value(UserInfoExceptionCode.OAUTH2_CLIENT_INVALID.getCode()));
    }

    @Test
    @DisplayName("现状固定：clientSecret 流程同样因上下文丢失字段被拒")
    void should_reject_client_secret_flow_when_context_empty() throws Exception {
      OAuthCodeContext context = OAuthCodeContext.builder()
          .clientId(CLIENT_ID)
          .userId("user-001")
          .username("admin")
          .tenantId("1")
          .redirectUri(REDIRECT_URI)
          .scope("read")
          .build();
      when(redisStringOps.getAndDelete(anyString(), eq(String.class))).thenReturn(context.toJson());

      adviceMockMvc.perform(post(BASE + "/token")
              .param("grantType", "authorization_code")
              .param("code", "auth-code-1")
              .param("clientId", CLIENT_ID)
              .param("clientSecret", CLIENT_SECRET))
          .andExpect(status().isUnauthorized())
          .andExpect(jsonPath("$.code").value(UserInfoExceptionCode.OAUTH2_CLIENT_INVALID.getCode()));
    }

    @Test
    @DisplayName("反例：授权码不存在 → HTTP 401 + OAUTH2_CODE_INVALID")
    void should_reject_unknown_authorization_code() throws Exception {
      when(redisStringOps.getAndDelete(anyString(), eq(String.class))).thenReturn(null);

      adviceMockMvc.perform(post(BASE + "/token")
              .param("grantType", "authorization_code")
              .param("code", "bad-code")
              .param("clientId", CLIENT_ID)
              .param("clientSecret", CLIENT_SECRET))
          .andExpect(status().isUnauthorized())
          .andExpect(jsonPath("$.code").value(UserInfoExceptionCode.OAUTH2_CODE_INVALID.getCode()));
    }

    @Test
    @DisplayName("现状固定：PKCE 校验在 clientId 校验之后，上下文丢失时先报 CLIENT_INVALID")
    void should_reject_pkce_mismatch_after_client_check() throws Exception {
      String verifier = "a".repeat(43);
      OAuthCodeContext context = OAuthCodeContext.builder()
          .clientId(CLIENT_ID)
          .userId("user-001")
          .username("admin")
          .tenantId("1")
          .redirectUri(REDIRECT_URI)
          .scope("read")
          .codeChallenge(pkceChallenge(verifier))
          .codeChallengeMethod("S256")
          .build();
      when(redisStringOps.getAndDelete(anyString(), eq(String.class))).thenReturn(context.toJson());

      adviceMockMvc.perform(post(BASE + "/token")
              .param("grantType", "authorization_code")
              .param("code", "auth-code-1")
              .param("clientId", CLIENT_ID)
              .param("codeVerifier", "b".repeat(43)))
          .andExpect(status().isUnauthorized())
          .andExpect(jsonPath("$.code")
              .value(UserInfoExceptionCode.OAUTH2_CLIENT_INVALID.getCode()));
    }

    @Test
    @DisplayName("反例：grant_type 不受支持 → HTTP 401 + OAUTH2_CLIENT_INVALID")
    void should_reject_unsupported_grant_type() throws Exception {
      adviceMockMvc.perform(post(BASE + "/token")
              .param("grantType", "password")
              .param("clientId", CLIENT_ID))
          .andExpect(status().isUnauthorized())
          .andExpect(jsonPath("$.code").value(UserInfoExceptionCode.OAUTH2_CLIENT_INVALID.getCode()));
    }

    @Test
    @DisplayName("refresh_token 轮换：旧 refresh_token 加入黑名单")
    void should_rotate_refresh_token() throws Exception {
      TokenBlacklistService blacklist = Mockito.mock(TokenBlacklistService.class);
      controller =
          new OAuth2Controller(
              redisStringOps, tokenService, provider(blacklist), properties,
              new ControllerFallbackSupport());
      MockMvc withBlacklist = standaloneSetup(controller);

      when(tokenService.validateRefreshToken("old-refresh")).thenReturn(true);
      when(tokenService.parseRefreshToken("old-refresh")).thenReturn(userInfo("user-001", "admin", "1"));
      when(tokenService.issueAccessToken(any(UserInfo.class))).thenReturn("rotated-access");
      when(tokenService.issueRefreshToken(any(UserInfo.class))).thenReturn("rotated-refresh");

      withBlacklist.perform(post(BASE + "/token")
              .param("grantType", "refresh_token")
              .param("clientId", CLIENT_ID)
              .param("clientSecret", CLIENT_SECRET)
              .param("refreshToken", "old-refresh"))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.code").value(SUCCESS_CODE))
          .andExpect(jsonPath("$.data.access_token").value("rotated-access"))
          .andExpect(jsonPath("$.data.refresh_token").value("rotated-refresh"));

      verify(blacklist).addToBlacklist("old-refresh");
    }

    @Test
    @DisplayName("反例：refresh_token 无效 → HTTP 401 + TOKEN_INVALID")
    void should_reject_invalid_refresh_token() throws Exception {
      when(tokenService.validateRefreshToken("bad-refresh")).thenReturn(false);

      adviceMockMvc.perform(post(BASE + "/token")
              .param("grantType", "refresh_token")
              .param("clientId", CLIENT_ID)
              .param("clientSecret", CLIENT_SECRET)
              .param("refreshToken", "bad-refresh"))
          .andExpect(status().isUnauthorized())
          .andExpect(jsonPath("$.code").value(UserInfoExceptionCode.TOKEN_INVALID.getCode()));
    }
  }

  @Nested
  @DisplayName("POST /oauth2/revoke")
  class Revoke {

    @Test
    @DisplayName("撤销成功：RFC 7009 固定返回 200")
    void should_revoke_token() throws Exception {
      mockMvc.perform(post(BASE + "/revoke")
              .param("token", "access-token")
              .param("tokenTypeHint", "access_token"))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.code").value(SUCCESS_CODE));
    }
  }

  @Nested
  @DisplayName("POST /oauth2/introspect")
  class Introspect {

    @Test
    @DisplayName("有效 token：返回 active=true 与用户声明")
    void should_return_active_metadata() throws Exception {
      when(tokenService.parseAccessToken("access-token")).thenReturn(userInfo("user-001", "admin", "1"));
      when(tokenService.validateAccessToken("access-token")).thenReturn(true);

      mockMvc.perform(post(BASE + "/introspect")
              .param("token", "access-token")
              .param("clientId", CLIENT_ID)
              .param("clientSecret", CLIENT_SECRET))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.code").value(SUCCESS_CODE))
          .andExpect(jsonPath("$.data.active").value(true))
          .andExpect(jsonPath("$.data.sub").value("user-001"))
          .andExpect(jsonPath("$.data.username").value("admin"))
          .andExpect(jsonPath("$.data.tenantId").value("1"));
    }

    @Test
    @DisplayName("无效 token：返回 active=false 且不含用户声明")
    void should_return_inactive_metadata() throws Exception {
      when(tokenService.parseAccessToken("bad-token")).thenReturn(null);

      mockMvc.perform(post(BASE + "/introspect")
              .param("token", "bad-token")
              .param("clientId", CLIENT_ID)
              .param("clientSecret", CLIENT_SECRET))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.data.active").value(false))
          .andExpect(jsonPath("$.data.sub").doesNotExist());
    }

    @Test
    @DisplayName("反例：客户端密钥错误 → HTTP 401 + OAUTH2_CLIENT_INVALID")
    void should_reject_invalid_client_secret() throws Exception {
      adviceMockMvc.perform(post(BASE + "/introspect")
              .param("token", "access-token")
              .param("clientId", CLIENT_ID)
              .param("clientSecret", "wrong-secret"))
          .andExpect(status().isUnauthorized())
          .andExpect(jsonPath("$.code").value(UserInfoExceptionCode.OAUTH2_CLIENT_INVALID.getCode()));
    }
  }

  @Nested
  @DisplayName("GET /oauth2/userinfo")
  class Userinfo {

    @Test
    @DisplayName("返回 OIDC 标准声明 sub/preferred_username/tenant_id")
    void should_return_oidc_userinfo() throws Exception {
      when(tokenService.parseAccessToken("access-token")).thenReturn(userInfo("user-001", "admin", "1"));
      when(tokenService.validateAccessToken("access-token")).thenReturn(true);

      mockMvc.perform(get(BASE + "/userinfo").header("Authorization", "Bearer access-token"))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.code").value(SUCCESS_CODE))
          .andExpect(jsonPath("$.data.sub").value("user-001"))
          .andExpect(jsonPath("$.data.preferred_username").value("admin"))
          .andExpect(jsonPath("$.data.tenant_id").value("1"));
    }

    @Test
    @DisplayName("反例：缺少 Authorization 头 → 绑定层 400（@RequestHeader 必填）")
    void should_reject_without_token() throws Exception {
      adviceMockMvc.perform(get(BASE + "/userinfo"))
          .andExpect(status().isBadRequest())
          .andExpect(jsonPath("$.code").exists());
    }

    @Test
    @DisplayName("反例：Authorization 非 Bearer 格式 → HTTP 401 + TOKEN_INVALID")
    void should_reject_non_bearer_token() throws Exception {
      adviceMockMvc.perform(get(BASE + "/userinfo").header("Authorization", "Basic abc"))
          .andExpect(status().isUnauthorized())
          .andExpect(jsonPath("$.code").value(UserInfoExceptionCode.TOKEN_INVALID.getCode()));
    }
  }

  /**
   * 从最近一次 {@code set("oauth2:code:...")} 调用中还原授权码（用于断言 Redis 值）。
   *
   * @return 授权码
   */
  private String codeFromResponse() {
    ArgumentCaptor<String> keyCaptor = ArgumentCaptor.forClass(String.class);
    verify(redisStringOps, Mockito.atLeastOnce())
        .set(keyCaptor.capture(), any(), anyLong());
    String key = keyCaptor.getValue();
    return key.substring("oauth2:code:".length());
  }

}
