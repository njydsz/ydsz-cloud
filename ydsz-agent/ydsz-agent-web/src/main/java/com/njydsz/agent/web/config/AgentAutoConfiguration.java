package com.njydsz.agent.web.config;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.stream.Collectors;

import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;

import com.njydsz.agent.domain.code.CodeExecutionService;
import com.njydsz.agent.domain.config.AgentProperties;
import com.njydsz.agent.domain.config.properties.LlmProperties;
import com.njydsz.agent.domain.config.properties.MemoryProperties;
import com.njydsz.agent.domain.config.properties.ProviderProperties;
import com.njydsz.agent.domain.config.properties.RagProperties;
import com.njydsz.agent.domain.config.properties.RerankerProperties;
import com.njydsz.agent.domain.context.ContextCompressor;
import com.njydsz.agent.domain.conversation.ConversationMemory;
import com.njydsz.agent.domain.gateway.DagCheckpointStore;
import com.njydsz.agent.domain.gateway.LlmClient;
import com.njydsz.agent.domain.gateway.PromptTemplateProvider;
import com.njydsz.agent.domain.guardrail.InputGuardrail;
import com.njydsz.agent.domain.guardrail.OutputGuardrail;
import com.njydsz.agent.domain.insight.InsightReportGenerator;
import com.njydsz.agent.domain.insight.InsightReportRepository;
import com.njydsz.agent.domain.insight.InsightReportService;
import com.njydsz.agent.domain.insight.ReportRenderer;
import com.njydsz.agent.domain.json.AgentJsonModule;
import com.njydsz.agent.domain.knowledge.EntityExtractionService;
import com.njydsz.agent.domain.middleware.MiddlewareChain;
import com.njydsz.agent.domain.profile.UserProfileRepository;
import com.njydsz.agent.domain.profile.UserProfileService;
import com.njydsz.agent.domain.rag.EmbeddingClient;
import com.njydsz.agent.domain.rag.Reranker;
import com.njydsz.agent.domain.rag.TextChunker;
import com.njydsz.agent.domain.rag.VectorStore;
import com.njydsz.agent.domain.repository.AgentTraceRepository;
import com.njydsz.agent.domain.repository.AgentTraceStepRepository;
import com.njydsz.agent.domain.repository.TokenUsageRecordRepository;
import com.njydsz.agent.domain.skill.SkillContentGenerator;
import com.njydsz.agent.domain.text2sql.SchemaRecallService;
import com.njydsz.agent.domain.text2sql.SemanticConsistencyChecker;
import com.njydsz.agent.domain.tool.SemanticToolSearchService;
import com.njydsz.agent.domain.tool.ToolRegistry;
import com.njydsz.agent.domain.trace.AgentSpanExporter;
import com.njydsz.agent.domain.trace.TraceRecorder;
import com.njydsz.agent.domain.workspace.AgentWorkspaceStore;
import com.njydsz.agent.infra.cache.CacheKeyBuilder;
import com.njydsz.agent.infra.code.NoopCodeExecutionService;
import com.njydsz.agent.infra.guardrail.PiiMaskingGuardrail;
import com.njydsz.agent.infra.guardrail.PromptInjectionGuardrail;
import com.njydsz.agent.infra.insight.HtmlReportRenderer;
import com.njydsz.agent.infra.insight.LlmInsightReportGenerator;
import com.njydsz.agent.infra.knowledge.LlmEntityExtractionService;
import com.njydsz.agent.infra.llm.CachedLlmClient;
import com.njydsz.agent.infra.llm.CompatibleLlmClient;
import com.njydsz.agent.infra.llm.LlmClientRouter;
import com.njydsz.agent.infra.llm.ResilientLlmClient;
import com.njydsz.agent.infra.llm.SemanticLlmCache;
import com.njydsz.agent.infra.memory.RedisConversationMemory;
import com.njydsz.agent.infra.memory.SummaryConversationMemory;
import com.njydsz.agent.infra.rag.CompatibleEmbeddingClient;
import com.njydsz.agent.infra.rag.HttpReranker;
import com.njydsz.agent.infra.rag.HybridRetriever;
import com.njydsz.agent.infra.rag.IdentityReranker;
import com.njydsz.agent.infra.rag.InMemoryVectorStore;
import com.njydsz.agent.infra.rag.LlmSemanticTextChunker;
import com.njydsz.agent.infra.rag.PgVectorStore;
import com.njydsz.agent.infra.rag.RegexTextChunker;
import com.njydsz.agent.infra.rag.SimpleTextChunker;
import com.njydsz.agent.infra.skill.LlmSkillContentGenerator;
import com.njydsz.agent.infra.text2sql.LlmClientBasedSchemaRecallService;
import com.njydsz.agent.infra.text2sql.LlmClientBasedSemanticConsistencyChecker;
import com.njydsz.agent.infra.tool.DefaultToolRegistry;
import com.njydsz.agent.infra.tool.EmbeddingSemanticToolSearchService;
import com.njydsz.agent.infra.tool.McpClientProviderRouter;
import com.njydsz.agent.infra.tool.McpToolAdapter;
import com.njydsz.agent.infra.tool.SseMcpClientProvider;
import com.njydsz.agent.infra.tool.StreamableHttpMcpClientProvider;
import com.njydsz.agent.infra.tool.ToolAnnotationScanner;
import com.njydsz.agent.infra.trace.ExportingTraceRecorder;
import com.njydsz.agent.infra.trace.InMemoryTraceRecorder;
import com.njydsz.agent.server.agent.AgentFactory;
import com.njydsz.agent.server.agent.DagDslParser;
import com.njydsz.agent.server.agent.DagOrchestrationExecutor;
import com.njydsz.agent.server.agent.SupervisorAgentExecutor;
import com.njydsz.agent.server.analytics.CostAnalysisService;
import com.njydsz.agent.server.chat.AgentRequestGuard;
import com.njydsz.agent.server.chat.GuardrailService;
import com.njydsz.agent.server.execution.ExecutionPauseService;
import com.njydsz.agent.server.harness.AgentHarness;
import com.njydsz.agent.server.health.AgentHealthIndicator;
import com.njydsz.agent.server.insight.InsightReportServiceImpl;
import com.njydsz.agent.server.metrics.AgentMetrics;
import com.njydsz.agent.server.metrics.AgentRuntimeMetrics;
import com.njydsz.agent.server.profile.LlmProfileAnalyzer;
import com.njydsz.agent.server.profile.UserProfileServiceImpl;
import com.njydsz.agent.server.rag.RagService;
import com.njydsz.common.core.feature.FeatureFlagService;
import com.njydsz.common.json.YdszJson;
import com.njydsz.common.locales.util.I18nMessages;
import com.njydsz.common.lock.core.DistributedLocker;
import com.njydsz.common.redis.service.RedisRateLimiter;
import com.njydsz.common.redis.service.ops.RedisCollectionOps;
import com.njydsz.common.redis.service.ops.RedisStringOps;
import com.njydsz.common.safe.alert.SecurityEventPublisher;
import com.njydsz.common.thread.util.ExecutorUtils;

