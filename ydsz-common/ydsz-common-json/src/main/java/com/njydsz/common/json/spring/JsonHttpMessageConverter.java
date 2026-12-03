package com.njydsz.common.json.spring;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;

import org.springframework.http.HttpInputMessage;
import org.springframework.http.HttpOutputMessage;
import org.springframework.http.MediaType;
import org.springframework.http.converter.AbstractGenericHttpMessageConverter;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.http.converter.HttpMessageNotWritableException;
import org.springframework.util.StreamUtils;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.method.HandlerMethod;

import com.njydsz.common.json.YdszJson;
import com.njydsz.common.json.annotation.JsonView;
import com.njydsz.common.json.provider.DeserializationProvider;
import com.njydsz.common.json.provider.SerializationProvider;

/**
 * YdszJson HTTP 消息转换器。
 *
 * <p>通用 JSON 消息转换器，支持所有 Java 对象类型的 JSON 序列化/反序列化。 自动注册到 Spring MVC 的 {@code HttpMessageConverter}
 * 链中。
 *
 * <p>支持 {@code application/json} 和 {@code application/*+json} 媒体类型。
 *
 * <p><b>安全与性能：</b>
 *
 * <ul>
 *   <li>读取时双重防护：Content-Length 预检 + 流式字节计数，覆盖 Content-Length 伪造与 chunked encoding 场景
 *   <li>写入使用缓冲模式：序列化为 byte[] 后设置 Content-Length 一次性写出，避免 chunked 编码开销
 *   <li>不手动 flush，由 Spring 框架统一管理输出流生命周期
 * </ul>
 *
 * @author ydsz-team
 * @since 26.10.01
 */
public class JsonHttpMessageConverter extends AbstractGenericHttpMessageConverter<Object> {

  /** 默认最大请求体大小（10MB），超过此值的请求将被拒绝 */
  private static final long MAX_REQUEST_BODY_SIZE = 10L * 1024 * 1024;

  /**
   * Spring MVC 存储匹配处理器方法的请求属性键。
   *
   * <p>使用字符串常量而非 {@code HandlerMapping.BEST_MATCHING_HANDLER_ATTRIBUTE} 避免引入 spring-webmvc 依赖
   * （本模块仅依赖 spring-web optional，保持 L1/L2 分层纯净）。
   */
  // CHECKSTYLE.OFF: RegexpSinglelineJava — 字符串常量（Spring MVC 请求属性键），非代码引用
  private static final String BEST_MATCHING_HANDLER_ATTRIBUTE =
      "org.springframework.web.servlet.HandlerMapping.bestMatchingHandler";
  // CHECKSTYLE.ON: RegexpSinglelineJava

  /** 读取缓冲区大小（8KB，平衡内存占用与系统调用次数） */
  private static final int READ_BUFFER_SIZE = 8192;

  /** 可配置的最大请求体大小（默认与 MAX_REQUEST_BODY_SIZE 相同） */
  private long maxRequestBodySize = MAX_REQUEST_BODY_SIZE;

  /** 构造函数，注册支持的媒体类型。 */
  public JsonHttpMessageConverter() {
    super(
        StandardCharsets.UTF_8, MediaType.APPLICATION_JSON, new MediaType("application", "*+json"));
  }

  @Override
  protected boolean supports(Class<?> clazz) {
    // 通用转换器，支持所有非 CharSequence 类型
    return !CharSequence.class.isAssignableFrom(clazz);
  }

  /**
   * 设置最大请求体大小。
   *
   * @param maxRequestBodySize 最大请求体大小（字节）
   * @since 26.10.01
   */
  public void setMaxRequestBodySize(long maxRequestBodySize) {
    this.maxRequestBodySize = maxRequestBodySize;
  }

