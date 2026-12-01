package com.njydsz.generator.service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.njydsz.common.exception.code.CoreExceptionCode;
import com.njydsz.common.exception.custom.SysException;
import com.njydsz.common.sentry.SentryObservation;
import com.njydsz.generator.domain.repository.GenHistoryFileRepository;
import com.njydsz.generator.domain.repository.GenHistoryRepository;
import com.njydsz.generator.engine.CodeGenEngine;
import com.njydsz.generator.entity.GenColumnMeta;
import com.njydsz.generator.entity.GenDatasource;
import com.njydsz.generator.entity.GenHistory;
import com.njydsz.generator.entity.GenHistoryFile;
import com.njydsz.generator.entity.GenTableMeta;
import com.njydsz.generator.entity.GenTemplate;
import com.njydsz.generator.enums.ConflictStrategyEnum;
import com.njydsz.generator.enums.GenStatusEnum;
import com.njydsz.generator.query.GenCodeGenerateQuery;
import com.njydsz.generator.vo.CodePreviewVO;
import com.njydsz.generator.vo.GenResultVO;

/**
 * 代码生成编排服务（Domain Service）。
 *
 * <p>串联 TableMeta → Template → Engine → History 全链路，核心职责：
 * <ul>
 *   <li>{@link #preview} — 预览不写入</li>
 *   <li>{@link #generate(GenCodeGenerateQuery)} — 正式生成（带历史记录 + 冲突策略）</li>
 * </ul>
 *
 * @author ydsz-team
 * @since 26.09.05
 */
@Slf4j
@Service
public class CodeGenService {

  /** 历史文件列表初始容量。 */
  private static final int HISTORY_FILE_LIST_CAPACITY = 8;

  /** 批量生成单表任务最长等待时间（分钟）。 */
  @Value("${ydsz.generator.batch-timeout-minutes:5}")
  private long batchTimeoutMinutes;

  private final DatasourceService datasourceService;
  private final TemplateGroupService templateGroupService;
  private final TemplateService templateService;
  private final TableMetadataService tableMetadataService;
  private final CodeGenEngine codeGenEngine;
  private final GenHistoryRepository historyRepository;
  private final ExecutorService codeGenExecutor;
  private final GenHistoryFileRepository historyFileRepository;

  /** 默认作者（来自配置）。 */
  @Value("${ydsz.generator.default-author:ydsz-generator}")
  private String defaultAuthor;

  /** 默认基础包（来自配置）。 */
  @Value("${ydsz.generator.default-package:com.njydsz}")
  private String defaultBasePackage;

  /**
   * 构造器 — 注入代码生成线程池（声明式 Bean）。
   *
   * @param datasourceServiceProvider 数据源服务提供者（使用 ObjectProvider 延迟解析，
   *                                 彻底打破 CodeGenService ↔ DatasourceService 循环依赖：
   *                                 ObjectProvider 本身不触发 Bean 初始化，
   *                                 直到首次调用 getIfAvailable() 才真正创建 DatasourceService）
   * @param templateGroupService  模板分组服务
   * @param templateService       模板服务
   * @param tableMetadataService  表元数据服务
   * @param codeGenEngine         代码生成引擎
   * @param historyRepository     历史记录仓储
   * @param codeGenExecutor       代码生成异步任务线程池
   * @param historyFileRepository 生成文件仓储
   */
  public CodeGenService(
      ObjectProvider<DatasourceService> datasourceServiceProvider,
      TemplateGroupService templateGroupService,
      TemplateService templateService,
      TableMetadataService tableMetadataService,
      CodeGenEngine codeGenEngine,
      GenHistoryRepository historyRepository,
      @Autowired
  @Qualifier("codeGenExecutor") ExecutorService codeGenExecutor,
      GenHistoryFileRepository historyFileRepository) {
    // ObjectProvider 不触发 DatasourceService 初始化，彻底打破循环依赖
    this.datasourceService = datasourceServiceProvider.getIfAvailable();
    this.templateGroupService = templateGroupService;
    this.templateService = templateService;
    this.tableMetadataService = tableMetadataService;
    this.codeGenEngine = codeGenEngine;
    this.historyRepository = historyRepository;
    this.codeGenExecutor = codeGenExecutor;
    this.historyFileRepository = historyFileRepository;
  }