/**
 * Agent 模块自动配置（DDD 分层：由 web 层负责依赖注入编排）。
 *
 * <p>承担 ydsz-agent 微服务的核心 Bean 注册职责，包括 LLM 客户端、对话记忆、工具注册、
 * RAG（向量存储+Embedding）、护栏（输入/输出）、指标采集、Agent 工厂、Token 成本核算、
 * DAG 编排执行器、健康检查等。
 *
 * <p><b>DDD 合规说明：</b>原位于 server 层的配置类依赖大量 infra 实现类，违反「server 层不依赖 infra 层」原则。
 * 现移至 web 层（依赖注入编排层），server 层仅依赖 domain 接口。
 *
 * @author ydsz
 * @since 26.09.24
 */
@Configuration
@EnableScheduling
@EnableConfigurationProperties(AgentProperties.class)
@ConditionalOnProperty(
    prefix = "ydsz.agent",
    name = "enabled",
    havingValue = "true",
    matchIfMissing = true)
@Slf4j
public class AgentAutoConfiguration {

  /** 会话记忆列表最大长度的兜底下限 */
  private static final int MIN_MEMORY_LIST_SIZE = 50;

  /**
   * 注册 Agent 领域模型的 JSON 序列化模块。
   *
   * @return JSON 模块实例，无条件注册
   */
  @Bean
  public AgentJsonModule agentJsonModule() {
    return new AgentJsonModule();
  }

  /**
   * 装配基于 LLM 的实体抽取服务。
   *
   * <p>仅当 LLM 客户端可用时注册，避免 LlmClient Bean 缺失时启动失败。
   *
   * @param llmClient LLM 客户端
   * @return 实体抽取服务实例
   */
  @Bean
  @ConditionalOnBean(LlmClient.class)
  @ConditionalOnMissingBean(EntityExtractionService.class)
  public EntityExtractionService entityExtractionService(LlmClient llmClient) {
    return new LlmEntityExtractionService(llmClient);
  }

