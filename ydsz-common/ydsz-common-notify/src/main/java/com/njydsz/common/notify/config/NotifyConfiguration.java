package com.njydsz.common.notify.config;

import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ExecutorService;

import io.micrometer.core.instrument.MeterRegistry;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.core5.util.Timeout;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Bean;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.util.StringUtils;
import org.springframework.web.client.RestTemplate;

import com.njydsz.common.notify.aggregate.NotificationAggregator;
import com.njydsz.common.notify.aggregate.TimeWindowAggregator;
import com.njydsz.common.notify.audit.NotifyAuditService;
import com.njydsz.common.notify.channel.NotifyChannelStrategy;
import com.njydsz.common.notify.core.AsyncNotifyService;
import com.njydsz.common.notify.core.DeadLetterHandler;
import com.njydsz.common.notify.core.InMemoryDeadLetterHandler;
import com.njydsz.common.notify.core.NotifyCircuitBreakerRegistry;
import com.njydsz.common.notify.core.NotifyRetryQueue;
import com.njydsz.common.notify.core.NotifyService;
import com.njydsz.common.notify.core.NotifyServiceImpl;
import com.njydsz.common.notify.core.PersistentNotifyRetryQueue;
import com.njydsz.common.notify.core.TransactionalNotifyPublisher;
import com.njydsz.common.notify.dedup.NotifyDedupService;
import com.njydsz.common.notify.fallback.NotifyFallbackManager;
import com.njydsz.common.notify.health.NotifyHealthIndicator;
import com.njydsz.common.notify.helper.NotifyHelper;
import com.njydsz.common.notify.i18n.NotifyI18nResolver;
import com.njydsz.common.notify.i18n.NotifyI18nService;
import com.njydsz.common.notify.metrics.NotifyMetrics;
import com.njydsz.common.notify.preference.NotifyPreferenceManager;
import com.njydsz.common.notify.provider.AliyunSmsProvider;
import com.njydsz.common.notify.provider.SmsProvider;
import com.njydsz.common.notify.ratelimit.NotifyRateLimiterManager;
import com.njydsz.common.notify.security.DkimSigner;
import com.njydsz.common.notify.security.EmailSmtpHealthChecker;
import com.njydsz.common.notify.security.NotifyPasswordResolver;
import com.njydsz.common.notify.template.HtmlTemplateRegistry;
import com.njydsz.common.notify.template.TemplateEngine;
import com.njydsz.common.notify.template.TemplateVariableValidator;
import com.njydsz.common.notify.tracking.EmailTrackingService;
import com.njydsz.common.redis.service.RedisRateLimiter;
import com.njydsz.common.redis.service.ops.RedisCollectionOps;
import com.njydsz.common.redis.service.ops.RedisStringOps;
import com.njydsz.common.thread.util.ExecutorUtils;

/**
 * 统一消息通知自动配置类
 *
 * <p>各渠道 Sender（Email/SMS/WeCom/HMAC/Webhook）通过实现 {@link NotifyChannelStrategy} 接口自动注册。 邮件渠道的
 * {@link JavaMailSender} Bean 由本配置类根据 {@code ydsz.notify.email} 配置自动创建。
 *
 * <p>核心能力：密码加密、SMTP 健康探活、XSS 防护、指标埋点、邮件追踪、渠道降级、 HTML 模板注册、DKIM 签名、多提供商抽象、通知偏好、去重、国际化、消息聚合、审计日志、
 * 熔断器、死信队列、事务安全发布。
 *
 * @author ydsz-team
 * @since 26.10.01
 */
@AutoConfiguration
@EnableConfigurationProperties(NotifyProperties.class)
@EnableScheduling
  // CHECKSTYLE.OFF: RegexpSinglelineJava — 字符串常量（注解/反射类名），非代码引用
@ConditionalOnClass(name = "org.apache.hc.client5.http.classic.HttpClient")
  // CHECKSTYLE.ON: RegexpSinglelineJava
@ConditionalOnProperty(
    prefix = "ydsz.notify",
    name = "enabled",
    havingValue = "true",
    matchIfMissing = true)
public class NotifyConfiguration {

  private static final Logger LOG = LoggerFactory.getLogger(NotifyConfiguration.class);

  /** 通知服务实例，供定时任务消费重试队列和聚合消息时使用 */
  private NotifyServiceImpl notifyServiceInstance;

  /** 通知重试队列实例，供定时任务消费重试队列时使用 */
  private NotifyRetryQueue retryQueueInstance;

  // ==================== 密码加密 ====================

  /**
   * 注册 SMTP 密码解析器 Bean。
   *
   * <p>负责 Jasypt 加密 SMTP 密码的运行时解密，避免明文配置泄露。 仅在邮件渠道启用时创建；若容器中已有 {@link NotifyPasswordResolver}
   * 则不再注册，便于外部自定义实现覆盖默认行为。
   *
   * @param properties 通知配置属性，提供邮件渠道的账号与（可能已加密的）SMTP 密码
   * @return SMTP 密码解析器实例，不会为 {@code null}
   */
  @Bean
  @ConditionalOnMissingBean(NotifyPasswordResolver.class)
  @ConditionalOnProperty(prefix = "ydsz.notify.email", name = "enabled", havingValue = "true")
  public NotifyPasswordResolver notifyPasswordResolver(NotifyProperties properties) {
    LOG.info("[NotifyConfiguration] NotifyPasswordResolver bean registered");
    return new NotifyPasswordResolver(properties);
  }

  // ==================== JavaMailSender ====================