  /**
   * 预览指定表的生成结果（不写文件）。
   *
   * @param datasourceId   数据源 ID
   * @param templateGroupId 模板分组 ID
   * @param tableName      表名
   * @return 预览结果列表
   */
  public List<CodePreviewVO> preview(String datasourceId, String templateGroupId, String tableName) {
    GenDatasource ds = datasourceService.getById(datasourceId);
    GenTableMeta tableMeta = tableMetadataService.getOrRefresh(ds, tableName);
    List<GenColumnMeta> columns = tableMetadataService.listColumns(tableMeta.getId());
    // 如果缓存为空则刷新
    if (columns == null || columns.isEmpty()) {
      columns = tableMetadataService.refreshColumns(ds, tableMeta);
    }
    applyOverrideJavaType(columns);
    List<GenTemplate> templates = templateService.listByGroup(templateGroupId);

    List<CodePreviewVO> previews = new ArrayList<>(templates.size());
    Map<String, Object> tableCtx = codeGenEngine.buildTableContext(tableMeta, columns);
    Map<String, Object> context = codeGenEngine.buildContext(
        tableMeta.getModuleName(), defaultBasePackage, defaultAuthor,
        tableCtx, new HashMap<>(templates.size()));

    for (GenTemplate tpl : templates) {
      previews.add(codeGenEngine.preview(tpl, context));
    }
    return previews;
  }

  /**
   * 正式生成代码到指定目录。
   *
   * @param query 生成请求（数据源、模板分组、表名、输出目录、冲突策略、触发人）
   * @return 生成结果
   */
  @Transactional(rollbackFor = Exception.class)
  public GenResultVO generate(GenCodeGenerateQuery query) {
    try {
      return SentryObservation.<GenResultVO>time("generator.code.generate", null, null, () -> {
        String triggeredBy = query.getTriggeredBy() == null
            ? "system" : query.getTriggeredBy();
        ConflictStrategyEnum strategy = resolveStrategy(query.getConflictStrategy());
        GenHistory history = createHistory(
            query.getDatasourceId(), query.getTemplateGroupId(),
            query.getTableName(), triggeredBy);

        int successCount = 0;
        int skipCount = 0;
        int failCount = 0;
        List<GenHistoryFile> historyFiles =
            new ArrayList<>(HISTORY_FILE_LIST_CAPACITY);

        try {
          WriteStats stats = renderAndWrite(history, query, strategy, historyFiles);
          successCount = stats.successCount();
          skipCount = stats.skipCount();
          history.setFileCount(successCount + skipCount);
          history.setTaskStatus((failCount > 0
              ? (successCount > 0 ? GenStatusEnum.PARTIAL : GenStatusEnum.FAILED)
              : GenStatusEnum.SUCCESS).getCode());
          history.setFinishedAt(LocalDateTime.now());
        } catch (Exception e) {
          log.error("代码生成失败 table={} err={}", query.getTableName(), e.getMessage(), e);
          history.setTaskStatus(GenStatusEnum.FAILED.getCode());
          history.setErrorMessage(e.getMessage());
          history.setFinishedAt(LocalDateTime.now());
          failCount++;
        }

        historyRepository.save(history);
        historyFileRepository.batchSave(historyFiles);

        return GenResultVO.builder()
            .historyId(history.getId())
            .fileCount(successCount + skipCount + failCount)
            .successCount(successCount)
            .skipCount(skipCount)
            .failCount(failCount)
            .build();
      });
    } catch (Throwable t) {
      throw new SysException(CoreExceptionCode.SYSTEM_ERROR, t);
    }
  }