  /**
   * 装配 LLM 客户端路由器，作为所有模型调用的统一入口。
   *
   * @param properties Agent 配置
   * @return 路由器实例
   */
  @Bean
  @ConditionalOnMissingBean(LlmClient.class)
  public LlmClient llmClient(
      AgentProperties properties,
      AgentMetrics agentMetrics,
      ObjectProvider<RedisStringOps> redisStringOpsProvider,
      ObjectProvider<RedisCollectionOps> redisCollectionOpsProvider,
      CacheKeyBuilder cacheKeyBuilder,
      ObjectProvider<SecurityEventPublisher> securityEventPublisherProvider) {
    LlmClientRouter router = new LlmClientRouter();
    LlmProperties llmConfig = properties.getLlm();

    // 注册默认 Provider（经熔断器包装后注册到路由器）
    CompatibleLlmClient defaultClient =
        new CompatibleLlmClient(
            llmConfig.getDefaultProvider(),
            llmConfig.getBaseUrl(),
            llmConfig.getApiKey(),
            llmConfig.getTimeoutSeconds());
    SecurityEventPublisher securityEventPublisher = securityEventPublisherProvider.getIfAvailable();
    String defaultProviderName = llmConfig.getDefaultProvider();
    router.register(new ResilientLlmClient(defaultClient, defaultProviderName,
        CircuitBreakerRegistry.ofDefaults(), securityEventPublisher));

    // 注册额外 Provider（多模型 + Fallback 链，每个独立熔断）
    if (llmConfig.getProviders() != null) {
      for (var entry : llmConfig.getProviders().entrySet()) {
        ProviderProperties pc = entry.getValue();
        if (!pc.isEnabled()) {
          continue;
        }
        String providerName = pc.getName() != null ? pc.getName() : entry.getKey();
        CompatibleLlmClient client =
            new CompatibleLlmClient(
                providerName, pc.getBaseUrl(), pc.getApiKey(), llmConfig.getTimeoutSeconds());
        router.register(new ResilientLlmClient(client, providerName,
            CircuitBreakerRegistry.ofDefaults(), securityEventPublisher));
      }
    }

    // 启用语义缓存时包装路由器
    if (properties.getCache().isEnabled()) {
      RedisStringOps redisStringOps = redisStringOpsProvider.getIfAvailable();
      RedisCollectionOps redisCollectionOps = redisCollectionOpsProvider.getIfAvailable();
      if (redisStringOps != null && redisCollectionOps != null) {
        SemanticLlmCache cache =
            new SemanticLlmCache(
                redisStringOps,
                redisCollectionOps,
                Duration.ofMinutes(properties.getCache().getTtlMinutes()),
                properties.getCache().getMaxSize(),
                properties.getCache().getL1MaxSize(),
                properties.getCache().getL1ExpireMinutes(),
                cacheKeyBuilder);
        log.info(
            "[Agent] LLM 语义缓存已启用, L2 ttl={}min, L2 maxSize={}, L1 maxSize={}, L1 expire={}min",
            properties.getCache().getTtlMinutes(),
            properties.getCache().getMaxSize(),
            properties.getCache().getL1MaxSize(),
            properties.getCache().getL1ExpireMinutes());
        return new CachedLlmClient(router, cache, agentMetrics);
      }
      log.warn("[Agent] 语义缓存配置为开启但 Redis 操作组件不可用，跳过缓存");
    }
    return router;
  }

  /**
   * 装配基于 Redis 的对话记忆存储。
   *
   * @param stringOps Redis String 操作组件
   * @param collectionOps Redis 集合操作组件
   * @param properties Agent 配置
   * @param llmClient LLM 客户端
   * @return 记忆实现
   */
  @Bean
  @ConditionalOnMissingBean(ConversationMemory.class)
  public ConversationMemory conversationMemory(
      RedisStringOps stringOps,
      RedisCollectionOps collectionOps,
      AgentProperties properties,
      LlmClient llmClient) {
    MemoryProperties memoryConfig = properties.getMemory();
    int maxMessages = memoryConfig.getMaxMessages();
    int maxListSize = Math.max(maxMessages * 2, MIN_MEMORY_LIST_SIZE);
    RedisConversationMemory redisMemory =
        new RedisConversationMemory(
            stringOps, collectionOps, memoryConfig.getTtlHours(), maxListSize);
    if (memoryConfig.isSummaryEnabled()) {
      log.info(
          "[Agent] 启用摘要压缩记忆: threshold={}, keepRecent={}",
          memoryConfig.getSummaryThreshold(),
          memoryConfig.getSummaryKeepRecent());
      return new SummaryConversationMemory(
          redisMemory,
          llmClient,
          properties.getLlm().getDefaultModel(),
          memoryConfig.getSummaryThreshold(),
          memoryConfig.getSummaryKeepRecent(),
          stringOps);
    }
    return redisMemory;
  }

  /**
   * 装配工具注册中心。
   *
   * <p>从配置中读取工具执行超时，注入到注册中心用于超时控制。
   *
   * @param properties Agent 配置，提供工具超时参数
   * @return 工具注册中心
   */
  @Bean
  @ConditionalOnMissingBean(ToolRegistry.class)
  public ToolRegistry toolRegistry(AgentProperties properties, I18nMessages i18nMessages) {
    int timeout = properties.getTool().getTimeoutSeconds();
    return new DefaultToolRegistry(timeout, i18nMessages);
  }

  /**
   * 装配注解式工具扫描器。
   *
   * @param toolRegistry 扫描结果写入的目标注册中心
   * @return 扫描器
   */
  @Bean
  @ConditionalOnMissingBean(ToolAnnotationScanner.class)
  public ToolAnnotationScanner toolAnnotationScanner(ToolRegistry toolRegistry, I18nMessages i18nMessages) {
    return new ToolAnnotationScanner(toolRegistry, i18nMessages);
  }

  /**
   * 装配语义 Tool 搜索服务。
   *
   * <p>基于 embedding 相似度实现自然语言查询工具匹配，
   * LLM 不可用时自动降级为字符串包含匹配。
   *
   * @param llmClient LLM 客户端（用于获取 embedding 向量）
   * @param toolRegistry 工具注册中心
   * @return 语义搜索服务实例
   */
  @Bean
  public SemanticToolSearchService semanticToolSearchService(
      LlmClient llmClient, ToolRegistry toolRegistry) {
    return new EmbeddingSemanticToolSearchService(llmClient, toolRegistry);
  }