  /**
   * 构建 Spring {@link JavaMailSender} Bean（邮件发送客户端）。
   *
   * <p>依据 {@code ydsz.notify.email} 配置装配 SMTP 主机/端口/协议（SSL/STARTTLS）与超时参数； 若密码经 Jasypt 加密则通过 {@link
   * NotifyPasswordResolver} 解密后再注入。 仅在邮件渠道启用且无自定义 {@link JavaMailSender} 时创建，避免与业务侧已有邮件客户端冲突。
   *
   * @param properties 通知配置属性，取 {@code email} 节点下的 SMTP 主机、端口、超时与 SSL/STARTTLS 设置
   * @param passwordResolver 密码解析器提供者，可选依赖；未装配或密码未经加密时直接使用配置中的原始密码
   * @return 邮件发送客户端实例，不会为 {@code null}
   */
  @Bean
  @ConditionalOnMissingBean(JavaMailSender.class)
  @ConditionalOnClass(JavaMailSender.class)
  @ConditionalOnProperty(prefix = "ydsz.notify.email", name = "enabled", havingValue = "true")
  public JavaMailSender notifyJavaMailSender(
      NotifyProperties properties, ObjectProvider<NotifyPasswordResolver> passwordResolver) {
    NotifyProperties.EmailConfig email = properties.getEmail();
    JavaMailSenderImpl sender = new JavaMailSenderImpl();
    sender.setHost(email.getSmtpHost());
    sender.setPort(email.getSmtpPort());
    sender.setUsername(email.getFromMail());

    String password = email.getPassword();
    NotifyPasswordResolver resolver = passwordResolver.getIfAvailable();
    if (resolver != null && NotifyPasswordResolver.isEncrypted(password)) {
      password = resolver.resolvePassword(password);
      LOG.info("[NotifyConfiguration] SMTP 密码已通过 Jasypt 解密");
    }
    sender.setPassword(password);
    sender.setDefaultEncoding(email.getEncoding());
    sender.setProtocol(email.getSsl().isEnabled() ? "smtps" : "smtp");

    Properties props = sender.getJavaMailProperties();
    props.put("mail.smtp.auth", String.valueOf(email.isAuth()));
    props.put("mail.smtp.connectiontimeout", String.valueOf(email.getConnectionTimeout()));
    props.put("mail.smtp.timeout", String.valueOf(email.getTimeout()));
    props.put("mail.smtp.writetimeout", String.valueOf(email.getWriteTimeout()));
    props.put("mail.smtp.debug", String.valueOf(email.isDebug()));

    if (email.getSsl().isEnabled()) {
      props.put("mail.smtp.ssl.enable", "true");
      props.put("mail.smtp.ssl.protocols", email.getSsl().getProtocols());
      props.put(
          "mail.smtp.ssl.checkserveridentity",
          String.valueOf(email.getSsl().isCheckServerIdentity()));
      if (StringUtils.hasText(email.getSsl().getTrustStore())) {
        props.put("mail.smtp.ssl.trust", email.getSsl().getTrustStore());
      }
    }

    if (email.isStarttls()) {
      props.put("mail.smtp.starttls.enable", "true");
      props.put("mail.smtp.starttls.required", "true");
    }

    if (email.getProperties() != null) {
      for (Map.Entry<String, String> entry : email.getProperties().entrySet()) {
        props.put(entry.getKey(), entry.getValue());
      }
    }

    LOG.info(
        "[NotifyConfiguration] JavaMailSender bean registered, host={}, port={}, ssl={}, starttls={}",
        email.getSmtpHost(),
        email.getSmtpPort(),
        email.getSsl().isEnabled(),
        email.isStarttls());
    return sender;
  }

  // ==================== SMTP 健康探活 ====================

  /**
   * 注册 SMTP 健康探活 Bean。
   *
   * <p>定期连通 SMTP 服务器以判定邮件渠道可用性，为 {@link NotifyHealthIndicator} 提供底层探针。 仅邮件渠道启用时创建，且无自定义实现时注册默认实现。
   *
   * @param properties 通知配置属性，取 {@code email} 节点下的 SMTP 连接参数与探活周期
   * @return SMTP 健康探活器实例，不会为 {@code null}
   */
  @Bean
  @ConditionalOnMissingBean(EmailSmtpHealthChecker.class)
  @ConditionalOnClass(JavaMailSender.class)
  @ConditionalOnProperty(prefix = "ydsz.notify.email", name = "enabled", havingValue = "true")
  public EmailSmtpHealthChecker emailSmtpHealthChecker(NotifyProperties properties) {
    LOG.info("[NotifyConfiguration] EmailSmtpHealthChecker bean registered");
    return new EmailSmtpHealthChecker(properties);
  }

  // ==================== 指标埋点 ====================

  /**
   * 注册通知指标采集 Bean。
   *
   * <p>聚合发送量、成功率、延迟、渠道分布等 Metrics，接入 Micrometer {@link MeterRegistry}（可选，缺失时为无操作实现）。
   * 为容量评估与告警提供数据底座；无自定义 Bean 时注册，避免重复埋点。
   *
   * @param meterRegistryProvider Micrometer 注册表提供者，可选依赖；未装配时指标采集降级为空实现
   * @return 通知指标采集器实例，不会为 {@code null}
   */
  @Bean
  @ConditionalOnMissingBean(NotifyMetrics.class)
  public NotifyMetrics notifyMetrics(ObjectProvider<MeterRegistry> meterRegistryProvider) {
    MeterRegistry registry = meterRegistryProvider.getIfAvailable();
    LOG.info(
        "[NotifyConfiguration] NotifyMetrics bean registered, meterRegistry={}",
        registry != null ? registry.getClass().getSimpleName() : "null");
    return new NotifyMetrics(registry);
  }

  // ==================== 邮件追踪 ====================

