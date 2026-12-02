package com.njydsz.system.web.controller;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.support.StaticMessageSource;
import org.springframework.http.MediaType;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean;

import com.njydsz.common.auth.context.AuthContextUtils;
import com.njydsz.common.auth.model.LoginUser;
import com.njydsz.common.core.context.RequestContext;
import com.njydsz.common.exception.handler.MvcExceptionHandler;
import com.njydsz.common.test.BaseControllerMockTest;
import com.njydsz.system.domain.vo.SecondaryAuthVO;
import com.njydsz.system.server.service.SecondaryAuthService;

import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** {@link SecondaryAuthController} HTTP contract tests. */
class SecondaryAuthControllerTest extends BaseControllerMockTest {

  private MockMvc mockMvc;

  private MockMvc adviceMockMvc;

  @Mock private SecondaryAuthService secondaryAuthService;

  @InjectMocks private SecondaryAuthController controller;

  @BeforeEach
  void setUp() {
    LocalValidatorFactoryBean validator = new LocalValidatorFactoryBean();
    validator.afterPropertiesSet();
    mockMvc = MockMvcBuilders.standaloneSetup(controller).setValidator(validator).build();
    adviceMockMvc =
        standaloneSetupWithAdvice(
            new MvcExceptionHandler(
                new MockEnvironment(), messageSource(), absentProvider(), absentProvider(),
                absentProvider()),
            controller);
  }

  /**
   * 构造最小 i18n 消息源（standalone 测试无容器，避免异常消息退化为原始 key）。
   *
   * @return 静态消息源
   */
  private static StaticMessageSource messageSource() {
    StaticMessageSource source = new StaticMessageSource();
    source.setUseCodeAsDefaultMessage(true);
    source.addMessage("error.common.msg_1923bd82", java.util.Locale.CHINA, "未登录");
    return source;
  }

  /**
   * 构造「容器里没有这个 bean」的 {@code ObjectProvider}。
   *
   * @param <T> Provider 承载的 bean 类型
   * @return 取不到任何 bean 的 provider
   */
  private static <T> ObjectProvider<T> absentProvider() {
    return new ObjectProvider<>() {
      @Override
      public T getIfAvailable() {
        return null;
      }

      @Override
      public T getIfUnique() {
        return null;
      }
    };
  }

  @AfterEach
  void tearDown() {
    RequestContext.clear();
  }

  private void authenticate(String userId) {
    LoginUser loginUser = new LoginUser();
    loginUser.setUserId(userId);
    AuthContextUtils.setCurrent(loginUser);
  }

  @Test
  @DisplayName("POST /auth/2fa binds request body and passes current user to service")
  void should_verify_and_return_token() throws Exception {
    authenticate("user-1");
    SecondaryAuthVO result = new SecondaryAuthVO();
    result.setToken("secondary-token");
    result.setExpiresIn(1_800_000L);
    result.setExpiresAt(1_800_000L);
    when(secondaryAuthService.verify("user-1", "password-1", "config-edit")).thenReturn(result);

    String body = "{\"password\":\"password-1\",\"scene\":\"config-edit\"}";
    mockMvc.perform(
            post("/auth/2fa").contentType(MediaType.APPLICATION_JSON).content(body))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.code").value(SUCCESS_CODE))
        .andExpect(jsonPath("$.data.token").value("secondary-token"))
        .andExpect(jsonPath("$.data.expiresIn").value(1_800_000))
        .andExpect(jsonPath("$.data.expiresAt").value(1_800_000));

    verify(secondaryAuthService).verify("user-1", "password-1", "config-edit");
  }

  @Test
  @DisplayName("blank password is rejected by validation")
  void should_reject_blank_password() throws Exception {
    authenticate("user-1");

    mockMvc
        .perform(
            post("/auth/2fa")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"password\":\" \",\"scene\":\"config-edit\"}"))
        .andExpect(status().isBadRequest());
  }

  @Test
  @DisplayName("missing request body is rejected")
  void should_reject_missing_body() throws Exception {
    authenticate("user-1");

    mockMvc
        .perform(post("/auth/2fa").contentType(MediaType.APPLICATION_JSON))
        .andExpect(status().isBadRequest());
  }

  @Test
  @DisplayName("missing authentication context produces the configured unauthorized envelope")
  void should_reject_unauthenticated_request() throws Exception {
    adviceMockMvc
        .perform(
            post("/auth/2fa")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"password\":\"password-1\",\"scene\":\"config-edit\"}"))
        .andExpect(status().isUnauthorized());
  }
}