  /**
   * 装配执行链路记录器（带 Span 导出装饰）。
   *
   * <p>当 {@link AgentSpanExporter} Bean 存在时（由 {@code AgentOtelAutoConfiguration} 注册 OTel 导出器或空操作导出器），
   * 将底层链路记录器（PG/Memory）包装在 {@link ExportingTraceRecorder} 中，
   * 使每次 startTrace/recordStep/endTrace 时同步向可观测性后端传输 Span。
   *
   * @param traceRepository 链路主表 Repository
   * @param traceStepRepository 链路步骤表 Repository
   * @param spanExporterProvider Span 导出器（可能不存在）
   * @return 链路记录器（已包装导出逻辑）
   */
  @Bean
  @ConditionalOnMissingBean(TraceRecorder.class)
  public TraceRecorder traceRecorder(
      AgentTraceRepository traceRepository,
      AgentTraceStepRepository traceStepRepository,
      ObjectProvider<AgentSpanExporter> spanExporterProvider) {
    TraceRecorder inner;
    if (traceRepository != null && traceStepRepository != null) {
      inner = traceRepository.createTraceRecorder(traceStepRepository);
      log.info("[Agent] 使用数据库链路记录器 PgTraceRecorder");
    } else {
      inner = new InMemoryTraceRecorder();
      log.info("[Agent] 降级使用内存链路记录器 InMemoryTraceRecorder");
    }
    AgentSpanExporter exporter = spanExporterProvider.getIfAvailable();
    if (exporter != null) {
      log.info("[Agent] 链路记录器已包装 Span 导出: {}", exporter.getClass().getSimpleName());
      return new ExportingTraceRecorder(inner, exporter);
    }
    return inner;
  }

  /**
   * 装配提示词注入防护（输入侧护栏）。
   *
   * @return 输入护栏实例
   */
  @Bean
  @ConditionalOnMissingBean(InputGuardrail.class)
  @ConditionalOnProperty(prefix = "ydsz.agent.guardrail", name = "promptInjectionEnabled", havingValue = "true")
  public InputGuardrail promptInjectionGuardrail(I18nMessages i18nMessages) {
    return new PromptInjectionGuardrail(i18nMessages);
  }

  /**
   * 装配 PII 脱敏护栏（输出侧护栏）。
   *
   * @return 输出护栏实例
   */
  @Bean
  @ConditionalOnMissingBean(OutputGuardrail.class)
  public OutputGuardrail piiMaskingGuardrail() {
    return new PiiMaskingGuardrail();
  }

  /**
   * 装配 Embedding 客户端。
   *
   * @param properties Agent 配置
   * @return Embedding 客户端
   */
  @Bean
  @ConditionalOnMissingBean(EmbeddingClient.class)
  public EmbeddingClient embeddingClient(AgentProperties properties) {
    RagProperties ragConfig = properties.getRag();
    String apiKey =
        ragConfig.getEmbeddingApiKey().isEmpty()
            ? properties.getLlm().getApiKey()
            : ragConfig.getEmbeddingApiKey();
    String baseUrl =
        ragConfig.getEmbeddingBaseUrl().isEmpty()
            ? properties.getLlm().getBaseUrl()
            : ragConfig.getEmbeddingBaseUrl();
    return new CompatibleEmbeddingClient(
        baseUrl, apiKey, ragConfig.getEmbeddingModel(), ragConfig.getDimension());
  }

  /**
   * 装配文本分块器。
   *
   * <p>根据配置选择分块策略：simple（默认固定分块）、regex（正则分隔符）、llm（LLM 语义感知分块）。
   *
   * @param properties Agent 配置
   * @param llmClient LLM 客户端（llm 策略需要）
   * @return 分块器
   */
  @Bean
  @ConditionalOnMissingBean(TextChunker.class)
  public TextChunker textChunker(AgentProperties properties, LlmClient llmClient) {
    RagProperties ragConfig = properties.getRag();
    String strategy = ragConfig.getChunkStrategy();
    if ("regex".equalsIgnoreCase(strategy)) {
      log.info("[Agent] 使用正则分块策略: separator={}", ragConfig.getChunkSeparator());
      return new RegexTextChunker(ragConfig.getChunkSize(), ragConfig.getChunkOverlap(), ragConfig.getChunkSeparator());
    }
    if ("llm".equalsIgnoreCase(strategy)) {
      log.info("[Agent] 使用 LLM 语义分块策略: model={}", properties.getLlm().getDefaultModel());
      return new LlmSemanticTextChunker(
          llmClient, properties.getLlm().getDefaultModel(), ragConfig.getChunkSize());
    }
    return new SimpleTextChunker(ragConfig.getChunkSize(), ragConfig.getChunkOverlap());
  }

  /**
   * 装配向量存储。
   *
   * @param properties Agent 配置
   * @param embeddingClient 向量化客户端
   * @param jdbcTemplate 数据源模板
   * @return 向量存储实现
   */
  @Bean
  @ConditionalOnMissingBean(VectorStore.class)
  @SuppressWarnings("YDIZ-COMMON-051")
  public VectorStore vectorStore(
      AgentProperties properties, EmbeddingClient embeddingClient, JdbcTemplate jdbcTemplate) {
    RagProperties ragConfig = properties.getRag();
    if ("pgvector".equalsIgnoreCase(ragConfig.getVectorStore())) {
      PgVectorStore pgStore =
          new PgVectorStore(jdbcTemplate, embeddingClient, ragConfig.isTenantIsolation());
      if (pgStore.isAvailable()) {
        return pgStore;
      }
    }
    return new InMemoryVectorStore(embeddingClient, ragConfig.isTenantIsolation());
  }

