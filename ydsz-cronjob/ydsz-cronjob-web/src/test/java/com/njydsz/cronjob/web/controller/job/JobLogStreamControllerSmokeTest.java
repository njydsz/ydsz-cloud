package com.njydsz.cronjob.web.controller.job;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import com.njydsz.common.test.BaseControllerMockTest;
import com.njydsz.cronjob.server.core.logger.LogStreamManager;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * {@link JobLogStreamController} Smoke Test。
 *
 * <p>覆盖 SSE 日志流端点 {@code GET /cronjob/log/stream/{logId}}。
 *
 * <p>验证 {@code produces=text/event-stream} 契约、正常订阅把 {@link LogStreamManager} 返回的 emitter 作为异步结果透出、 以及 {@code logId} 为空时 Controller 自建 emitter 而不调用 manager 的负例。
 *
 * <p><b>装配说明：</b>SSE 端点返回 {@link SseEmitter}，MockMvc 需要显式 {@code asyncDispatch} 才能拿到异步结果；
 * 直接 {@code getAsyncResult()} 会因异步结果尚未写入而超时。blank {@code logId} 走
 * {@code /stream/{logId}} 时会被 Spring 的路径匹配拒绝（空路径段无法匹配 {@code {logId}}），返回 404，
 * 因此该负例针对真实 HTTP 契约断言 404，而不是 200。
 *
 * @author ydsz-smoke-test
 * @since 26.11.06
 */
class JobLogStreamControllerSmokeTest extends BaseControllerMockTest {

  private MockMvc mockMvc;

  @org.mockito.Mock
  private LogStreamManager logStreamManager;

  @org.mockito.InjectMocks
  private JobLogStreamController controller;

  @BeforeEach
  void setUp() {
    mockMvc = MockMvcBuilders.standaloneSetup(controller).build();
  }

  @Test
  @DisplayName("should declare text/event-stream and hand the manager emitter back as async result")
  void should_stream_sse() throws Exception {
    SseEmitter emitter = new SseEmitter(1000L);
    when(logStreamManager.subscribe("log-001")).thenReturn(emitter);

    MvcResult result =
        mockMvc
            .perform(
                get("/cronjob/log/stream/{logId}", "log-001")
                    .accept(MediaType.TEXT_EVENT_STREAM))
            .andExpect(status().isOk())
            .andExpect(request().asyncStarted())
            .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM))
            .andReturn();

    // request().asyncStarted() 通过后，MvcResult 已持有异步结果（SseEmitter）。
    assertThat(result.getAsyncResult()).isSameAs(emitter);
    verify(logStreamManager).subscribe("log-001");
  }

  @Test
  @DisplayName("should reject blank logId with 404 (empty path segment cannot match {logId})")
  void should_reject_blank_log_id() throws Exception {
    // Controller 内的 blank 分支在真实 HTTP 下不可达：空路径段无法匹配 /stream/{logId}，
    // Spring 直接返回 404。这里锁定真实 HTTP 契约。
    mockMvc
        .perform(get("/cronjob/log/stream/{logId}", "").accept(MediaType.TEXT_EVENT_STREAM))
        .andExpect(status().isNotFound());

    verify(logStreamManager, never()).subscribe(anyString());
  }
}
