package com.njydsz.common.exception.handler;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.support.StaticMessageSource;
import org.springframework.http.MediaType;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import com.njydsz.common.core.response.YdszResponse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 全局异常处理器装配契约测试。
 *
 * <p>锁定两个曾出错的行为：
 *
 * <ul>
 *   <li>校验异常必须命中 {@link ValidationExceptionHandler}（400 + A01053）， 不能被 MVC
 *       兜底的 {@code Exception} 处理器遮蔽成 500；
 *   <li>缺少 multipart part 必须返回 400，而非 500。
 * </ul>
 *
 * @author ydsz-team
 * @since 26.12.01
 */
@DisplayName("异常处理器装配：校验优先 + multipart part 缺失")
class ExceptionHandlerWiringTest {

  private MockMvc mockMvc;

  /**
   * 构造最小 i18n 消息源（standalone 测试无容器）。
   *
   * @return 静态消息源
   */
  private static StaticMessageSource messageSource() {
    StaticMessageSource source = new StaticMessageSource();
    source.setUseCodeAsDefaultMessage(true);
    return source;
  }

  /**
   * 构造「容器里没有这个 bean」的 provider。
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

  @BeforeEach
  void setUp() {
    LocalValidatorFactoryBean validator = new LocalValidatorFactoryBean();
    validator.afterPropertiesSet();
    // advice 顺序按生产装配：ValidationExceptionHandler（HIGHEST）先于 MvcExceptionHandler（+10）
    mockMvc =
        MockMvcBuilders.standaloneSetup(new TestController())
            .setValidator(validator)
            .setControllerAdvice(
                new ValidationExceptionHandler(
                    new MockEnvironment(), messageSource(), absentProvider(), absentProvider()),
                new MvcExceptionHandler(
                    new MockEnvironment(),
                    messageSource(),
                    absentProvider(),
                    absentProvider(),
                    absentProvider()))
            .build();
  }

  @Test
  @DisplayName("@RequestBody 校验失败返回 400（不被 Exception 兜底遮蔽为 500）")
  void should_map_validation_failure_to_400() throws Exception {
    mockMvc
        .perform(
            post("/test/validate")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"\"}"))
        .andExpect(status().isBadRequest());
  }

  @Test
  @DisplayName("缺少 multipart part（file）返回 400；正常携带时控制器可达")
  void should_map_missing_part_to_400() throws Exception {
    mockMvc
        .perform(multipart("/test/upload").header("X-User-Id", "u1"))
        .andExpect(status().isBadRequest());

    MockMultipartFile file =
        new MockMultipartFile("file", "a.txt", MediaType.TEXT_PLAIN_VALUE, "hi".getBytes());
    mockMvc.perform(multipart("/test/upload").file(file)).andExpect(status().isOk());
  }

  @Test
  @DisplayName("MockMvc 装配本身可用")
  void should_build_wiring() {
    assertThat(mockMvc).isNotNull();
  }

  /** 仅用于驱动异常路径的测试控制器。 */
  @RestController
  @RequestMapping("/test")
  static class TestController {

    @PostMapping("/validate")
    YdszResponse<String> validate(@Valid @RequestBody Payload payload) {
      return YdszResponse.success(payload.name);
    }

    @PostMapping("/upload")
    YdszResponse<String> upload(@RequestParam("file") MultipartFile file) {
      return YdszResponse.success(String.valueOf(file.getSize()));
    }
  }

  /** 带校验注解的请求载荷。 */
  record Payload(@NotBlank String name) {}
}