  /**
   * 装配 Agent 指标采集组件。
   *
   * @return 指标组件
   */
  @Bean
  @ConditionalOnMissingBean(AgentMetrics.class)
  public AgentMetrics agentMetrics() {
    return new AgentMetrics();
  }

  /**
   * 装配 Agent 运行态指标采集组件。
   *
   * @return 运行态指标组件
   */
  @Bean
  @ConditionalOnMissingBean(AgentRuntimeMetrics.class)
  public AgentRuntimeMetrics agentRuntimeMetrics() {
    return new AgentRuntimeMetrics();
  }

  /**
   * 装配 Token 成本核算服务。
   *
   * @param tokenUsageRecordRepository Token 用量记录 Repository
   * @param properties Agent 配置
   * @return 成本分析服务
   */
  @Bean
  @ConditionalOnMissingBean(CostAnalysisService.class)
  public CostAnalysisService costAnalysisService(
      TokenUsageRecordRepository tokenUsageRecordRepository, AgentProperties properties) {
    Map<String, Double> rawPrices = properties.getLlm().getModelPrices();
    if (rawPrices != null && !rawPrices.isEmpty()) {
      // 将 Map<String, Double> 转换为 Map<String, BigDecimal>，避免浮点精度丢失
      Map<String, BigDecimal> prices =
          rawPrices.entrySet().stream()
              .collect(
                  Collectors.toMap(
                      Map.Entry::getKey, e -> BigDecimal.valueOf(e.getValue()), (v1, v2) -> v1));
      return new CostAnalysisService(tokenUsageRecordRepository, prices);
    }
    return new CostAnalysisService(tokenUsageRecordRepository);
  }

  /**
   * 装配 Agent 请求准入卫士。
   *
   * @param stringOps Redis String 操作组件
   * @param distributedLocker 分布式锁实例（幂等去重）
   * @param redisRateLimiter 分布式限流器（Lua 原子 INCR+EXPIRE）
   * @param properties Agent 配置（限流阈值）
   * @return 请求卫士
   */
  @Bean
  @ConditionalOnMissingBean(AgentRequestGuard.class)
  @ConditionalOnBean(DistributedLocker.class)
  public AgentRequestGuard agentRequestGuard(
      RedisStringOps stringOps,
      DistributedLocker distributedLocker,
      RedisRateLimiter redisRateLimiter,
      AgentProperties properties) {
    return new AgentRequestGuard(
        stringOps,
        distributedLocker,
        redisRateLimiter,
        properties.getGuardrail().getIdempotentTtl(),
        properties.getGuardrail().getRateWindow(),
        properties.getGuardrail().getMaxRequestsPerMinute());
  }

  /**
   * 装配护栏编排服务。
   *
   * @param inputGuardrails 输入护栏集合
   * @param outputGuardrails 输出护栏集合
   * @param agentMetrics 指标组件
   * @param properties Agent 配置（输出护栏拒绝文案）
   * @return 护栏服务
   */
  @Bean
  @ConditionalOnMissingBean(GuardrailService.class)
  public GuardrailService guardrailService(
      List<InputGuardrail> inputGuardrails,
      List<OutputGuardrail> outputGuardrails,
      AgentMetrics agentMetrics,
      AgentProperties properties) {
    return new GuardrailService(
        inputGuardrails, outputGuardrails, agentMetrics, properties.getGuardrail().getRejectionMessage());
  }

  /**
   * 装配 MCP 工具适配器。
   *
   * <p>使用路由器根据每个 Server 的 transportType 自动选择对应传输实现。
   *
   * @param properties Agent 配置
   * @param toolRegistry 目标工具注册中心
   * @return MCP 工具适配器
   */
  @Bean
  @ConditionalOnProperty(prefix = "ydsz.agent.mcp", name = "enabled", havingValue = "true")
  public McpToolAdapter mcpToolAdapter(AgentProperties properties, ToolRegistry toolRegistry,
      I18nMessages i18nMessages) {
    SseMcpClientProvider sseProvider = new SseMcpClientProvider();
    StreamableHttpMcpClientProvider streamableHttpProvider = new StreamableHttpMcpClientProvider();
    McpClientProviderRouter router = new McpClientProviderRouter(sseProvider, streamableHttpProvider);
    McpToolAdapter adapter = new McpToolAdapter(router, properties.getMcp(), i18nMessages);
    adapter
        .discoverAllTools()
        .forEach(
            toolDef ->
                toolRegistry.register(
                    toolDef.getName(),
                    call -> adapter.executeTool(toolDef.getName(), YdszJson.toJson(call))));
    log.info("[Agent] MCP 工具注册完成, serverCount={}", properties.getMcp().getServers().size());
    return adapter;
  }

