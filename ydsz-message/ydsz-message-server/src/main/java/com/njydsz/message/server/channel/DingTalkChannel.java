package com.njydsz.message.server.channel;


import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.client.RestClient;

import com.njydsz.common.json.YdszJson;
import com.njydsz.common.locales.util.I18n;
import com.njydsz.common.util.id.SnowflakeIdGenerator;
import com.njydsz.common.util.security.DigestUtils;
import com.njydsz.message.domain.dto.MessageItemRequestDTO;
import com.njydsz.message.domain.vo.MessageSendResultVO;
import com.njydsz.message.server.config.ChannelProperties;

/**
 * 钉钉群机器人通道。
 *
 * <p>通过钉钉自定义机器人 Webhook 推送通知，支持 text / markdown 两种消息类型。 启用加签安全模式时，需配置 {@code
 * ydsz.channel.dingtalk.secret}，通道会自动计算 HMAC-SHA256 签名并附加到请求 URL。
 *
 * <p>URL 解析优先级：
 *
 * <ol>
 *   <li>{@code params.dingtalkToken}（显式 access_token，最高优先级）
 *   <li>{@code receiver} 以 http 开头时视为完整 Webhook URL
 *   <li>{@code receiver} 视为 access_token，拼接默认 URL 前缀
 *   <li>{@code ydsz.channel.dingtalk.default-token}（兜底）
 * </ol>
 *
 * @author ydsz-team
 * @since 26.10.01
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DingTalkChannel implements MessageChannel {
  /** 集合初始容量 */
  private static final int COLLECTION_CAPACITY = 16;


  /** 通道类型 */
  private static final String CHANNEL_TYPE = "DINGTALK";

  /** 钉钉机器人 Webhook URL 前缀 */
  private static final String WEBHOOK_PREFIX = "https://oapi.dingtalk.com/robot/send?access_token=";

  /** 通道配置（提供 default-token / secret / 超时） */
  /** 分布式 ID 生成器 */
  private final SnowflakeIdGenerator snowflakeIdGenerator;

  private final ChannelProperties channelProperties;

  /** HTTP 客户端，在 {@link #init()} 中按配置超时构建 */
  RestClient restClient;

  /** 注入配置后按 {@code ydsz.channel.dingtalk.connect-timeout / read-timeout} 构建 RestClient。 */
  @PostConstruct
  public void init() {
    ChannelProperties.DingTalkConfig cfg = channelProperties.getChannel().getDingtalk();
    SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
    factory.setConnectTimeout(cfg.getConnectTimeout());
    factory.setReadTimeout(cfg.getReadTimeout());
    this.restClient = RestClient.builder().requestFactory(factory).build();
  }

  /**
   * 通道类型。
   *
   * @return DINGTALK
   */
  @Override
  public String channelType() {
    return CHANNEL_TYPE;
  }

  /**
   * 发送钉钉消息：构造 text / markdown 请求体并 POST 到 Webhook URL， 根据响应 errcode 判断成功 / 失败。
   *
   * @param request 消息请求
   * @return 发送结果
   */
  @Override
  public MessageSendResultVO send(MessageItemRequestDTO request) {
    String webhookUrl = resolveUrl(request);
    if (!StringUtils.hasText(webhookUrl)) {
      log.warn(I18n.message("message.log.other.DINGTALK_access_token_receiver_{}.14a67e"), request.getReceiver());
      return MessageSendResultVO.fail(
          CHANNEL_TYPE,
          null,
          I18n.message("message.error.dingtalk.token.not.configured"),
          I18n.message("message.error.dingtalk.token.not.configured"),
          null);
    }

    String secret = channelProperties.getChannel().getDingtalk().getSecret();
    if (StringUtils.hasText(secret)) {
      String signedUrl = appendSign(webhookUrl, secret);
      if (signedUrl == null) {
        return MessageSendResultVO.fail(
            CHANNEL_TYPE,
            null,
            I18n.message("message.error.dingtalk.sign.failed"),
            I18n.message("message.error.dingtalk.sign.failed"),
            null);
      }
      webhookUrl = signedUrl;
    }

    Map<String, Object> payload = buildPayload(request);

    try {
      ResponseEntity<String> response =
          restClient
              .post()
              .uri(webhookUrl)
              .contentType(MediaType.APPLICATION_JSON)
              .body(YdszJson.toJson(payload))
              .retrieve()
              .toEntity(String.class);
      String traceId = CHANNEL_TYPE + "-" + String.valueOf(snowflakeIdGenerator.nextId());

      if (response.getStatusCode().is2xxSuccessful() && response.getBody() != null) {
        Map<String, Object> body = YdszJson.parseMap(response.getBody());
        int errcode = ((Number) body.getOrDefault("errcode", -1)).intValue();
        if (errcode == 0) {
          log.info(I18n.message("message.log.server.channel.dingtalk.info.send.success"));
          return MessageSendResultVO.ok(CHANNEL_TYPE, traceId);
        }
        String errmsg = (String) body.getOrDefault("errmsg", "unknown");
        log.error(I18n.message("message.log.server.channel.dingtalk.error.send.failed.errcode"), errcode, errmsg);
        return MessageSendResultVO.fail(
            CHANNEL_TYPE, null, "errcode=" + errcode + ", errmsg=" + errmsg,
            "errcode=" + errcode + ", errmsg=" + errmsg, null);
      }
      log.error(I18n.message("message.log.server.channel.dingtalk.error.send.failed.status"), response.getStatusCode());
      return MessageSendResultVO.fail(CHANNEL_TYPE, null, "HTTP " + response.getStatusCode(), "HTTP " + response.getStatusCode(), null);
    } catch (Exception e) {
      log.error(I18n.message("message.log.server.channel.dingtalk.error.send.exception"), e.getMessage(), e);
      return MessageSendResultVO.fail(
          CHANNEL_TYPE, null, e.getClass().getSimpleName() + ": " + e.getMessage(),
          e.getClass().getSimpleName() + ": " + e.getMessage(), null);
    }
  }

  /**
   * 构造钉钉消息请求体。
   *
   * <ul>
   *   <li>msgType=markdown：{@code {"msgtype":"markdown","markdown":{"title":"标题","text":"内容"}}}
   *   <li>默认 text：{@code {"msgtype":"text","text":{"content":"内容"}}}
   * </ul>
   *
   * @param request 消息请求
   * @return 请求体 Map
   */
  Map<String, Object> buildPayload(MessageItemRequestDTO request) {
    String content = request.getContent() == null ? "" : request.getContent();
    String subject = request.getSubject() == null ? "YDSZ 通知" : request.getSubject();
    String msgType = "text";
    if (request.getParams() != null) {
      Object mt = request.getParams().get("msgType");
      if (mt instanceof String s && "markdown".equalsIgnoreCase(s)) {
        msgType = "markdown";
      }
    }

    Map<String, Object> payload = new HashMap<>(COLLECTION_CAPACITY);
    payload.put("msgtype", msgType);
    if ("markdown".equals(msgType)) {
      Map<String, Object> markdown = new HashMap<>(COLLECTION_CAPACITY);
      markdown.put("title", subject);
      markdown.put("text", content);
      payload.put("markdown", markdown);
    } else {
      Map<String, Object> text = new HashMap<>(COLLECTION_CAPACITY);
      text.put("content", content);
      payload.put("text", text);
    }
    return payload;
  }

  /**
   * 解析 Webhook URL，优先级：params.dingtalkToken &gt; receiver(http) &gt; receiver(token) &gt; 默认配置。
   *
   * @param request 消息请求
   * @return 解析到的 URL，无则返回 null
   */
  String resolveUrl(MessageItemRequestDTO request) {
    Map<String, Object> params = request.getParams();
    if (params != null) {
      Object explicit = params.get("dingtalkToken");
      if (explicit instanceof String s && StringUtils.hasText(s)) {
        return WEBHOOK_PREFIX + s.trim();
      }
    }
    String receiver = request.getReceiver();
    if (StringUtils.hasText(receiver)) {
      String r = receiver.trim();
      if (r.toLowerCase().startsWith("http")) {
        return r;
      }
      return WEBHOOK_PREFIX + r;
    }
    String defaultToken = channelProperties.getChannel().getDingtalk().getDefaultToken();
    if (StringUtils.hasText(defaultToken)) {
      return WEBHOOK_PREFIX + defaultToken.trim();
    }
    return null;
  }

  /**
   * 计算加签并附加到 URL。
   *
   * <p>签名算法：HMAC-SHA256(timestamp + "\n" + secret, secret) → Base64 → URLEncode。 timestamp 为毫秒。
   *
   * <p>P1-1: 委托到 DigestUtils 统一实现。
   *
   * @param url 原始 Webhook URL
   * @param secret 加签密钥
   * @return 附加 timestamp & sign 后的 URL
   */
  String appendSign(String url, String secret) {
    try {
      long timestamp = System.currentTimeMillis();
      String stringToSign = timestamp + "\n" + secret;
      String sign =
          URLEncoder.encode(
              DigestUtils.hmacSha256Base64(stringToSign, secret), StandardCharsets.UTF_8);
      return url + "&timestamp=" + timestamp + "&sign=" + sign;
    } catch (Exception e) {
      log.error(I18n.message("message.log.other.DINGTALK_{}.e1dcb0"), e.getMessage(), e);
      return null;
    }
  }
}