  /**
   * 注册邮件打开/点击追踪 Bean。
   *
   * <p>通过埋点像素与 Redis 记录邮件送达后的打开与点击行为，用于效果分析。 Redis 为可选依赖（缺失时降级为不追踪）；仅邮件渠道启用时创建。
   *
   * @param properties 通知配置属性，取邮件追踪的开关与埋点地址配置
   * @param redisStringOpsProvider Redis 字符串操作服务提供者，可选依赖，用于记录打开与点击事件
   * @param redisCollectionOpsProvider Redis 集合操作服务提供者，可选依赖，用于按邮件维度归集事件
   * @return 邮件追踪服务实例，不会为 {@code null}；Redis 缺失时追踪动作降级为空操作
   */
  @Bean
  @ConditionalOnMissingBean(EmailTrackingService.class)
  @ConditionalOnProperty(prefix = "ydsz.notify.email", name = "enabled", havingValue = "true")
  public EmailTrackingService emailTrackingService(
      NotifyProperties properties,
      ObjectProvider<RedisStringOps> redisStringOpsProvider,
      ObjectProvider<RedisCollectionOps> redisCollectionOpsProvider) {
    RedisStringOps redisStringOps = redisStringOpsProvider.getIfAvailable();
    RedisCollectionOps redisCollectionOps = redisCollectionOpsProvider.getIfAvailable();
    LOG.info(
        "[NotifyConfiguration] EmailTrackingService bean registered, redisStringOps={}, redisCollectionOps={}",
        redisStringOps != null,
        redisCollectionOps != null);
    return new EmailTrackingService(properties, redisStringOps, redisCollectionOps);
  }

  // ==================== 渠道降级 ====================

  /**
   * 注册渠道降级管理器 Bean。
   *
   * <p>在首选渠道（如短信）不可用或触发熔断时，按策略将通知降级到备用渠道（如邮件/站内信）。 收集全部 {@link NotifyChannelStrategy} 作为降级目标；无自定义
   * Bean 时注册默认实现。
   *
   * @param properties 通知配置属性，取渠道降级的开关与各渠道的降级顺序
   * @param strategies 容器中全部渠道策略实现；为 {@code null} 时按空列表处理，此时降级没有可用的目标渠道
   * @return 渠道降级管理器实例，不会为 {@code null}
   */
  @Bean
  @ConditionalOnMissingBean(NotifyFallbackManager.class)
  public NotifyFallbackManager notifyFallbackManager(
      NotifyProperties properties, List<NotifyChannelStrategy> strategies) {
    LOG.info(
        "[NotifyConfiguration] NotifyFallbackManager bean registered, strategies={}",
        strategies != null ? strategies.size() : 0);
    return new NotifyFallbackManager(properties, strategies != null ? strategies : List.of());
  }

  // ==================== HTML 模板注册 ====================

  /**
   * 注册 HTML 邮件模板注册表 Bean。
   *
   * <p>集中管理可用的 HTML 邮件模板，供模板引擎按名称检索渲染。 无自定义 Bean 时注册空的默认注册表，模板可由业务侧动态注册。
   *
   * @return HTML 模板注册表实例，不会为 {@code null}；默认实现初始不含任何模板
   */
  @Bean
  @ConditionalOnMissingBean(HtmlTemplateRegistry.class)
  public HtmlTemplateRegistry htmlTemplateRegistry() {
    LOG.info("[NotifyConfiguration] HtmlTemplateRegistry bean registered");
    return new HtmlTemplateRegistry();
  }

  // ==================== DKIM 签名 ====================

  /**
   * 注册 DKIM 邮件签名 Bean。
   *
   * <p>对出站邮件施加 DKIM 签名以提升投递可信度、降低被判定为垃圾邮件的概率。 仅邮件渠道启用时创建，且无自定义实现时注册默认实现。
   *
   * @param properties 通知配置属性，取 DKIM 的签名域名、选择器与私钥配置
   * @return DKIM 签名器实例，不会为 {@code null}
   */
  @Bean
  @ConditionalOnMissingBean(DkimSigner.class)
  @ConditionalOnProperty(prefix = "ydsz.notify.email", name = "enabled", havingValue = "true")
  public DkimSigner dkimSigner(NotifyProperties properties) {
    LOG.info("[NotifyConfiguration] DkimSigner bean registered");
    return new DkimSigner(properties);
  }

  // ==================== 通知偏好 ====================

  /**
   * 注册用户通知偏好管理器 Bean。
   *
   * <p>维护按用户/租户维度的通知渠道与免打扰偏好，决定某条通知是否、以何种渠道触达。 Redis 为可选依赖（缺失时按内存或默认策略降级）；无自定义 Bean 时注册默认实现。
   *
   * @param redisStringOpsProvider Redis 字符串操作服务提供者，可选依赖； 未装配时用户偏好仅在本进程内有效，重启即丢失
   * @return 通知偏好管理器实例，不会为 {@code null}
   */
  @Bean
  @ConditionalOnMissingBean(NotifyPreferenceManager.class)
  public NotifyPreferenceManager notifyPreferenceManager(
      ObjectProvider<RedisStringOps> redisStringOpsProvider) {
    RedisStringOps redisStringOps = redisStringOpsProvider.getIfAvailable();
    LOG.info(
        "[NotifyConfiguration] NotifyPreferenceManager bean registered, redis={}",
        redisStringOps != null);
    return new NotifyPreferenceManager(redisStringOps);
  }

  // ==================== 去重 ====================

  /**
   * 注册通知去重服务 Bean。
   *
   * <p>基于内容指纹+时间窗拦截重复通知，避免同一事件在重试/多渠道下对用户造成骚扰。 Redis 为可选依赖（缺失时降级为进程内去重）；无自定义 Bean 时注册默认实现。
   *
   * @param properties 通知配置属性，取去重的开关、时间窗与指纹算法配置
   * @param redisStringOpsProvider Redis 字符串操作服务提供者，可选依赖； 未装配时降级为进程内去重，集群多副本下同一通知可能被重复放行
   * @return 通知去重服务实例，不会为 {@code null}
   */
  @Bean
  @ConditionalOnMissingBean(NotifyDedupService.class)
  public NotifyDedupService notifyDedupService(
      NotifyProperties properties, ObjectProvider<RedisStringOps> redisStringOpsProvider) {
    RedisStringOps redisStringOps = redisStringOpsProvider.getIfAvailable();
    LOG.info(
        "[NotifyConfiguration] NotifyDedupService bean registered, redis={}",
        redisStringOps != null);
    return new NotifyDedupService(properties, redisStringOps);
  }