  /**
   * 批量生成数据源下全表。
   *
   * <p>读取数据源缓存的全部表元数据，然后并行调用
   * {@link #generateBatch(GenCodeGenerateQuery, List)}。
   *
   * @param datasourceId      数据源 ID
   * @param templateGroupId   模板分组 ID
   * @param outputDir         输出目录
   * @param conflictStrategy  冲突策略
   * @param triggeredBy       触发人
   * @return 生成结果汇总
   */
  public GenResultVO generateAll(
      String datasourceId, String templateGroupId, String outputDir,
      ConflictStrategyEnum conflictStrategy, String triggeredBy) {
    GenDatasource ds = datasourceService.getById(datasourceId);
    List<GenTableMeta> tables = tableMetadataService.listCachedTables(datasourceId);
    if (tables == null || tables.isEmpty()) {
      tables = tableMetadataService.refreshTables(ds);
    }
    List<String> tableNames = tables.stream()
        .map(GenTableMeta::getTableName)
        .collect(Collectors.toList());
    GenCodeGenerateQuery query = GenCodeGenerateQuery.builder()
        .datasourceId(datasourceId)
        .templateGroupId(templateGroupId)
        .outputDir(outputDir)
        .conflictStrategy(conflictStrategy == null ? null : conflictStrategy.name())
        .triggeredBy(triggeredBy)
        .build();
    return generateBatch(query, tableNames);
  }