  /**
   * 读取泛型类型请求体（P1-5: 支持 @RequestBody List&lt;User&gt;等泛型类型）。
   *
   * <p>重写父类的 {@code read(Type, Class, HttpInputMessage)} 方法，当 {@code type} 为 {@link
   * ParameterizedType} 时委托 {@link DeserializationProvider#deserialize(byte[], Type)} 处理泛型类型。
   *
   * @param type 目标类型（可能是 Class 或 ParameterizedType）
   * @param contextClass 上下文类
   * @param inputMessage HTTP 输入消息
   * @return 反序列化后的对象
   * @throws IOException 读取失败
   * @throws HttpMessageNotReadableException JSON 解析失败
   * @since 26.10.01
   */
  @Override
  protected Object readInternal(Class<?> clazz, HttpInputMessage inputMessage)
      throws IOException, HttpMessageNotReadableException {
    return read(clazz, null, inputMessage);
  }

  /**
   * 重写父类的 {@code read(Type, Class, HttpInputMessage)} 方法，当 {@code type} 为 {@link ParameterizedType}
   * 时委托 {@code DeserializationProvider.deserialize(byte[], Type)} 处理泛型类型。
   */
  @Override
  public Object read(Type type, Class<?> contextClass, HttpInputMessage inputMessage)
      throws IOException, HttpMessageNotReadableException {
    try {
      long contentLength = inputMessage.getHeaders().getContentLength();
      if (contentLength > maxRequestBodySize) {
        throw new IOException(
            "Request body too large (Content-Length): "
                + contentLength
                + " > "
                + maxRequestBodySize);
      }
      // 预估容量：优先用 Content-Length 提示，避免 ByteArrayOutputStream 频繁扩容
      int estimatedSize =
          contentLength > 0 ? (int) Math.min(contentLength, maxRequestBodySize) : READ_BUFFER_SIZE;
      byte[] body = readBoundedBytes(inputMessage.getBody(), maxRequestBodySize, estimatedSize);
      if (body.length == 0) {
        return null;
      }
      // 使用 ResolvableType 解析泛型类型
      if (type instanceof ParameterizedType) {
        return DeserializationProvider.deserialize(body, type);
      }
      // 非 ParameterizedType 退回常规路径
      Class<?> rawClass = type instanceof Class<?> c ? c : Object.class;
      return YdszJson.fromJsonBytes(body, rawClass);
    } catch (Exception e) {
      if (e instanceof IOException) {
        throw (IOException) e;
      }
      // 不把 e.getMessage() 拼进 message：该异常会被 Spring 直接序列化返回给客户端，
      // 可能泄露 JSON 内部结构细节；细节由异常链 e 保留
      throw new HttpMessageNotReadableException("JSON deserialize failed", e, inputMessage);
    } finally {
      // 请求结束后清理 ThreadLocal 资源，防止 Tomcat 线程池泄漏
      SerializationProvider.clearThreadLocals();
    }
  }

  /**
   * 从输入流中读取最多 maxBytes 字节，超限时立即抛 IOException。
   *
   * <p>相比 {@link InputStream#readAllBytes()} 的无界读取，本方法在读取过程中实时 累计已读字节数，超过阈值即抛异常，防止攻击者通过伪造
   * Content-Length 或使用 chunked encoding 绕过预检。
   *
   * @param input 原始输入流
   * @param maxBytes 最大允许读取字节数
   * @param estimatedSize 预估容量（用于 ByteArrayOutputStream 初始分配，避免频繁扩容）
   * @return 读取的字节数组（长度不超过 maxBytes）
   * @throws IOException 读取失败或超过大小限制
   * @since 26.10.01
   */
  private static byte[] readBoundedBytes(InputStream input, long maxBytes, int estimatedSize)
      throws IOException {
    ByteArrayOutputStream buffer = new ByteArrayOutputStream(estimatedSize);
    byte[] chunk = new byte[READ_BUFFER_SIZE];
    long totalRead = 0;
    int n;
    while ((n = input.read(chunk)) != -1) {
      totalRead += n;
      if (totalRead > maxBytes) {
        throw new IOException(
            "Request body exceeds maximum size: "
                + maxBytes
                + " (read "
                + totalRead
                + " bytes so far)");
      }
      buffer.write(chunk, 0, n);
    }
    return buffer.toByteArray();
  }