  /**
   * 装配 Agent 工厂。
   *
   * @param llmClient 模型调用入口
   * @param memory 对话记忆
   * @param toolRegistry 工具注册中心
   * @param properties Agent 配置
   * @param ragService 知识检索服务
   * @param traceRecorder 执行链路记录器
   * @param agentMetrics 指标采集组件
   * @param costAnalysisService Token 成本核算服务
   * @param guardrailService 护栏编排服务
   * @param promptTemplateProvider Prompt 模板提供者
   * @param dagExecutor DAG 编排执行器
   * @param supervisorExecutor Supervisor 执行器
   * @return Agent 工厂
   */
  @Bean
  @ConditionalOnMissingBean(AgentFactory.class)
  public AgentFactory agentFactory(
      LlmClient llmClient,
      ConversationMemory memory,
      ToolRegistry toolRegistry,
      AgentProperties properties,
      RagService ragService,
      TraceRecorder traceRecorder,
      AgentMetrics agentMetrics,
      CostAnalysisService costAnalysisService,
      GuardrailService guardrailService,
      PromptTemplateProvider promptTemplateProvider,
      @Lazy DagOrchestrationExecutor dagExecutor,
      @Lazy SupervisorAgentExecutor supervisorExecutor,
      ObjectProvider<MiddlewareChain> middlewareChainProvider,
      ExecutionPauseService pauseService,
      I18nMessages i18nMessages,
      ObjectProvider<FeatureFlagService> featureFlagServiceProvider) {
    return new AgentFactory(
        llmClient,
        memory,
        toolRegistry,
        properties,
        ragService,
        traceRecorder,
        agentMetrics,
        costAnalysisService,
        guardrailService,
        promptTemplateProvider,
        dagExecutor,
        supervisorExecutor,
        middlewareChainProvider,
        pauseService,
        i18nMessages,
        featureFlagServiceProvider.getIfAvailable());
  }

  /**
   * 装配 Agent Harness（生产就绪执行入口）。
   *
   * <p>把「工作区生命周期 + 上下文预算守门 + 溢出重试」收敛到执行链入口，
   * 执行器只保留推理与工具调用职责（P0-1：消除 AgentHarness 裸奔资产）。
   *
   * <p>各可选能力以 {@link ObjectProvider} 注入，未装配时对应能力自动降级：
   * 无工作区存储 → 跳过工作区；无压缩策略 → 仅做预算裁剪不压缩。
   *
   * <p>参数默认值与 {@link AgentHarness#DEFAULT_CONTEXT_TOKEN_BUDGET} 保持一致，
   * 可通过 {@code ydsz.agent.harness.*} 覆盖。
   *
   * @param workspaceStoreProvider 工作区存储（可选）
   * @param memory 对话记忆（上下文预算守门数据源）
   * @param contextCompressorProvider 上下文压缩策略（可选）
   * @param maxRetryOnOverflow 上下文溢出最大重试次数
   * @param contextTokenBudget 上下文 Token 预算（估算值）
   * @return Agent Harness 实例
   */
  @Bean
  @ConditionalOnMissingBean(AgentHarness.class)
  public AgentHarness agentHarness(
      ObjectProvider<AgentWorkspaceStore> workspaceStoreProvider,
      ConversationMemory memory,
      ObjectProvider<ContextCompressor> contextCompressorProvider,
      @Value("${ydsz.agent.harness.max-retry-on-overflow:1}") int maxRetryOnOverflow,
      @Value("${ydsz.agent.harness.context-token-budget:12000}") int contextTokenBudget) {
    return AgentHarness.builder()
        .workspaceStore(workspaceStoreProvider.getIfAvailable())
        .memory(memory)
        .contextCompressor(contextCompressorProvider.getIfAvailable())
        .maxRetryOnOverflow(maxRetryOnOverflow)
        .contextTokenBudget(contextTokenBudget)
        .build();
  }

  /**
   * 创建 DAG 编排执行器使用的虚拟线程池。
   *
   * <p>DAG 节点执行是 IO 密集型（LLM HTTP 调用），使用虚拟线程可在等待响应时自动卸载，
   * 不占用平台线程，支撑更高并发度。
   *
   * @return 虚拟线程 ExecutorService，Bean 名 {@code agentDagExecutor}
   */
  @Bean(name = "agentDagExecutor")
  @ConditionalOnMissingBean(name = "agentDagExecutor")
  public ExecutorService agentDagExecutor() {
    log.info("[Agent-AutoConfig] 注册 DAG 虚拟线程池 agentDagExecutor");
    return ExecutorUtils.newVirtualThreadExecutor("agent-dag-");
  }

  /**
   * 装配 DAG 编排执行器（继承 AbstractAgentExecutor 获取 trace/metrics/cost/guardrail 能力）。
   *
   * @param llmClient 节点执行时调用的模型客户端
   * @param memory 对话记忆
   * @param properties Agent 配置
   * @param traceRecorder 链路追踪记录器
   * @param agentMetrics Agent 监控指标采集器
   * @param costAnalysisService 成本分析服务
   * @param guardrailService 护栏编排服务
   * @param promptTemplateProvider Prompt 模板提供者
   * @param agentFactory Agent 工厂
   * @param dagDslParser YAML DSL 解析器
   * @param applicationContext 用于按名称获取统一线程池
   * @param checkpointStoreProvider 检查点存储（可选）
   * @return DAG 执行器
   */
  @Bean
  @ConditionalOnMissingBean(DagOrchestrationExecutor.class)
  public DagOrchestrationExecutor dagOrchestrationExecutor(
      LlmClient llmClient,
      ConversationMemory memory,
      AgentProperties properties,
      TraceRecorder traceRecorder,
      AgentMetrics agentMetrics,
      CostAnalysisService costAnalysisService,
      GuardrailService guardrailService,
      PromptTemplateProvider promptTemplateProvider,
      AgentFactory agentFactory,
      DagDslParser dagDslParser,
      ApplicationContext applicationContext,
      ObjectProvider<DagCheckpointStore> checkpointStoreProvider,
      I18nMessages i18nMessages) {
    ExecutorService dagExecutor =
        applicationContext.getBean("agentDagExecutor", ExecutorService.class);
    DagCheckpointStore checkpointStore = checkpointStoreProvider.getIfAvailable();
    log.info("[Agent] DagOrchestrationExecutor 使用统一线程池 agentDagExecutor，继承 AbstractAgentExecutor 获取可观测性能力");
    return new DagOrchestrationExecutor(
        llmClient,
        memory,
        properties,
        traceRecorder,
        agentMetrics,
        costAnalysisService,
        guardrailService,
        promptTemplateProvider,
        agentFactory,
        dagDslParser,
        dagExecutor,
        checkpointStore,
        i18nMessages);
  }

