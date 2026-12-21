package com.njydsz.common.test;

import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import com.njydsz.common.core.code.YdszResultCode;
import com.njydsz.common.core.response.YdszResponse;
import com.njydsz.common.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * {@link BaseControllerMockTest} 自身行为的测试。
 *
 * <p>本类存在的理由：`BaseControllerMockTest` / {@link TestcontainersBase} 位于 `src/main/java`，
 * 随制品发布并被全平台测试继承，但此前只有 {@code PageResponseTest} 一个同模块用例，
 * 基类自身的装配行为（standaloneSetup、带 advice 的装配、{@code jsonMapper()}）无任何直接证据；
 * 而 `ydsz-common-core` 的 jacoco 棘轮也因「无 exec 数据」长期空转（报告 B1-2 遗留）。
 *
 * <p>覆盖点刻意保持窄而确定：不验证 Spring 自身能力，只钉住基类承诺的四件事 —— 独立 MockMvc
 * 可用、advice 能改变异常结果、序列化器实例可用且一致、成功码常量与信封常量同源。
 *
 * @author ydsz-team
 * @since 26.12.21
 */
@DisplayName("Controller 测试基类自身契约")
class BaseControllerMockTestTest extends BaseControllerMockTest {

  /** 正常端点：返回成功信封。 */
  @RestController
  static class PingController {

    @GetMapping("/sample/ping")
    YdszResponse<String> ping() {
      return YdszResponse.success("pong");
    }
  }

  /** 异常端点：抛出运行时异常，用于验证 advice 装配效果。 */
  @RestController
  static class BoomController {

    @GetMapping("/sample/boom")
    YdszResponse<Void> boom() {
      throw new IllegalStateException("boom");
    }
  }

  /** 测试用全局异常处理器：把 {@link IllegalStateException} 映射为参数错误信封。 */
  @RestControllerAdvice
  static class TestAdvice {

    @ExceptionHandler(IllegalStateException.class)
    ResponseEntity<YdszResponse<Void>> handleIllegalState(IllegalStateException ex) {
      return ResponseEntity.status(HttpStatus.BAD_REQUEST)
          .body(YdszResponse.error(YdszResultCode.BAD_REQUEST, ex.getMessage()));
    }
  }

  @Test
  @DisplayName("standaloneSetup 装配后可直接请求并解析成功信封")
  void standalone_setup_should_serve_controller() throws Exception {
    MockMvc mockMvc = standaloneSetup(new PingController());

    mockMvc.perform(get("/sample/ping"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.code").value(SUCCESS_CODE))
        .andExpect(jsonPath("$.data").value("pong"));
  }

  @Test
  @DisplayName("未装配 advice 时 Controller 抛出的异常按 Spring 默认路径冒泡")
  void without_advice_exception_should_propagate() {
    MockMvc mockMvc = standaloneSetup(new BoomController());

    org.assertj.core.api.Assertions.assertThatThrownBy(
            () -> mockMvc.perform(get("/sample/boom")))
        .hasRootCauseInstanceOf(IllegalStateException.class);
  }

  @Test
  @DisplayName("standaloneSetupWithAdvice 让 advice 接管异常并改写状态码与信封")
  void with_advice_exception_should_be_translated() throws Exception {
    MockMvc mockMvc = standaloneSetupWithAdvice(new TestAdvice(), new BoomController());

    mockMvc.perform(get("/sample/boom"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value(YdszResultCode.BAD_REQUEST.getCode()))
        .andExpect(jsonPath("$.msg").value("boom"));
  }

  @Test
  @DisplayName("jsonMapper() 返回默认可用实例，序列化与反序列化一致")
  void json_mapper_should_round_trip() {
    JsonMapper mapper = jsonMapper();

    assertThat(mapper).isNotNull();
    String json = mapper.toJson(Map.of("key", "value"));

    assertThat(mapper.parseMap(json)).containsEntry("key", "value");
  }

  @Test
  @DisplayName("jsonMapper() 两次调用得到同一默认实例")
  void json_mapper_should_be_stable_instance() {
    assertThat(jsonMapper()).isSameAs(jsonMapper());
  }

  @Test
  @DisplayName("SUCCESS_CODE 与 YdszResponse.SUCCESS 同源，避免测试断言漂移")
  void success_code_should_match_envelope_constant() {
    assertThat(SUCCESS_CODE).isEqualTo(YdszResponse.SUCCESS).isEqualTo("A00000");
  }
}