  // ==================== 国际化 ====================

  /**
   * 注册通知国际化（i18n）服务 Bean。
   *
   * <p>提供多语言模板与文案的解析能力，支撑按接收方语言偏好渲染通知内容。 无自定义 Bean 时注册默认实现。
   *
   * @return 通知国际化服务实例，不会为 {@code null}
   */
  @Bean
  @ConditionalOnMissingBean(NotifyI18nService.class)
  public NotifyI18nService notifyI18nService() {
    LOG.info("[NotifyConfiguration] NotifyI18nService bean registered");
    return new NotifyI18nService();
  }

  /**
   * 注册国际化解析器 Bean。
   *
   * <p>结合用户偏好管理器与 i18n 服务，在渲染时确定最终语言与文案来源。 依赖 {@link NotifyPreferenceManager} 与 {@link
   * NotifyI18nService}，无自定义 Bean 时注册默认实现。
   *
   * @param preferenceManager 通知偏好管理器，提供接收方维度的语言与免打扰偏好
   * @param i18nService 国际化服务，提供多语言模板与文案的解析能力
   * @return 国际化解析器实例，不会为 {@code null}
   */
  @Bean
  @ConditionalOnMissingBean(NotifyI18nResolver.class)
  public NotifyI18nResolver notifyI18nResolver(
      NotifyPreferenceManager preferenceManager, NotifyI18nService i18nService) {
    LOG.info("[NotifyConfiguration] NotifyI18nResolver bean registered");
    return new NotifyI18nResolver(preferenceManager, i18nService);
  }

  // ==================== 熔断器 ====================

  /**
   * 注册通知熔断器注册表 Bean。
   *
   * <p>为每个渠道/Provider 维护独立的熔断状态，在下游持续异常时切断请求、防止线程池耗尽与级联故障。 无自定义 Bean 时注册默认实现，供 {@link
   * NotifyServiceImpl} 在发送前做熔断判定。
   *
   * @return 熔断器注册表实例，不会为 {@code null}；初始不含任何渠道的熔断状态，首次发送时惰性创建
   */
  @Bean
  @ConditionalOnMissingBean(NotifyCircuitBreakerRegistry.class)
  public NotifyCircuitBreakerRegistry notifyCircuitBreakerRegistry() {
    LOG.info("[NotifyConfiguration] NotifyCircuitBreakerRegistry bean registered");
    return new NotifyCircuitBreakerRegistry();
  }

  // ==================== 死信队列 ====================

  /**
   * 注册死信处理器 Bean。
   *
   * <p>承接多次重试仍失败的通知，避免其无限占用重试队列；默认使用内存实现，进程重启后丢失。 无自定义 Bean 时注册，业务可替换为持久化实现以保证据。
   *
   * @return 死信处理器实例，不会为 {@code null}；默认为 {@link InMemoryDeadLetterHandler}， 进程重启后死信记录丢失
   */
  @Bean
  @ConditionalOnMissingBean(DeadLetterHandler.class)
  public DeadLetterHandler notifyDeadLetterHandler() {
    LOG.info("[NotifyConfiguration] InMemoryDeadLetterHandler bean registered");
    return new InMemoryDeadLetterHandler();
  }

  // ==================== 审计日志 ====================

  /**
   * 注册通知审计服务 Bean。
   *
   * <p>记录通知的发送/投递/失败等关键事件，满足合规审计与问题追溯诉求。 无自定义 Bean 时注册默认实现。
   *
   * @return 通知审计服务实例，不会为 {@code null}
   */
  @Bean
  @ConditionalOnMissingBean(NotifyAuditService.class)
  public NotifyAuditService notifyAuditService() {
    LOG.info("[NotifyConfiguration] NotifyAuditService bean registered");
    return new NotifyAuditService();
  }

  // ==================== 消息聚合器 ====================

  /**
   * 注册时间窗消息聚合器 Bean。
   *
   * <p>将短时间窗内、同一接收方的多条通知合并为一条批量消息，降低打扰与发送成本。 默认窗口 30 秒、单批上限 100 条，可由业务替换以调整聚合策略。
   *
   * @return 时间窗聚合器实例，不会为 {@code null}；默认 30 秒聚合窗口、单批上限 100 条
   */
  @Bean
  @ConditionalOnMissingBean(NotificationAggregator.class)
  public TimeWindowAggregator notifyAggregator() {
    LOG.info("[NotifyConfiguration] TimeWindowAggregator bean registered");
    return new TimeWindowAggregator(30, 100);
  }

  // ==================== 模板变量校验器 ====================

  /**
   * 注册模板变量校验器 Bean。
   *
   * <p>在渲染前校验模板引用变量是否齐全、类型是否合法，避免渲染期因缺参导致通知发送失败或内容错乱。 无自定义 Bean 时注册默认实现。
   *
   * @return 模板变量校验器实例，不会为 {@code null}
   */
  @Bean
  @ConditionalOnMissingBean(TemplateVariableValidator.class)
  public TemplateVariableValidator templateVariableValidator() {
    LOG.info("[NotifyConfiguration] TemplateVariableValidator bean registered");
    return new TemplateVariableValidator();
  }

  // ==================== AliyunSmsProvider ====================