  /**
   * 装配混合检索器（向量 + 全文，RRF 融合排序 + 可选 Reranker 精排）。
   *
   * @param properties Agent 配置
   * @param vectorStore 向量检索通路
   * @param jdbcTemplate 全文检索通路使用的数据源模板
   * @param rerankerProvider 重排序器
   * @return 混合检索器
   */
  @Bean
  @ConditionalOnMissingBean(HybridRetriever.class)
  @SuppressWarnings("YDIZ-COMMON-051")
  public HybridRetriever hybridRetriever(
      AgentProperties properties,
      VectorStore vectorStore,
      JdbcTemplate jdbcTemplate,
      ObjectProvider<Reranker> rerankerProvider) {
    Reranker reranker = rerankerProvider.getIfAvailable();
    return new HybridRetriever(
        vectorStore, jdbcTemplate, reranker, properties.getRag().isTenantIsolation());
  }

  /**
   * 装配 Reranker。
   *
   * <p>当配置了 {@code ydsz.agent.reranker.baseUrl} 且启用时，使用 HTTP Reranker 做精排； 否则降级为恒等 Reranker（仅截断）。
   *
   * @param properties Agent 配置
   * @return Reranker 实例
   */
  @Bean
  @ConditionalOnMissingBean(Reranker.class)
  public Reranker reranker(AgentProperties properties) {
    RerankerProperties rerankerConfig = properties.getRerankerConfig();
    if (rerankerConfig.isEnabled() && rerankerConfig.getBaseUrl() != null && !rerankerConfig.getBaseUrl().isBlank()) {
      log.info("[Agent] 启用 HTTP Reranker 精排: model={}, url={}", rerankerConfig.getModel(), rerankerConfig.getBaseUrl());
      return new HttpReranker(rerankerConfig);
    }
    return new IdentityReranker();
  }

  /**
   * 装配 Agent 健康检查指示器。
   *
   * @param llmClient 模型客户端
   * @param memory 对话记忆
   * @param vectorStoreProvider 向量存储
   * @param traceRecorderProvider 链路记录器
   * @param costAnalysisServiceProvider 成本核算服务
   * @param agentMetricsProvider 指标组件
   * @return 健康指示器
   */
  @Bean
  @ConditionalOnMissingBean
  public AgentHealthIndicator agentHealthIndicator(
      LlmClient llmClient,
      ConversationMemory memory,
      ObjectProvider<VectorStore> vectorStoreProvider,
      ObjectProvider<TraceRecorder> traceRecorderProvider,
      ObjectProvider<CostAnalysisService> costAnalysisServiceProvider,
      ObjectProvider<AgentMetrics> agentMetricsProvider) {
    return new AgentHealthIndicator(
        llmClient,
        memory,
        vectorStoreProvider,
        traceRecorderProvider,
        costAnalysisServiceProvider,
        agentMetricsProvider);
  }

  /**
   * 装配基于 LLM 的 Schema 召回服务。
   *
   * @param llmClient 模型客户端
   * @param properties Agent 配置
   * @return Schema 召回服务
   */
  @Bean
  @ConditionalOnMissingBean(SchemaRecallService.class)
  @ConditionalOnProperty(
      prefix = "ydsz.agent.text2sql",
      name = "schema-recall-enabled",
      havingValue = "true",
      matchIfMissing = false)
  public SchemaRecallService schemaRecallService(LlmClient llmClient, AgentProperties properties) {
    return new LlmClientBasedSchemaRecallService(llmClient, properties.getLlm().getDefaultModel());
  }

  /**
   * 装配基于 LLM 的语义一致性校验服务。
   *
   * @param llmClient 模型客户端
   * @param properties Agent 配置
   * @return 语义一致性校验服务
   */
  @Bean
  @ConditionalOnMissingBean(SemanticConsistencyChecker.class)
  @ConditionalOnProperty(
      prefix = "ydsz.agent.text2sql",
      name = "consistency-check-enabled",
      havingValue = "true",
      matchIfMissing = false)
  public SemanticConsistencyChecker semanticConsistencyChecker(
      LlmClient llmClient, AgentProperties properties) {
    return new LlmClientBasedSemanticConsistencyChecker(
        llmClient, properties.getLlm().getDefaultModel());
  }

  // ========================= 用户画像 Bean 注册 =========================

  // 用户画像 Repository 由 infra 层 AgentRepositoryAutoConfiguration 装配
  // （§34.2.4：web 层禁止直接注入 infra 层 Mapper）