  @Override
  protected void writeInternal(Object o, HttpOutputMessage outputMessage)
      throws IOException, HttpMessageNotWritableException {
    try {
      OutputStream out = outputMessage.getBody();

      // P1-B：检测控制器方法上的 @JsonView 注解，如果存在则按视图过滤字段
      byte[] bytes = serializeWithView(o);
      // 设置 Content-Length，避免 HTTP chunked 编码开销。Spring 7 中 headers 可能是 ReadOnlyHttpHeaders，需容错
      try {
        outputMessage.getHeaders().setContentLength(bytes.length);
      } catch (UnsupportedOperationException ignored) {
        // headers 已是只读（如 error dispatch 场景），跳过 Content-Length，由框架使用 chunked 编码
      }
      StreamUtils.copy(bytes, out);
      // 不手动 flush，由 Spring 框架统一管理输出流生命周期
    } catch (Exception e) {
      // 不把 e.getMessage() 拼进 message：该异常会被 Spring 直接序列化返回给客户端；
      // 细节由异常链 e 保留
      throw new HttpMessageNotWritableException("JSON serialize failed", e);
    } finally {
      // 请求结束后清理 ThreadLocal 资源（StringBuilder/JSONWriter/循环引用检测集），防止 Tomcat 线程池泄漏
      SerializationProvider.clearThreadLocals();
    }
  }

  @Override
  protected void writeInternal(Object o, Type type, HttpOutputMessage outputMessage)
      throws IOException, HttpMessageNotWritableException {
    writeInternal(o, outputMessage);
  }

  /**
   * 序列化对象，如果控制器方法标注了 {@link JsonView} 则按视图过滤字段。
   *
   * <p>Spring MVC 通过 {@link HandlerMapping#BEST_MATCHING_HANDLER_ATTRIBUTE} 将匹配的处理器 放入请求属性，从中提取
   * {@link HandlerMethod} 并读取其 {@code @JsonView} 注解。
   *
   * <p>视图类支持继承关系：如果 {@code Detail extends Summary}，序列化 {@code Detail} 视图时会同时包含
   * {@code Summary} 和 {@code Detail} 标注的字段（Jackson 语义兼容）。
   *
   * @param o 待序列化对象
   * @return JSON 字节数组
   */
  private byte[] serializeWithView(Object o) {
    Class<?> viewClass = resolveViewClass();
    if (viewClass != null) {
      String json = YdszJson.toJson(o, viewClass);
      return json.getBytes(StandardCharsets.UTF_8);
    }
    return YdszJson.toJsonBytes(o);
  }

  /**
   * 从当前请求的 HandlerMethod 中解析 {@link JsonView} 注解的视图类。
   *
   * <p>仅取第一个 {@code @JsonView} 注解的 value()[0]，如需多视图支持可扩展。
   *
   * @return 视图类；控制器方法未标注 {@code @JsonView} 时返回 null
   */
  private Class<?> resolveViewClass() {
    try {
      Object handler = RequestContextHolder
          .currentRequestAttributes()
          .getAttribute(BEST_MATCHING_HANDLER_ATTRIBUTE,
              RequestAttributes.SCOPE_REQUEST);
      if (handler instanceof HandlerMethod handlerMethod) {
        Method method = handlerMethod.getMethod();
        JsonView jsonView = method.getAnnotation(JsonView.class);
        if (jsonView != null && jsonView.value().length > 0) {
          return jsonView.value()[0];
        }
      }
    } catch (Exception e) {
      // 无请求上下文或获取失败时回退到全量序列化，不影响业务
    }
    return null;
  }
}