  /**
   * 注册阿里云短信 Provider Bean。
   *
   * <p>在 {@code ydsz.notify.sms.provider=aliyun} 时生效，封装阿里云短信网关的鉴权与发送。 注册于 {@link SmsProvider}
   * 抽象之上，使通知服务无需感知具体厂商； 若已有 {@link SmsProvider} 实现则不再注册，支持腾讯云/华为云等平滑切换。
   *
   * @param restTemplate HTTP 客户端，用于调用阿里云短信网关； 复用 {@code notifyRestTemplate}，因此继承其 5 秒连接、10 秒读取超时
   * @param properties 通知配置属性，取 {@code sms} 节点下的服务端点、AccessKeyId 与 AccessKeySecret
   * @return 阿里云短信 Provider 实例，不会为 {@code null}
   */
  @Bean
  @ConditionalOnMissingBean(SmsProvider.class)
  @ConditionalOnProperty(prefix = "ydsz.notify.sms", name = "provider", havingValue = "aliyun")
  public AliyunSmsProvider aliyunSmsProvider(
      RestTemplate restTemplate, NotifyProperties properties) {
    NotifyProperties.SmsConfig sms = properties.getSms();
    LOG.info(
        "[NotifyConfiguration] AliyunSmsProvider bean registered, endpoint={}", sms.getEndpoint());
    return new AliyunSmsProvider(
        restTemplate, sms.getEndpoint(), sms.getAccessKeyId(), sms.getAccessKeySecret());
  }

  // ==================== 健康检查 ====================

  /**
   * 注册通知健康检查指示器 Bean。
   *
   * <p>聚合各渠道策略、重试队列积压、熔断状态，对外暴露通知子系统整体健康度（供 /health 探活）。 依赖 Spring HealthIndicator 类存在时启用；无自定义 Bean
   * 时注册默认实现。
   */
  @Bean
  @ConditionalOnMissingBean(NotifyHealthIndicator.class)
  // CHECKSTYLE.OFF: RegexpSinglelineJava — 字符串常量（注解/反射类名），非代码引用
  @ConditionalOnClass(name = "org.springframework.boot.health.contributor.HealthIndicator")
  // CHECKSTYLE.ON: RegexpSinglelineJava
  public NotifyHealthIndicator notifyHealthIndicator(
      NotifyProperties notifyProperties,
      ObjectProvider<List<NotifyChannelStrategy>> strategiesProvider,
      ObjectProvider<NotifyRetryQueue> retryQueueProvider,
      ObjectProvider<NotifyCircuitBreakerRegistry> circuitBreakerProvider) {
    LOG.info("[NotifyConfiguration] NotifyHealthIndicator bean registered");
    return new NotifyHealthIndicator(
        notifyProperties, strategiesProvider, retryQueueProvider, circuitBreakerProvider);
  }

  // ==================== RestTemplate =====================

  /**
   * 注册通知专用 {@link RestTemplate} Bean。
   *
   * <p>供短信/第三方网关等 HTTP 调用复用，连接/读取超时从 {@code ydsz.notify.http} 配置读取。
   * 使用 {@code @ConditionalOnMissingBean} 允许业务侧提供带拦截器/连接池的定制实例。
   *
   * <p>使用 Apache HttpClient 5 连接池（{@link HttpComponentsClientHttpRequestFactory}），
   * 替代 JDK {@code HttpURLConnection}（{@code SimpleClientHttpRequestFactory}）避免高并发 TIME_WAIT 堆积。
   *
   * <p><b>P2-1 连接池化</b>：连接/读取超时参数由 {@link NotifyProperties.HttpConfig} 提供， 默认 5s 连接、10s
   * 读取，可通过 {@code ydsz.notify.http.connect-timeout-millis} 与 {@code
   * ydsz.notify.http.read-timeout-millis} 调整。
   *
   * @param properties 通知配置属性，取 {@code http} 节点下的连接/读取超时（毫秒）
   * @return 通知专用 {@code RestTemplate} 实例，不会为 {@code null}
   */
  @Bean
  @ConditionalOnMissingBean
  public RestTemplate notifyRestTemplate(NotifyProperties properties) {
    NotifyProperties.HttpConfig httpConfig = properties.getHttp();
    // P2-1: 使用 HttpClient5 连接池（YDIZ-FEIGN-005），替代 SimpleClientHttpRequestFactory
    RequestConfig requestConfig = RequestConfig.custom()
        .setConnectTimeout(Timeout.ofMilliseconds(httpConfig.getConnectTimeoutMillis()))
        .setResponseTimeout(Timeout.ofMilliseconds(httpConfig.getReadTimeoutMillis()))
        .build();
    HttpComponentsClientHttpRequestFactory factory = new HttpComponentsClientHttpRequestFactory(
        HttpClients.custom().setDefaultRequestConfig(requestConfig).build());
    LOG.info(
        "[NotifyConfiguration] notifyRestTemplate 已创建（HttpClient5 连接池），connectTimeout={}ms, readTimeout={}ms",
        httpConfig.getConnectTimeoutMillis(),
        httpConfig.getReadTimeoutMillis());
    return new RestTemplate(factory);
  }

  // ==================== 限流器 ====================

