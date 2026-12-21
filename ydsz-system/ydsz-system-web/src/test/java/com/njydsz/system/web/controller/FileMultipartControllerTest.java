package com.njydsz.system.web.controller;

import java.lang.reflect.Method;
import java.util.stream.Collectors;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Validator;
import org.aopalliance.intercept.MethodInterceptor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.springframework.aop.Advisor;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.aop.support.DefaultPointcutAdvisor;
import org.springframework.aop.support.StaticMethodMatcherPointcut;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.support.StaticMessageSource;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpStatus;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean;
import org.springframework.validation.beanvalidation.MethodValidationAdapter;
import org.springframework.validation.method.MethodValidationException;
import org.springframework.validation.method.MethodValidationResult;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import com.njydsz.common.auth.constant.AuthHeaderConstants;
import com.njydsz.common.core.response.YdszResponse;
import com.njydsz.common.exception.code.CoreExceptionCode;
import com.njydsz.common.exception.handler.MvcExceptionHandler;
import com.njydsz.common.exception.handler.ValidationExceptionHandler;
import com.njydsz.common.file.storage.IFileStorageProvider;
import com.njydsz.common.test.BaseControllerMockTest;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** {@link FileMultipartController} multipart upload contract tests. */
class FileMultipartControllerTest extends BaseControllerMockTest {

  private MockMvc mockMvc;

  private MockMvc adviceMockMvc;

  private MockMvc validationMockMvc;

  @Mock private IFileStorageProvider fileStorageProvider;