  /**
   * 批量生成多个表（并行执行）。
   *
   * <p>使用独立短生命周期线程池并发处理多张表，线程数 = min(表数, CPU 核数)。
   * 池在方法退出前等待所有任务完成。任一表的生成失败不影响其他表，
   * 失败计数会被汇总到返回的 {@link GenResultVO} 中。
   *
   * @param query      基础生成参数（数据源、模板分组、输出目录、冲突策略、触发人）
   * @param tableNames 表名列表
   * @return 生成结果汇总
   */
  public GenResultVO generateBatch(GenCodeGenerateQuery query, List<String> tableNames) {

    log.info("批量生成开始 count={}", tableNames.size());

    AtomicInteger totalSuccess = new AtomicInteger();
    AtomicInteger totalSkip = new AtomicInteger();
    AtomicInteger totalFail = new AtomicInteger();
    String[] firstHistoryId = new String[1];

    List<Future<?>> futures = new ArrayList<>(tableNames.size());
    try {
      for (String tableName : tableNames) {
        futures.add(codeGenExecutor.submit(() -> {
          try {
            GenCodeGenerateQuery tableQuery = GenCodeGenerateQuery.builder()
                .datasourceId(query.getDatasourceId())
                .templateGroupId(query.getTemplateGroupId())
                .tableName(tableName)
                .outputDir(query.getOutputDir())
                .conflictStrategy(query.getConflictStrategy())
                .triggeredBy(query.getTriggeredBy())
                .build();
            GenResultVO r = generate(tableQuery);
            synchronized (firstHistoryId) {
              if (firstHistoryId[0] == null) {
                firstHistoryId[0] = r.getHistoryId();
              }
            }
            if (r.getSuccessCount() != null) {
              totalSuccess.addAndGet(r.getSuccessCount());
            }
            if (r.getSkipCount() != null) {
              totalSkip.addAndGet(r.getSkipCount());
            }
            if (r.getFailCount() != null) {
              totalFail.addAndGet(r.getFailCount());
            }
          } catch (Exception e) {
            log.error("批量生成单表失败 table={} err={}", tableName, e.getMessage(), e);
            totalFail.incrementAndGet();
          }
        }));
      }

      for (Future<?> f : futures) {
        f.get(batchTimeoutMinutes, TimeUnit.MINUTES);
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      log.error("批量生成被中断 count={}", tableNames.size(), e);
      totalFail.incrementAndGet();
    } catch (Exception e) {
      log.error("批量生成失败: {}", e.getMessage(), e);
      totalFail.incrementAndGet();
    }

    return GenResultVO.builder()
        .historyId(firstHistoryId[0])
        .fileCount(totalSuccess.get() + totalSkip.get() + totalFail.get())
        .successCount(totalSuccess.get())
        .skipCount(totalSkip.get())
        .failCount(totalFail.get())
        .build();
  }

  /**
   * 创建并保存生成历史记录（运行中状态）。
   *
   * @param datasourceId    数据源 ID
   * @param templateGroupId 模板分组 ID
   * @param tableName       表名
   * @param triggeredBy     触发人
   * @return 已持久化的历史记录
   */
  private GenHistory createHistory(
      String datasourceId, String templateGroupId, String tableName, String triggeredBy) {
    GenHistory history = GenHistory.builder()
        .moduleName(tableName)
        .datasourceId(datasourceId)
        .templateGroupId(templateGroupId)
        .tableCount(1)
        .fileCount(0)
        .taskStatus(GenStatusEnum.RUNNING.getCode())
        .triggeredBy(triggeredBy)
        .startedAt(LocalDateTime.now())
        .build();
    return historyRepository.save(history);
  }

  /**
   * 渲染并写入单表全部模板文件（不更新历史状态）。
   *
   * @param history      本次生成历史
   * @param query        生成请求
   * @param strategy     冲突策略
   * @param historyFiles 文件明细收集列表
   * @return 成功/跳过统计
   * @throws IOException 文件写入失败
   */
  private WriteStats renderAndWrite(
      GenHistory history, GenCodeGenerateQuery query,
      ConflictStrategyEnum strategy, List<GenHistoryFile> historyFiles) throws IOException {
    GenDatasource ds = datasourceService.getById(query.getDatasourceId());
    GenTableMeta tableMeta = tableMetadataService.getOrRefresh(ds, query.getTableName());
    List<GenColumnMeta> columns = tableMetadataService.refreshColumns(ds, tableMeta);
    applyOverrideJavaType(columns);
    List<GenTemplate> templates = templateService.listByGroup(query.getTemplateGroupId());

    Map<String, Object> tableCtx = codeGenEngine.buildTableContext(tableMeta, columns);
    Map<String, Object> context = codeGenEngine.buildContext(
        tableMeta.getModuleName(), defaultBasePackage, defaultAuthor,
        tableCtx, new HashMap<>(templates.size()));

    int successCount = 0;
    int skipCount = 0;
    for (GenTemplate tpl : templates) {
      String content = codeGenEngine.renderTemplate(tpl, context);
      String filePath = query.getOutputDir() + "/" + resolveOutputPath(tpl, tableMeta);
      String hash = codeGenEngine.computeHash(content);
      String action = writeFile(filePath, content, strategy);

      GenHistoryFile hf = GenHistoryFile.builder()
          .historyId(history.getId())
          .filePath(filePath)
          .originalBackupPath(null)
          .fileHash(hash)
          .action(action)
          .build();
      historyFiles.add(hf);

      if ("CREATED".equals(action) || "UPDATED".equals(action)) {
        successCount++;
      } else {
        skipCount++;
      }
    }
    return new WriteStats(successCount, skipCount);
  }

  /**
   * 解析冲突策略字符串（空值默认 SKIP）。
   *
   * @param strategy 策略字符串
   * @return 冲突策略枚举
   */
  private ConflictStrategyEnum resolveStrategy(String strategy) {
    return strategy == null ? ConflictStrategyEnum.SKIP : ConflictStrategyEnum.valueOf(strategy);
  }

  /** 模板输出文件扩展名：Java 源码。 */
  private static final String JAVA_EXT = ".java";
  /** 模板输出文件扩展名：TypeScript 源码。 */
  private static final String TS_EXT = ".ts";
  /** 模板输出文件扩展名：Vue SFC。 */
  private static final String VUE_EXT = ".vue";
  /** 模板输出文件扩展名：SQL 脚本。 */
  private static final String SQL_EXT = ".sql";
  /** 模板输出扩展名：通用模板后缀。 */
  private static final String TEMPLATE_EXT = ".vm";
  /** 前端模板父路径标识。 */
  private static final String FRONTEND_PATH = "vue";
  /** SQL 模板父路径标识。 */
  private static final String SQL_PATH = "sql";

  /**
   * 解析模板输出文件路径（根据父路径与文件名推断输出扩展名）。
   *
   * <p>推断规则：
   * <ul>
   *   <li>父路径包含 {@code vue/} 且文件名为 Index → {@code .vue}（Vue SFC）</li>
   *   <li>父路径包含 {@code vue/} 且文件名非 Index → {@code .ts}</li>
   *   <li>父路径包含 {@code sql/} → {@code .sql}</li>
   *   <li>其他 / 父路径为空（后端模板）→ {@code .java}</li>
   * </ul>
   *
   * @param tpl       模板实体
   * @param tableMeta 表元数据（当前未使用，预留扩展）
   * @return 输出文件路径
   */
  private String resolveOutputPath(GenTemplate tpl, GenTableMeta tableMeta) {
    String baseName = tpl.getFileName().replace(TEMPLATE_EXT, "");
    String parent = tpl.getParentPath();
    String extension;
    if (parent != null && parent.contains(SQL_PATH)) {
      extension = SQL_EXT;
    } else if (parent != null && parent.contains(FRONTEND_PATH)) {
      if (baseName.startsWith("index") || baseName.startsWith("Index")) {
        extension = VUE_EXT;
      } else {
        extension = TS_EXT;
      }
    } else {
      extension = JAVA_EXT;
    }
    return (parent == null ? "" : parent) + baseName + extension;
  }

  private String writeFile(String filePath, String content, ConflictStrategyEnum strategy)
      throws IOException {
    Path path = Paths.get(filePath);
    Files.createDirectories(path.getParent());

    if (Files.exists(path)) {
      switch (strategy) {
        case SKIP:
          return "UNCHANGED";
        case OVERRIDE:
          // 备份原文件
          Path backup = Paths.get(filePath + ".bak." + System.currentTimeMillis());
          Files.copy(path, backup);
          Files.writeString(path, content, StandardCharsets.UTF_8);
          return "UPDATED";
        case APPEND:
          // 增量生成：若存在已有 AUTO-GEN 区块则替换，否则在末尾追加
          String existing = Files.readString(path, StandardCharsets.UTF_8);
          String newBlock = "\n// AUTO-GEN-BEGIN\n" + content + "\n// AUTO-GEN-END\n";
          String merged;
          int beginIdx = existing.indexOf("// AUTO-GEN-BEGIN");
          int endIdx = existing.indexOf("// AUTO-GEN-END");
          if (beginIdx >= 0 && endIdx > beginIdx) {
            // 已有区块 → 精确替换
            merged = existing.substring(0, beginIdx) + newBlock + existing.substring(endIdx + "// AUTO-GEN-END".length());
          } else {
            // 无区块 → 末尾追加
            merged = existing + newBlock;
          }
          Files.writeString(path, merged, StandardCharsets.UTF_8);
          return "UPDATED";
        default:
          return "UNCHANGED";
      }
    } else {
      Files.writeString(path, content, StandardCharsets.UTF_8);
      return "CREATED";
    }
  }

  /**
   * 将用户配置的 overrideJavaType 应用到 javaType 字段。
   *
   * <p>用户可在列元数据管理界面手动指定某列的 Java 类型（overrideJavaType），
   * 在模板渲染前将覆盖值同步到 javaType 以使模板无需感知覆盖逻辑。
   * 若 overrideJavaType 为空白则保留自动推断的 javaType 不变。
   *
   * @param columns 列元数据列表
   */
  private void applyOverrideJavaType(List<GenColumnMeta> columns) {
    if (columns == null) {
      return;
    }
    for (GenColumnMeta col : columns) {
      if (col.getOverrideJavaType() != null && !col.getOverrideJavaType().isEmpty()) {
        col.setJavaType(col.getOverrideJavaType());
      }
    }
  }

  /** 单表文件写入统计（成功数/跳过数）。 */
  private record WriteStats(int successCount, int skipCount) {
  }
}