  /**
   * 注册通知限流管理器 Bean。
   *
   * <p>按渠道/租户维度对发送速率进行滑动窗口限流，保护下游网关不被突发流量击穿。 依据 {@code ydsz.notify.ratelimit} 配置初始化；无自定义 Bean
   * 时注册默认实现。
   *
   * <p>P0-1 架构优化：委托 {@link RedisRateLimiter} 实现分布式限流， RedisRateLimiter 不可用时降级为不限制。
   *
   * @param properties 通知配置属性，取 {@code rateLimit} 下的开关、默认请求数上限与时间窗
   * @param redisRateLimiterProvider 分布式限流器提供者，可选依赖； 未装配时限流整体降级为不限制，需留意下游网关可能被突发流量击穿
   * @return 通知限流管理器实例，不会为 {@code null}
   */
  @Bean
  @ConditionalOnMissingBean(NotifyRateLimiterManager.class)
  public NotifyRateLimiterManager notifyRateLimiterManager(
      NotifyProperties properties,
      ObjectProvider<RedisRateLimiter> redisRateLimiterProvider,
      ObjectProvider<NotifyCircuitBreakerRegistry> circuitBreakerRegistryProvider) {
    NotifyProperties.RateLimit rateLimitConfig = properties.getRateLimit();
    RedisRateLimiter redisRateLimiter = redisRateLimiterProvider.getIfAvailable();
    NotifyCircuitBreakerRegistry circuitBreakerRegistry = circuitBreakerRegistryProvider.getIfAvailable();
    LOG.info(
        "[NotifyConfiguration] NotifyRateLimiterManager bean registered, redisRateLimiter={}, "
            + "circuitBreakerRegistry={}, enabled={}, defaultMaxRequests={}, defaultWindowSeconds={}",
        redisRateLimiter != null,
        circuitBreakerRegistry != null,
        rateLimitConfig.isEnabled(),
        rateLimitConfig.getDefaultMaxRequests(),
        rateLimitConfig.getDefaultWindowSeconds());
    return new NotifyRateLimiterManager(rateLimitConfig, redisRateLimiter, circuitBreakerRegistry);
  }

  // ==================== NotifyService ====================

  /**
   * 创建统一消息通知服务，自动收集所有 {@link NotifyChannelStrategy} 实现并组装。
   *
   * <p>集成限流、熔断、降级、去重、指标、审计、偏好、聚合等全部横切关注点。
   *
   * <p>本方法会缓存创建出的实例引用，供 {@link #processRetryQueue()} 与 {@link #flushAggregatedMessages()}
   * 两个定时任务消费，因此同一容器中重复调用会覆盖缓存。
   *
   * @param beanFactory Bean 工厂，用于收集容器中全部 {@link NotifyChannelStrategy} 实现
   * @param templateEngineProvider 模板引擎提供者，可选依赖；装配后会回注到每个渠道策略， 未装配时依赖模板的通知无法渲染
   * @param rateLimiterManagerProvider 限流管理器提供者，可选依赖；未装配时不限制发送速率
   * @param executorProvider 异步执行线程池提供者，限定注入 {@code notifyVirtualThreadExecutor}
   * @param circuitBreakerRegistryProvider 熔断器注册表提供者，可选依赖；未装配时不做熔断保护
   * @param fallbackManagerProvider 渠道降级管理器提供者，可选依赖；未装配时渠道失败不再降级
   * @param auditServiceProvider 审计服务提供者，可选依赖；未装配时不记录发送审计
   * @param metricsProvider 指标采集器提供者，可选依赖；未装配时不采集发送指标
   * @param preferenceManagerProvider 通知偏好管理器提供者，可选依赖；未装配时不按用户偏好过滤渠道
   * @param dedupServiceProvider 去重服务提供者，可选依赖；未装配时不做重复拦截
   * @param aggregatorProvider 消息聚合器提供者，可选依赖；未装配时每条通知立即发送、不做合并
   * @return 统一通知服务实例，不会为 {@code null}
   */
  @Bean
  @ConditionalOnMissingBean(NotifyService.class)
  public NotifyService notifyService(
      ListableBeanFactory beanFactory,
      ObjectProvider<TemplateEngine> templateEngineProvider,
      ObjectProvider<NotifyRateLimiterManager> rateLimiterManagerProvider,
      @Qualifier("notifyVirtualThreadExecutor") ObjectProvider<ExecutorService> executorProvider,
      ObjectProvider<NotifyCircuitBreakerRegistry> circuitBreakerRegistryProvider,
      ObjectProvider<NotifyFallbackManager> fallbackManagerProvider,
      ObjectProvider<NotifyAuditService> auditServiceProvider,
      ObjectProvider<NotifyMetrics> metricsProvider,
      ObjectProvider<NotifyPreferenceManager> preferenceManagerProvider,
      ObjectProvider<NotifyDedupService> dedupServiceProvider,
      ObjectProvider<NotificationAggregator> aggregatorProvider) {
    List<NotifyChannelStrategy> strategies =
        beanFactory.getBeansOfType(NotifyChannelStrategy.class).values().stream().toList();

    TemplateEngine templateEngine = templateEngineProvider.getIfAvailable();
    if (templateEngine != null) {
      for (NotifyChannelStrategy strategy : strategies) {
        strategy.setTemplateEngine(templateEngine);
      }
      LOG.info("[NotifyConfiguration] TemplateEngine 已注入到 {} 个渠道策略", strategies.size());
    }

    NotifyServiceImpl service =
        new NotifyServiceImpl(
            strategies,
            rateLimiterManagerProvider.getIfAvailable(),
            executorProvider.getIfAvailable(),
            circuitBreakerRegistryProvider.getIfAvailable(),
            fallbackManagerProvider.getIfAvailable(),
            auditServiceProvider.getIfAvailable(),
            metricsProvider.getIfAvailable(),
            preferenceManagerProvider.getIfAvailable(),
            dedupServiceProvider.getIfAvailable(),
            aggregatorProvider.getIfAvailable());
    notifyServiceInstance = service;
    return service;
  }

  // ==================== 重试队列 ====================