  /**
   * 装配 LLM 画像分析器（可选组件）。
   *
   * <p>仅在启用 LLM 分析模式时创建，其他时间为 null。</p>
   *
   * @param llmClient 模型客户端
   * @param properties Agent 配置
   * @return LLM 画像分析器；未启用时返回 null
   */
  @Bean
  @ConditionalOnProperty(
      prefix = "ydsz.agent.memory",
      name = "llm-analysis-enabled",
      havingValue = "true")
  public LlmProfileAnalyzer llmProfileAnalyzer(LlmClient llmClient, AgentProperties properties) {
    return new LlmProfileAnalyzer(llmClient, properties.getLlm().getDefaultModel());
  }

  /**
   * 装配用户画像服务。
   *
   * @param userProfileRepository 画像 Repository
   * @param properties Agent 配置
   * @param llmProfileAnalyzerProvider LLM 分析器提供者（可选，未启用时为 null）
   * @return 用户画像服务
   */
  @Bean
  @ConditionalOnMissingBean(UserProfileService.class)
  @ConditionalOnProperty(
      prefix = "ydsz.agent.profile",
      name = "enabled",
      havingValue = "true",
      matchIfMissing = false)
  public UserProfileService userProfileService(
      UserProfileRepository userProfileRepository,
      AgentProperties properties,
      ObjectProvider<LlmProfileAnalyzer> llmProfileAnalyzerProvider) {
    return new UserProfileServiceImpl(
        userProfileRepository,
        properties,
        llmProfileAnalyzerProvider);
  }

  // ========================= BI 洞察报告 Bean 注册 =========================

  // 洞察报告 Repository 由 infra 层 AgentRepositoryAutoConfiguration 装配
  // （§34.2.4：web 层禁止直接注入 infra 层 Mapper）

  /**
   * 装配 LLM 洞察报告生成器。
   *
   * @param llmClient LLM 客户端
   * @param properties Agent 配置
   * @return 报告章节生成器
   */
  @Bean
  @ConditionalOnMissingBean(InsightReportGenerator.class)
  @ConditionalOnProperty(
      prefix = "ydsz.agent.insight",
      name = "enabled",
      havingValue = "true",
      matchIfMissing = false)
  public InsightReportGenerator insightReportGenerator(
      LlmClient llmClient, AgentProperties properties) {
    return new LlmInsightReportGenerator(
        llmClient,
        properties.getInsight().getModel(),
        properties.getInsight().getMaxSections());
  }

  /**
   * 装配 HTML 报告渲染器。
   *
   * @return HTML 渲染器
   */
  @Bean
  @ConditionalOnMissingBean(ReportRenderer.class)
  @ConditionalOnProperty(
      prefix = "ydsz.agent.insight",
      name = "enabled",
      havingValue = "true",
      matchIfMissing = false)
  public ReportRenderer htmlReportRenderer() {
    return new HtmlReportRenderer();
  }

  /**
   * 装配洞察报告服务实现。
   *
   * @param reportRepository 报告仓储
   * @param generator LLM 章节生成器（domain 接口）
   * @param renderer HTML 渲染器（domain 接口）
   * @return 洞察报告服务
   */
  @Bean
  @ConditionalOnMissingBean(InsightReportService.class)
  @ConditionalOnProperty(
      prefix = "ydsz.agent.insight",
      name = "enabled",
      havingValue = "true",
      matchIfMissing = false)
  public InsightReportService insightReportService(
      InsightReportRepository reportRepository,
      InsightReportGenerator generator,
      ReportRenderer renderer) {
    return new InsightReportServiceImpl(reportRepository, generator, renderer);
  }

  // ========================= 代码执行（Python 沙箱）Bean 注册 =========================

  /**
   * 装配代码执行服务（兜底无操作实现）。
   *
   * <p>当 mode 为 docker 或 local 时，具体的沙箱实现组件（{@code DockerSandboxCodeExecutionService}
   * 或 {@code LocalSandboxCodeExecutionService}）会通过自身的 {@code @ConditionalOnProperty}
   * 自动注册，本 Bean 不会创建。仅当两者均未启用（无匹配实现）时，注册无操作兜底，
   * 保证依赖注入不报错且 {@link CodeExecutionService#isAvailable()} 返回 false。
   *
   * @param properties Agent 配置
   * @return 无操作代码执行服务
   */
  @Bean
  @ConditionalOnMissingBean(CodeExecutionService.class)
  public CodeExecutionService noopCodeExecutionService(AgentProperties properties) {
    return new NoopCodeExecutionService(properties.getCodeExecution().getAllowedModules());
  }

  // ========================= Skill AI 辅助生成 Bean 注册 =========================

  /**
   * 装配 Skill 内容 AI 生成器。
   *
   * <p>基于 LLM 为 Skill 生成和优化 SKILL.md 草稿内容。当 LLM 客户端可用时生效。
   *
   * @param llmClient LLM 客户端
   * @param properties Agent 配置
   * @return Skill 内容生成器
   */
  @Bean
  @ConditionalOnMissingBean(SkillContentGenerator.class)
  public SkillContentGenerator skillContentGenerator(LlmClient llmClient, AgentProperties properties) {
    return new LlmSkillContentGenerator(llmClient, properties.getLlm().getDefaultModel());
  }
}