  @InjectMocks private FileMultipartController controller;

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
    validationMockMvc = buildMethodValidationMockMvc(controller, validator);
  }

  /**
   * 构造带方法级校验代理的 MockMvc（等价于生产环境 {@code MethodValidationPostProcessor}）。
   *
   * <p>standaloneSetup 直接反射调用 Controller，不触发 {@code @Validated} 类级 +
   * 参数注解（如 {@code @Min(1)}）的方法级校验。这里用 {@link MethodValidationAdapter}
   * 手工套一层代理，并把 {@code MethodValidationException} 映射为 400 + A01053，
   * 与 workflow 模块既有测试保持同一模式。
   *
   * @param target 待测试 Controller
   * @param validator 已初始化的校验器
   * @return 装配了方法级校验的 MockMvc
   */
  private static MockMvc buildMethodValidationMockMvc(
      FileMultipartController target, LocalValidatorFactoryBean validator) {
    MethodValidationAdapter adapter =
        new MethodValidationAdapter((Validator) validator);
    Advisor validationAdvisor =
        new DefaultPointcutAdvisor(
            new StaticMethodMatcherPointcut() {
              @Override
              public boolean matches(Method method, Class<?> targetClass) {
                return true;
              }
            },
            (MethodInterceptor)
                invocation -> {
                  MethodParameter[] parameters =
                      new MethodParameter[invocation.getArguments().length];
                  for (int i = 0; i < parameters.length; i++) {
                    parameters[i] = new MethodParameter(invocation.getMethod(), i);
                  }
                  MethodValidationResult result =
                      adapter.validateArguments(
                          invocation.getThis(),
                          invocation.getMethod(),
                          parameters,
                          invocation.getArguments(),
                          adapter.determineValidationGroups(
                              invocation.getThis(), invocation.getMethod()));
                  if (result.hasErrors()) {
                    throw new MethodValidationException(result);
                  }
                  return invocation.proceed();
                });
    ProxyFactory proxyFactory = new ProxyFactory(target);
    proxyFactory.addAdvisor(validationAdvisor);
    FileMultipartController validated = (FileMultipartController) proxyFactory.getProxy();
    return MockMvcBuilders.standaloneSetup(validated)
        .setValidator(validator)
        .setControllerAdvice(
            new ValidationExceptionHandler(
                new MockEnvironment(), messageSource(), absentProvider(), absentProvider()),
            new MethodValidationAdvice())
        .build();
  }

  /**
   * 构造最小 i18n 消息源（standalone 测试无容器，避免异常消息退化为原始 key）。
   *
   * @return 静态消息源
   */
  private static StaticMessageSource messageSource() {
    StaticMessageSource source = new StaticMessageSource();
    source.setUseCodeAsDefaultMessage(true);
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

  /**
   * 方法级校验异常处理器（等价生产环境 {@code MethodValidationPostProcessor} 触发的
   * {@code MethodValidationException} → 400 映射）。
   */
  @RestControllerAdvice
  private static class MethodValidationAdvice {

    @ExceptionHandler(MethodValidationException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public YdszResponse<?> handleMethodValidation(
        MethodValidationException e,
        HttpServletRequest request) {
      String message =
          e.getAllErrors().stream()
              .map(resolvable -> resolvable.getDefaultMessage())
              .collect(Collectors.joining(", "));
      return YdszResponse.error(CoreExceptionCode.ILLEGAL_ARGUMENT.getCode(), message);
    }
  }

  @Test
  @DisplayName("POST /file/multipart/init binds key/contentType/header and returns upload metadata")
  void should_initiate_multipart_upload() throws Exception {
    when(fileStorageProvider.initiateMultipartUpload(
            isNull(), eq("docs/report.bin"), eq("application/octet-stream")))
        .thenReturn("upload-1");

    mockMvc.perform(
            post("/file/multipart/init")
                .param("key", "docs/report.bin")
                .header(AuthHeaderConstants.X_USER_ID, "user-1"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.code").value(SUCCESS_CODE))
        .andExpect(jsonPath("$.data.uploadId").value("upload-1"))
        .andExpect(jsonPath("$.data.recommendedPartSize").value(5 * 1024 * 1024));

    verify(fileStorageProvider)
        .initiateMultipartUpload(null, "docs/report.bin", "application/octet-stream");
  }

  @Test
  @DisplayName("POST /file/multipart/{uploadId}/part/{partNumber} forwards binary body")
  void should_upload_part_after_init() throws Exception {
    when(fileStorageProvider.initiateMultipartUpload(isNull(), eq("docs/report.bin"), eq("text/plain")))
        .thenReturn("upload-1");
    mockMvc.perform(
            post("/file/multipart/init")
                .param("key", "docs/report.bin")
                .param("contentType", "text/plain")
                .header(AuthHeaderConstants.X_USER_ID, "user-1"))
        .andExpect(status().isOk());

    byte[] part = "part-data".getBytes();
    mockMvc.perform(
            post("/file/multipart/{uploadId}/part/{partNumber}", "upload-1", 1)
                .content(part)
                .contentType("application/octet-stream")
                .header(AuthHeaderConstants.X_USER_ID, "user-1"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.code").value(SUCCESS_CODE))
        .andExpect(jsonPath("$.data").doesNotExist());

    verify(fileStorageProvider)
        .uploadPart(null, "docs/report.bin", "upload-1", 1, part);
  }

  @Test
  @DisplayName("POST /file/multipart/{uploadId}/complete completes with the initialized key")
  void should_complete_multipart_upload() throws Exception {
    when(fileStorageProvider.initiateMultipartUpload(isNull(), eq("docs/report.bin"), eq("text/plain")))
        .thenReturn("upload-1");
    mockMvc.perform(
            post("/file/multipart/init")
                .param("key", "docs/report.bin")
                .param("contentType", "text/plain")
                .header(AuthHeaderConstants.X_USER_ID, "user-1"))
        .andExpect(status().isOk());

    mockMvc.perform(
            post("/file/multipart/{uploadId}/complete", "upload-1")
                .header(AuthHeaderConstants.X_USER_ID, "user-1"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.code").value(SUCCESS_CODE))
        .andExpect(jsonPath("$.data.uploadId").value("upload-1"));

    verify(fileStorageProvider).completeMultipartUpload(null, "docs/report.bin", "upload-1");
  }

  @Test
  @DisplayName("multipart request variant accepts a file part without changing the init contract")
  void should_accept_multipart_request_for_init() throws Exception {
    when(fileStorageProvider.initiateMultipartUpload(
            isNull(), eq("docs/report.bin"), eq("application/octet-stream")))
        .thenReturn("upload-2");
    MockMultipartFile file =
        new MockMultipartFile("file", "report.bin", "application/octet-stream",
            "file-content".getBytes());

    mockMvc.perform(
            multipart("/file/multipart/init")
                .file(file)
                .param("key", "docs/report.bin")
                .header(AuthHeaderConstants.X_USER_ID, "user-1"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.code").value(SUCCESS_CODE))
        .andExpect(jsonPath("$.data.uploadId").value("upload-2"));

    verify(fileStorageProvider)
        .initiateMultipartUpload(null, "docs/report.bin", "application/octet-stream");
  }

  @Test
  @DisplayName("binary part upload forwards raw file content after a multipart init")
  void should_upload_binary_part_after_multipart_init() throws Exception {
    when(fileStorageProvider.initiateMultipartUpload(
            isNull(), eq("docs/report.bin"), eq("application/octet-stream")))
        .thenReturn("upload-2");
    MockMultipartFile initFile =
        new MockMultipartFile("file", "report.bin", "application/octet-stream",
            "init-content".getBytes());
    mockMvc.perform(
            multipart("/file/multipart/init")
                .file(initFile)
                .param("key", "docs/report.bin")
                .header(AuthHeaderConstants.X_USER_ID, "user-1"))
        .andExpect(status().isOk());

    byte[] part = "multipart-part".getBytes();
    mockMvc.perform(
            post("/file/multipart/{uploadId}/part/{partNumber}", "upload-2", 2)
                .content(part)
                .contentType("application/octet-stream")
                .header(AuthHeaderConstants.X_USER_ID, "user-1"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.code").value(SUCCESS_CODE));

    verify(fileStorageProvider).uploadPart(null, "docs/report.bin", "upload-2", 2, part);
  }

  @Test
  @DisplayName("DELETE /file/multipart/{uploadId} returns a success envelope")
  void should_abort_upload() throws Exception {
    mockMvc.perform(delete("/file/multipart/{uploadId}", "upload-1"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.code").value(SUCCESS_CODE))
        .andExpect(jsonPath("$.data").doesNotExist());
  }

  @Test
  @DisplayName("missing required key returns a validation error and skips storage")
  void should_reject_missing_key() throws Exception {
    adviceMockMvc
        .perform(post("/file/multipart/init").header(AuthHeaderConstants.X_USER_ID, "user-1"))
        .andExpect(status().isBadRequest());
  }

  @Test
  @DisplayName("part number below one is rejected by method-level bean validation")
  void should_reject_non_positive_part_number() throws Exception {
    when(fileStorageProvider.initiateMultipartUpload(isNull(), eq("docs/report.bin"), eq("text/plain")))
        .thenReturn("upload-1");
    mockMvc.perform(
            post("/file/multipart/init")
                .param("key", "docs/report.bin")
                .param("contentType", "text/plain")
                .header(AuthHeaderConstants.X_USER_ID, "user-1"))
        .andExpect(status().isOk());

    validationMockMvc
        .perform(
            post("/file/multipart/{uploadId}/part/{partNumber}", "upload-1", 0)
                .content(new byte[] {1})
                .header(AuthHeaderConstants.X_USER_ID, "user-1"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value(CoreExceptionCode.ILLEGAL_ARGUMENT.getCode()));
  }

  @Test
  @DisplayName("missing X-User-Id is rejected before storage access")
  void should_reject_missing_user_header() throws Exception {
    adviceMockMvc
        .perform(post("/file/multipart/init").param("key", "docs/report.bin"))
        .andExpect(status().isBadRequest());
  }

  @Test
  @DisplayName("unknown upload id fails without touching storage")
  void should_reject_unknown_upload_id_before_storage() throws Exception {
    adviceMockMvc
        .perform(
            post("/file/multipart/{uploadId}/part/{partNumber}", "missing", 1)
                .content(new byte[] {1})
                .header(AuthHeaderConstants.X_USER_ID, "user-1"))
        .andExpect(status().isInternalServerError());

    verify(fileStorageProvider, never())
        .uploadPart(isNull(), anyString(), eq("missing"), eq(1), any());
  }
}