  /**
   * 注册通知重试队列 Bean。
   *
   * <p>承接发送失败的异步重试；当配置 {@code persistent=true} 时落地 Redis 以保证进程重启后仍可恢复，
   * 否则退化为内存队列（重启即丢）。达到最大重试次数后转交死信处理器。缓存实例引用供定时任务消费。
   *
   * @param properties 通知配置属性，取 {@code retryQueue} 下的持久化开关、最大重试次数与批量大小
   * @param redisTemplateProvider Redis 模板提供者，可选依赖； 当 {@code persistent=true} 且未装配时无法完成持久化落地
   * @param deadLetterHandlerProvider 死信处理器提供者，可选依赖； 未装配时重试次数耗尽的通知被直接丢弃
   * @return 通知重试队列实例，不会为 {@code null}
   */
  @Bean
  @ConditionalOnMissingBean(NotifyRetryQueue.class)
  public NotifyRetryQueue notifyRetryQueue(
      NotifyProperties properties,
      ObjectProvider<StringRedisTemplate> redisTemplateProvider,
      ObjectProvider<DeadLetterHandler> deadLetterHandlerProvider) {
    NotifyProperties.RetryQueueConfig retryConfig = properties.getRetryQueue();
    StringRedisTemplate redisTemplate = redisTemplateProvider.getIfAvailable();
    DeadLetterHandler dlqHandler = deadLetterHandlerProvider.getIfAvailable();

    NotifyRetryQueue queue;
    if (retryConfig.isPersistent()) {
      queue =
          new PersistentNotifyRetryQueue(
              redisTemplate,
              retryConfig.getMaxRetries(),
              retryConfig.getCapacity(),
              retryConfig.getBatchSize(),
              retryConfig.getRedisKeyPrefix(),
              dlqHandler);
      LOG.info(
          "[NotifyConfiguration] PersistentNotifyRetryQueue bean registered, persistent=true, "
              + "maxRetries={}, batchSize={}, redisKeyPrefix={}, dlq={}",
          retryConfig.getMaxRetries(),
          retryConfig.getBatchSize(),
          retryConfig.getRedisKeyPrefix(),
          dlqHandler != null);
    } else {
      queue =
          new PersistentNotifyRetryQueue(
              null,
              retryConfig.getMaxRetries(),
              retryConfig.getCapacity(),
              retryConfig.getBatchSize(),
              null,
              dlqHandler);
      LOG.info(
          "[NotifyConfiguration] In-memory NotifyRetryQueue bean registered, persistent=false, "
              + "maxRetries={}, batchSize={}, dlq={}",
          retryConfig.getMaxRetries(),
          retryConfig.getBatchSize(),
          dlqHandler != null);
    }
    retryQueueInstance = queue;
    return queue;
  }

  // ==================== 异步通知服务 ====================

  /**
   * 注册异步通知服务 Bean。
   *
   * <p>将通知发送异步化，借助虚拟线程池解耦主流程与下游调用，提升吞吐； 失败时回落到重试队列做补偿。无自定义 Bean 时注册默认实现。
   *
   * @param notifyService 统一通知服务，实际执行渠道选择与降级发送
   * @param retryQueue 重试队列，异步发送失败时作为补偿投递入口
   * @param executor 虚拟线程池，限定注入 {@code notifyVirtualThreadExecutor}； 由容器托管生命周期，关闭时未完成任务会被中断
   * @return 异步通知服务实例，不会为 {@code null}
   */
  @Bean
  @ConditionalOnMissingBean(AsyncNotifyService.class)
  public AsyncNotifyService asyncNotifyService(
      NotifyService notifyService,
      NotifyRetryQueue retryQueue,
      @Qualifier("notifyVirtualThreadExecutor") ExecutorService executor) {
    LOG.info("[NotifyConfiguration] AsyncNotifyService bean registered");
    return new AsyncNotifyService(notifyService, retryQueue, executor);
  }

  // ==================== 事务安全通知发布器 ====================

  /**
   * 注册事务安全通知发布器 Bean。
   *
   * <p>保证通知仅在所在数据库事务成功提交后才会真正发出，避免事务回滚却已外发通知的一致性问题。 借助 {@link ApplicationEventPublisher}
   * 在事务提交后触发。无自定义 Bean 时注册默认实现。
   *
   * @param asyncNotifyService 异步通知服务，事务真正提交后由其完成投递
   * @param eventPublisher 应用事件发布器，借助事务提交回调解耦发布动作与业务事务
   * @return 事务安全通知发布器实例，不会为 {@code null}
   */
  @Bean
  @ConditionalOnMissingBean(TransactionalNotifyPublisher.class)
  public TransactionalNotifyPublisher transactionalNotifyPublisher(
      AsyncNotifyService asyncNotifyService, ApplicationEventPublisher eventPublisher) {
    LOG.info("[NotifyConfiguration] TransactionalNotifyPublisher bean registered");
    return new TransactionalNotifyPublisher(eventPublisher, asyncNotifyService);
  }

  // ==================== 虚拟线程池 =====================

  /**
   * 注册通知共享虚拟线程池 Bean（向后兼容，供异步通知服务使用）。
   *
   * <p>为异步发送、聚合刷新等提供高并发、低开销的虚拟线程执行器；{@code destroyMethod="shutdown"} 确保容器关闭时优雅回收。 以命名 bean
   * 避免与业务线程池冲突；无同名 Bean 时注册默认实现。
   *
   * <p><b>P0-1 渠道隔离</b>：各渠道内部异步/批量操作已迁移至渠道专属线程池， 本池主要供 {@link AsyncNotifyService} 和 {@link NotifyServiceImpl}
   * 的并行批量发送使用。
   *
   * @return 虚拟线程池实例，不会为 {@code null}；容器关闭时通过 {@code shutdown} 优雅回收
   */
  @Bean(destroyMethod = "shutdown")
  @ConditionalOnMissingBean(name = "notifyVirtualThreadExecutor")
  public ExecutorService notifyVirtualThreadExecutor() {
    LOG.info("[NotifyConfiguration] 创建共享虚拟线程池 notifyVirtualThreadExecutor（向后兼容）");
    return ExecutorUtils.newVirtualThreadExecutor("notify-virtual-");
  }

  /**
   * 注册邮件渠道专属虚拟线程池 Bean。
   *
   * <p>用于 {@link com.njydsz.common.notify.channel.EmailNotifySender} 内部的异步发送和批量发送，
   * 与其他渠道线程池隔离，避免大附件邮件阻塞短信/IM 渠道的低延迟操作。
   *
   * <p><b>P0-1 渠道隔离</b>：消除所有渠道共享单一线程池导致的资源耦合风险。
   *
   * @return 邮件渠道虚拟线程池实例，不会为 {@code null}
   */
  @Bean(destroyMethod = "shutdown")
  @ConditionalOnMissingBean(name = "notifyEmailExecutor")
  public ExecutorService notifyEmailExecutor() {
    LOG.info("[NotifyConfiguration] 创建邮件渠道专属虚拟线程池 notifyEmailExecutor");
    return ExecutorUtils.newVirtualThreadExecutor("notify-email-");
  }

  /**
   * 注册短信渠道专属虚拟线程池 Bean。
   *
   * <p>用于 {@link com.njydsz.common.notify.channel.SmsNotifySender} 内部的异步发送操作，
   * 与其他渠道线程池隔离，保证短信高延迟敏感场景不受其他渠道影响。
   *
   * <p><b>P0-1 渠道隔离</b>：消除渠道间资源耦合。
   *
   * @return 短信渠道虚拟线程池实例，不会为 {@code null}
   */
  @Bean(destroyMethod = "shutdown")
  @ConditionalOnMissingBean(name = "notifySmsExecutor")
  public ExecutorService notifySmsExecutor() {
    LOG.info("[NotifyConfiguration] 创建短信渠道专属虚拟线程池 notifySmsExecutor");
    return ExecutorUtils.newVirtualThreadExecutor("notify-sms-");
  }

  /**
   * 注册 IM 渠道专属虚拟线程池 Bean。
   *
   * <p>用于企业微信、钉钉、飞书三个 Webhook 渠道的内部异步操作， 与其他渠道线程池隔离。
   *
   * <p><b>P0-1 渠道隔离</b>：三个 IM 渠道共享同一池，因为它们都是轻量 HTTP 调用，延迟特征相似。
   *
   * @return IM 渠道虚拟线程池实例，不会为 {@code null}
   */
  @Bean(destroyMethod = "shutdown")
  @ConditionalOnMissingBean(name = "notifyImExecutor")
  public ExecutorService notifyImExecutor() {
    LOG.info("[NotifyConfiguration] 创建 IM 渠道专属虚拟线程池 notifyImExecutor");
    return ExecutorUtils.newVirtualThreadExecutor("notify-im-");
  }

  /**
   * 注册站内信渠道专属虚拟线程池 Bean。
   *
   * <p>用于 {@link com.njydsz.common.notify.channel.InsiteNotifySender} 内部的异步操作，
   * 与其他渠道线程池隔离。
   *
   * <p><b>P0-1 渠道隔离</b>：站内信操作主要是 Redis 调用，延迟极低，需要独立线程池。
   *
   * @return 站内信渠道虚拟线程池实例，不会为 {@code null}
   */
  @Bean(destroyMethod = "shutdown")
  @ConditionalOnMissingBean(name = "notifyInsiteExecutor")
  public ExecutorService notifyInsiteExecutor() {
    LOG.info("[NotifyConfiguration] 创建站内信渠道专属虚拟线程池 notifyInsiteExecutor");
    return ExecutorUtils.newVirtualThreadExecutor("notify-insite-");
  }

  // ==================== 定时任务 ====================

  /**
   * 定时消费重试队列。
   *
   * <p>调度周期由 {@code ydsz.notify.scheduler.retry-queue-fixed-delay-ms} 控制，默认 5000ms。
   * <p><b>YDIZ-CONC-006 豁免说明</b>：节点本地队列：仅消费本节点内存重试队列
   */
  @Scheduled(fixedDelayString = "${ydsz.notify.scheduler.retry-queue-fixed-delay-ms:5000}")
  public void processRetryQueue() {
    if (notifyServiceInstance != null
        && retryQueueInstance != null
        && retryQueueInstance.getQueueSize() > 0) {
      LOG.debug("[NotifyRetryQueue] 开始消费重试队列, queueSize={}", retryQueueInstance.getQueueSize());
      int processed = retryQueueInstance.retryBatch(notifyServiceInstance);
      if (processed > 0) {
        LOG.info(
            "[NotifyRetryQueue] 批量重试完成, queueSize={}, 本次处理={}",
            retryQueueInstance.getQueueSize(),
            processed);
      }
    }
  }

  /**
   * 定时刷新聚合消息缓冲区。
   *
   * <p>调度周期由 {@code ydsz.notify.scheduler.aggregate-flush-fixed-delay-ms} 控制，默认 30000ms。
   * <p><b>YDIZ-CONC-006 豁免说明</b>：节点本地缓冲区：仅刷新本节点聚合消息缓冲
   */
  @Scheduled(fixedDelayString = "${ydsz.notify.scheduler.aggregate-flush-fixed-delay-ms:30000}")
  public void flushAggregatedMessages() {
    if (notifyServiceInstance != null) {
      notifyServiceInstance.flushAggregatedMessages();
    }
  }

  // ==================== 通知辅助类 ====================

  /**
   * 注册通知辅助工具类 Bean。
   *
   * <p>封装面向业务代码的便捷发送 API，屏蔽底层渠道选择/降级/异步等复杂度。 依赖统一通知服务；无自定义 Bean 时注册默认实现。
   *
   * @param notifyService 统一通知服务，所有便捷发送 API 最终都委派给它执行
   * @return 通知辅助类实例，不会为 {@code null}
   */
  @Bean
  @ConditionalOnMissingBean(NotifyHelper.class)
  public NotifyHelper notifyHelper(NotifyService notifyService) {
    LOG.info("[NotifyConfiguration] NotifyHelper bean registered");
    return new NotifyHelper(notifyService);
  }
}
