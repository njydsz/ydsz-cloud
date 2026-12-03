package com.njydsz.cronjob.server.core.dag;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.event.EventListener;
import org.springframework.expression.Expression;
import org.springframework.expression.ExpressionParser;
import org.springframework.expression.spel.standard.SpelExpressionParser;
import org.springframework.expression.spel.support.StandardEvaluationContext;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;

import com.njydsz.common.json.YdszJson;
import com.njydsz.common.json.tree.ObjectNode;
import com.njydsz.common.locales.util.I18n;
import com.njydsz.common.util.date.DateUtils;
import com.njydsz.cronjob.domain.dag.DagInstanceStatus;
import com.njydsz.cronjob.domain.dag.DagNodeStatus;
import com.njydsz.cronjob.domain.repository.DagInstanceRepository;
import com.njydsz.cronjob.domain.repository.DagNodeInstanceRepository;
import com.njydsz.cronjob.domain.repository.JobDagRepository;
import com.njydsz.cronjob.domain.repository.JobLogRepository;
import com.njydsz.cronjob.domain.repository.JobRepository;
import com.njydsz.cronjob.domain.vo.JobDagInstanceVO;
import com.njydsz.cronjob.domain.vo.JobDagNodeInstanceVO;
import com.njydsz.cronjob.domain.vo.JobDagVO;
import com.njydsz.cronjob.domain.vo.JobLogVO;
import com.njydsz.cronjob.domain.vo.JobVO;
import com.njydsz.cronjob.server.core.TaskCompletedEvent;
import com.njydsz.cronjob.server.core.dag.join.DagJoinCounterRedisBridge;
import com.njydsz.cronjob.server.core.dispatch.TaskDispatcher;

/**
 * DAG 实例执行器。
 *
 * <p>负责基于 DAG 定义（{@link DagDefinition}）执行 DAG 实例：
 *
 * <ol>
 *   <li>{@link #execute(String)}：创建节点实例，派发起始节点（无入边）
 *   <li>{@link #onTaskCompleted(TaskCompletedEvent)}：监听任务完成事件，通过查询节点实例表判断是否为 DAG 节点，更新节点状态并触发后继
 *   <li>所有节点完成后，更新 DAG 实例终态（SUCCESS/FAILED/PARTIAL_SUCCESS）
 * </ol>
 *
 * <p>支持 4 种节点类型：TASK / CONDITION / PARALLEL_GATEWAY / APPROVAL。
 *
 * <h3>跨节点上下文传递（P2-5）</h3>
 *
 * <p>节点执行结果写入 DAG 实例级上下文（{@code contextJson}），后继节点可通过
 * {@link DagInstanceRepository#mergeContextAtomic} 读取。
 *
 * <h3>P1-1: 条件分支节点</h3>
 *
 * <p>CONDITION 节点通过 SpEL 表达式求值决定触发哪些后继分支。表达式返回 boolean，
 * 用于在多个出边中选择满足条件的分支执行。
 *
 * <h3>P1-1: 并行网关节点</h3>
 *
 * <p>PARALLEL_GATEWAY 节点支持 Fork（分叉）和 Join（汇合）：
 *
 * <ul>
 *   <li>Fork：同时触发所有后继分支并行执行</li>
 *   <li>Join：等待所有入边对应的节点完成后才触发后继</li>
 * </ul>
 *
 * @author ydsz-team
 * @since 26.10.01
 */
@Slf4j
@Component
public class DagInstanceExecutor {
  /** 集合初始容量 */
  private static final int COLLECTION_CAPACITY = 16;


  /** SpEL 表达式解析器（线程安全，可复用） */
  private static final ExpressionParser SPEL_PARSER = new SpelExpressionParser();

  /**
   * 手动构造器（替代 @RequiredArgsConstructor），将 TaskDispatcher 改为 ObjectProvider 注入以支持可选依赖。
   *
   * @param dagJoinCounterBridge DAG Join 计数器 Redis 桥接
   * @param dagInstanceRepository DAG 实例仓储接口
   * @param dagNodeInstanceRepository DAG 节点实例仓储接口
   * @param jobDagRepository 任务 DAG 定义仓储接口
   * @param jobRepository 任务定义仓储接口
   * @param jobLogRepository 任务执行日志仓储接口
   * @param dagDefinitionCodec DAG 定义编解码器
   * @param taskDispatcherProvider 任务派发器提供器（可选依赖）
   */
  public DagInstanceExecutor(
      DagJoinCounterRedisBridge dagJoinCounterBridge,
      DagInstanceRepository dagInstanceRepository,
      DagNodeInstanceRepository dagNodeInstanceRepository,
      JobDagRepository jobDagRepository,
      JobRepository jobRepository,
      JobLogRepository jobLogRepository,
      DagDefinitionCodec dagDefinitionCodec,
      ObjectProvider<TaskDispatcher> taskDispatcherProvider) {
    this.dagJoinCounterBridge = dagJoinCounterBridge;
    this.dagInstanceRepository = dagInstanceRepository;
    this.dagNodeInstanceRepository = dagNodeInstanceRepository;
    this.jobDagRepository = jobDagRepository;
    this.jobRepository = jobRepository;
    this.jobLogRepository = jobLogRepository;
    this.dagDefinitionCodec = dagDefinitionCodec;
    this.taskDispatcher = taskDispatcherProvider.getIfAvailable();
  }

  /**
   * P0-1: DAG 并行网关 Join 计数器 Redis 持久化桥接。
   *
   * <p>替代原内存 {@code ConcurrentHashMap<String,Integer> parallelJoinCounter}，
   * 将 Join 入边完成计数持久化到 Redis，解决多实例部署 / Leader 切换后计数丢失
   * 导致 Join 条件永远不满足的 DAG 实例卡死问题。
   *
   * <p>Key 设计：{@code ydzs:job:dag:join:{dagInstanceId}:{jobKey}}；TTL 默认 24h。
   */
  private final DagJoinCounterRedisBridge dagJoinCounterBridge;

  /**
   * P0-1: 内存 Join 计数器降级缓存。
   *
   * <p>Redis 异常（网络抖动、Redis 主切）时读写返回 -1/0，本缓存作为同 JVM 内的兜底，
   * 保证单次 Leader 任期内 Join 计数连续性。Leader 切换后本缓存失效（JVM 局部），
   * 但 Redis 中枢计数已持久化，新 Leader 从 Redis 读取即可继续。
   */
  private final ConcurrentHashMap<String, Integer> localJoinCounterFallback =
      new ConcurrentHashMap<>();

  private final DagInstanceRepository dagInstanceRepository;
  private final DagNodeInstanceRepository dagNodeInstanceRepository;
  private final JobDagRepository jobDagRepository;
  private final JobRepository jobRepository;
  private final JobLogRepository jobLogRepository;
  private final DagDefinitionCodec dagDefinitionCodec;
  /** 任务派发器（可选依赖：TaskDispatcher Bean 不存在时 DAG 节点派发跳过，仅记录日志） */
  private final TaskDispatcher taskDispatcher;

  /**
   * 异步执行 DAG 实例。
   *
   * <p>步骤：
   *
   * <ol>
   *   <li>加载 DAG 实例与定义
   *   <li>标记实例为 RUNNING
   *   <li>为每个节点创建节点实例（PENDING）
   *   <li>派发所有起始节点（无入边）
   * </ol>
   *
   * @param dagInstanceId DAG 实例 ID
   */
  @Async
  public void execute(String dagInstanceId) {
    try {
      doExecute(dagInstanceId);
    } catch (Exception e) {
      log.error("[DagInstance] 执行异常: instanceId={} reason={}", dagInstanceId, e.getMessage(), e);
      markInstanceFailed(dagInstanceId, I18n.message("cronjob.dag.execute.exception") + e.getMessage());
    }
  }

  /**
   * P0-F1: 重新派发指定 DAG 实例中所有 PENDING 且前置已成功的节点。
   *
   * <p>供 DAG 恢复（PAUSED → RUNNING）后使用。原实现（DagInstanceControlService）误调用
   * {@link #execute(String)}，但 {@link #doExecute} 开头 CAS 要求实例为 PENDING 状态，
   * RUNNING 实例会直接 return，导致恢复后 PENDING 节点永远不会被派发。
   *
   * <p>本方法直接扫描节点实例并逐个 {@link #dispatchNode}，不受实例状态守卫影响。
   *
   * @param dagInstanceId DAG 实例 ID
   * @return 实际派发的节点数
   */
  public int redeliverPendingNodes(String dagInstanceId) {
    JobDagInstanceVO instance = dagInstanceRepository.findById(dagInstanceId).orElse(null);
    if (instance == null) {
      log.warn("[DagInstance] 重投递失败, 实例不存在: instanceId={}", dagInstanceId);
      return 0;
    }
    JobDagVO dag = jobDagRepository.findById(instance.getDagId()).orElse(null);
    if (dag == null) {
      log.warn("[DagInstance] 重投递失败, DAG 定义不存在: instanceId={} dagId={}", dagInstanceId, instance.getDagId());
      return 0;
    }
    DagDefinition definition = dagDefinitionCodec.fromJson(dag.getDagDefinition());
    List<JobDagNodeInstanceVO> nodes = dagNodeInstanceRepository.findByDagInstanceId(dagInstanceId);
    int dispatched = 0;
    for (JobDagNodeInstanceVO node : nodes) {
      if (!DagNodeStatus.PENDING.name().equals(node.getNodeStatus())) {
        continue;
      }
      // 优先按原始 jobKey 查找；兼容 LOOP iter 后缀（历史数据）
      DagNode dagNode = definition.findNode(node.getJobKey());
      if (dagNode == null && node.getJobKey() != null && node.getJobKey().contains("#")) {
        dagNode = definition.findNode(node.getJobKey().split("#")[0]);
      }
      if (dagNode == null) {
        continue;
      }
      if (areAllPredecessorsSuccessful(dagInstanceId, dagNode.jobKey(), definition)) {
        dispatchNode(dagInstanceId, instance.getDagId(), dagNode, definition);
        dispatched++;
      }
    }
    if (dispatched > 0) {
      log.info(
          "[DagInstance] 恢复后重新派发 PENDING 节点: instanceId={} count={}",
          dagInstanceId,
          dispatched);
    }
    return dispatched;
  }

  /**
   * 监听任务完成事件，更新 DAG 节点状态并触发后继。
   *
   * <p>通过查询节点实例表判断是否为 DAG 节点：
   *
   * <ul>
   *   <li>匹配 PENDING/RUNNING 状态的节点实例 → 是 DAG 节点，处理
   *   <li>无匹配 → 非 DAG 节点，跳过
   * </ul>
   *
   * @param event 任务完成事件
   */
  @Async
  @EventListener
  public void onTaskCompleted(TaskCompletedEvent event) {
    try {
      handleNodeCompletion(event);
    } catch (Exception e) {
      log.error("[DagInstance] 节点完成处理异常: jobId={} reason={}", event.jobId(), e.getMessage(), e);
    }
  }

  // ==================== 核心执行逻辑 ====================

  private void doExecute(String dagInstanceId) {
    JobDagInstanceVO instance = dagInstanceRepository.findById(dagInstanceId).orElse(null);
    if (instance == null) {
      log.warn("[DagInstance] 实例不存在: instanceId={}", dagInstanceId);
      return;
    }
    JobDagVO dag = jobDagRepository.findById(instance.getDagId()).orElse(null);
    if (dag == null) {
      markInstanceFailed(dagInstanceId, I18n.message("cronjob.dag.definition.not.found"));
      return;
    }

    // P1-3: DAG 超时检查
    if (dag.getTimeoutMs() != null && dag.getTimeoutMs() > 0 && instance.getStartedAt() != null) {
      long elapsedMs = Duration.between(instance.getStartedAt(), LocalDateTime.now()).toMillis();
      if (elapsedMs > dag.getTimeoutMs()) {
        log.warn(
            "[DagInstance] DAG 已超时, 标记为 TIMEOUT: instanceId={} elapsedMs={} timeoutMs={}",
            dagInstanceId,
            elapsedMs,
            dag.getTimeoutMs());
        markInstanceFailed(
            dagInstanceId,
            "DAG 超时: elapsed=" + elapsedMs + "ms, timeout=" + dag.getTimeoutMs() + "ms");
        return;
      }
    }
    DagDefinition definition = dagDefinitionCodec.fromJson(dag.getDagDefinition());
    log.info(
        "[DagInstance] 开始执行: instanceId={} dagKey={} nodes={} edges={}",
        dagInstanceId,
        dag.getDagKey(),
        definition.nodeCount(),
        definition.edges().size());

    // 标记 RUNNING
    int updated = dagInstanceRepository.markRunning(dagInstanceId, LocalDateTime.now());
    if (updated == 0) {
      log.warn("[DagInstance] 实例非 PENDING 状态, 跳过执行: instanceId={}", dagInstanceId);
      return;
    }

    // 创建节点实例
    List<DagNode> nodes = definition.nodes();
    for (DagNode node : nodes) {
      JobDagNodeInstanceVO nodeInstance = new JobDagNodeInstanceVO();
      nodeInstance.setDagInstanceId(dagInstanceId);
      nodeInstance.setDagId(instance.getDagId());
      nodeInstance.setJobId(node.jobId());
      nodeInstance.setJobKey(node.jobKey());
      nodeInstance.setNodeStatus(DagNodeStatus.PENDING.name());
      nodeInstance.setRetryCount(0);
      // P2-6: 从 Job 读取 maxRetries，支持 RETRY 失败策略
      nodeInstance.setMaxRetries(resolveNodeMaxRetries(node.jobId()));
      nodeInstance.setTenantId(instance.getTenantId());
      dagNodeInstanceRepository.insert(nodeInstance);
    }

    // 更新总节点数
    JobDagInstanceVO update = new JobDagInstanceVO();
    update.setId(dagInstanceId);
    update.setTotalNodes(nodes.size());
    update.setSuccessNodes(0);
    update.setFailedNodes(0);
    update.setSkippedNodes(0);
    dagInstanceRepository.update(update);

    // 派发起始节点（无入边）
    List<DagNode> rootNodes = definition.rootNodes();
    for (DagNode node : rootNodes) {
      dispatchNode(dagInstanceId, instance.getDagId(), node, definition);
    }

    // 如果没有起始节点（理论上不会，已校验无环），直接标记完成
    if (rootNodes.isEmpty()) {
      dagInstanceRepository.markFinished(
          dagInstanceId,
          DagInstanceStatus.SUCCESS.name(),
          LocalDateTime.now(),
          0,
          null,
          0,
          0,
          0,
          0);
      // 更新 DAG 定义的统计计数
      dagInstanceRepository.updateResultStats(instance.getDagId(), true);
      log.info("[DagInstance] 无起始节点, 直接完成: instanceId={}", dagInstanceId);
      return;
    }
  }

  /**
   * 派发单个 DAG 节点。
   *
   * <p>根据节点类型分发到不同的处理逻辑：
   *
   * <ul>
   *   <li>{@link DagNode.NodeType#TASK}：调用任务 handler 执行</li>
   *   <li>{@link DagNode.NodeType#CONDITION}：求值 SpEL 条件表达式，选择后继分支（P1-1）</li>
   *   <li>{@link DagNode.NodeType#PARALLEL_GATEWAY}：Fork/Join 并行执行（P1-1）</li>
   *   <li>{@link DagNode.NodeType#APPROVAL}：标记为 WAITING_FOR_APPROVAL，等待人工审批（P2-4）</li>
   * </ul>
   *
   * @param dagInstanceId DAG 实例 ID
   * @param dagId DAG 定义 ID
   * @param node DAG 节点
   * @param definition DAG 定义
   */
  private void dispatchNode(
      String dagInstanceId, String dagId, DagNode node, DagDefinition definition) {
    DagNode.NodeType nodeType = node.resolveNodeType();
    if (nodeType == DagNode.NodeType.CONDITION) {
      dispatchConditionNode(dagInstanceId, dagId, node, definition);
    } else if (nodeType == DagNode.NodeType.PARALLEL_GATEWAY) {
      dispatchParallelGatewayNode(dagInstanceId, dagId, node, definition);
    } else if (nodeType == DagNode.NodeType.APPROVAL) {
      dispatchApprovalNode(dagInstanceId, node);
    } else {
      dispatchTaskNode(dagInstanceId, dagId, node, definition);
    }
  }

  /**
   * P2-4: 派发 APPROVAL 审批节点。
   *
   * <p>审批节点不调用任务 handler，而是将节点状态标记为 {@link DagNodeStatus#WAITING_FOR_APPROVAL}，
   * 等待人工通过 {@link DagInstanceControlService#approveNode} 审批。
   *
   * <p>审批超时由定时扫描任务检查：若节点在 WAITING_FOR_APPROVAL 状态超过 {@code approvalTimeoutMinutes} 分钟，
   * 自动标记为 {@link DagNodeStatus#APPROVAL_REJECTED}。
   *
   * @param dagInstanceId DAG 实例 ID
   * @param node 审批节点
   */
  private void dispatchApprovalNode(String dagInstanceId, DagNode node) {
    JobDagNodeInstanceVO nodeInstance =
        dagNodeInstanceRepository.findByDagInstanceAndJobKey(dagInstanceId, node.jobKey());
    if (nodeInstance == null) {
      log.warn("[DagInstance] 审批节点实例不存在: instanceId={} jobKey={}", dagInstanceId, node.jobKey());
      return;
    }
    // 标记节点为 WAITING_FOR_APPROVAL
    dagNodeInstanceRepository.markWaitingForApproval(nodeInstance.getId(), LocalDateTime.now());
    log.info(
        "[DagInstance] 审批节点等待审批: instanceId={} jobKey={} approvers={} timeoutMinutes={}",
        dagInstanceId,
        node.jobKey(),
        node.approvalUsers(),
        node.approvalTimeoutMinutes());
  }

  /**
   * P1-1: 派发 CONDITION 条件分支节点。
   *
   * <p>条件节点不调用任务 handler，而是：
   *
   * <ol>
   *   <li>读取 DAG 实例级上下文</li>
   *   <li>使用 SpEL 解析并求值 {@link DagNode#conditionExpression()}</li>
   *   <li>表达式返回 true/false，触发对应的后继分支</li>
   *   <li>节点本身标记为 SUCCESS（条件节点不计入业务执行）</li>
   * </ol>
   *
   * <p>SpEL 上下文变量：
   *
   * <ul>
   *   <li>{@code context} - DAG 实例级上下文 Map（各节点执行结果）</li>
   *   <li>{@code dagInstanceId} - 当前 DAG 实例 ID</li>
   * </ul>
   *
   * @param dagInstanceId DAG 实例 ID
   * @param dagId DAG 定义 ID
   * @param node 条件节点
   * @param definition DAG 定义
   */
  private void dispatchConditionNode(
      String dagInstanceId, String dagId, DagNode node, DagDefinition definition) {
    JobDagNodeInstanceVO nodeInstance =
        dagNodeInstanceRepository.findByDagInstanceAndJobKey(dagInstanceId, node.jobKey());
    if (nodeInstance == null) {
      log.warn("[DagInstance] 条件节点实例不存在: instanceId={} jobKey={}", dagInstanceId, node.jobKey());
      return;
    }

    // 标记节点 SUCCESS（条件节点本身不执行任务，仅做路由）
    LocalDateTime now = LocalDateTime.now();
    dagNodeInstanceRepository.markFinished(
        nodeInstance.getId(), DagNodeStatus.SUCCESS.name(), now, 0, null, null, null);

    // P1-11: 递增成功计数器
    incrementCounterAndTryFinalize(dagInstanceId, "success");

    // 求值条件表达式，决定触发哪些后继
    boolean conditionResult = evaluateConditionExpression(dagInstanceId, node.conditionExpression());
    log.info(
        "[DagInstance] 条件节点求值: instanceId={} jobKey={} expression={} result={}",
        dagInstanceId,
        node.jobKey(),
        node.conditionExpression(),
        conditionResult);

    // 触发后继：根据条件结果选择分支
    // 约定：条件为 true 时触发 condition 为 null 或 "true" 的边；
    //       条件为 false 时触发 condition 为 "false" 的边
    triggerConditionalSuccessors(dagInstanceId, dagId, node, definition, conditionResult);
  }

  /**
   * P1-1: 求值条件表达式。
   *
   * <p>使用 SpEL 解析表达式，注入 DAG 上下文变量。表达式示例：
   *
   * <ul>
   *   <li>{@code #{context['a'].result == 'success'}}</li>
   *   <li>{@code #{context['b'].count > 100}}</li>
   *   <li>{@code #{context['x'].status != null and context['x'].status == 'done'}}</li>
   * </ul>
   *
   * @param dagInstanceId DAG 实例 ID
   * @param conditionExpression SpEL 条件表达式
   * @return 条件求值结果；解析或求值失败时返回 false
   */
  private boolean evaluateConditionExpression(String dagInstanceId, String conditionExpression) {
    if (conditionExpression == null || conditionExpression.isBlank()) {
      log.warn("[DagInstance] 条件表达式为空: instanceId={}", dagInstanceId);
      return false;
    }
    try {
      // 读取 DAG 实例级上下文
      Map<String, Object> dagContext = getDagContext(dagInstanceId);

      // 构建 SpEL 求值上下文
      StandardEvaluationContext evalContext = new StandardEvaluationContext();
      evalContext.setVariable("context", dagContext);
      evalContext.setVariable("dagInstanceId", dagInstanceId);

      // 解析表达式（支持 #{...} 和纯表达式两种格式）
      String expr = conditionExpression;
      if (expr.startsWith("#{") && expr.endsWith("}")) {
        expr = expr.substring(2, expr.length() - 1);
      }
      Expression expression = SPEL_PARSER.parseExpression(expr);
      Object result = expression.getValue(evalContext);

      if (result instanceof Boolean boolResult) {
        return boolResult;
      }
      log.warn("[DagInstance] 条件表达式返回非布尔值: result={}", result);
      return false;
    } catch (Exception e) {
      log.warn(
          "[DagInstance] 条件表达式求值失败: instanceId={} expression={} reason={}",
          dagInstanceId,
          conditionExpression,
          e.getMessage());
      return false;
    }
  }

  /**
   * P1-1: 根据条件结果触发后继节点。
   *
   * <p>遍历条件节点的所有出边，根据边的 condition 属性和条件求值结果决定是否触发：
   *
   * <ul>
   *   <li>condition 为 null 的边：无条件触发（兜底分支）</li>
   *   <li>condition 为 "true" 的边：条件为 true 时触发</li>
   *   <li>condition 为 "false" 的边：条件为 false 时触发</li>
   * </ul>
   *
   * @param dagInstanceId DAG 实例 ID
   * @param dagId DAG 定义 ID
   * @param node 条件节点
   * @param definition DAG 定义
   * @param conditionResult 条件求值结果
   */
  private void triggerConditionalSuccessors(
      String dagInstanceId, String dagId, DagNode node, DagDefinition definition,
      boolean conditionResult) {
    List<DagEdge> outgoing = definition.outgoingEdges(node.jobKey());
    if (outgoing.isEmpty()) {
      log.info("[DagInstance] 条件节点无出边: instanceId={} jobKey={}", dagInstanceId, node.jobKey());
      return;
    }

    for (DagEdge edge : outgoing) {
      String edgeCondition = edge.condition();
      boolean shouldTrigger;

      if (edgeCondition == null || edgeCondition.isBlank()) {
        // 无条件边：兜底分支，当没有其他条件边匹配时触发
        shouldTrigger = true;
      } else {
        // 条件边：根据 condition 属性和条件结果决定是否触发
        shouldTrigger = "true".equalsIgnoreCase(edgeCondition) == conditionResult;
      }

      if (shouldTrigger) {
        DagNode successor = definition.findNode(edge.to());
        if (successor != null && areAllPredecessorsSuccessful(dagInstanceId, edge.to(), definition)) {
          dispatchNode(dagInstanceId, dagId, successor, definition);
        }
      }
    }
  }

  /**
   * P1-1: 派发 PARALLEL_GATEWAY 并行网关节点。
   *
   * <p>并行网关支持两种模式：
   *
   * <ul>
   *   <li><b>Fork（分叉）</b>：入边数 ≤ 1，出边数 > 1 → 同时触发所有后继分支</li>
   *   <li><b>Join（汇合）</b>：入边数 > 1，出边数 ≤ 1 → 等待所有入边完成后触发后继</li>
   * </ul>
   *
   * <p>节点本身不执行任务，仅做路由。Fork 模式下节点标记 SUCCESS 后立即触发所有后继；
   * Join 模式下需要等待所有前置节点完成才触发后继（通过计数器实现）。
   *
   * @param dagInstanceId DAG 实例 ID
   * @param dagId DAG 定义 ID
   * @param node 并行网关节点
   * @param definition DAG 定义
   */
  private void dispatchParallelGatewayNode(
      String dagInstanceId, String dagId, DagNode node, DagDefinition definition) {
    List<DagEdge> incoming = definition.incomingEdges(node.jobKey());
    List<DagEdge> outgoing = definition.outgoingEdges(node.jobKey());

    JobDagNodeInstanceVO nodeInstance =
        dagNodeInstanceRepository.findByDagInstanceAndJobKey(dagInstanceId, node.jobKey());
    if (nodeInstance == null) {
      log.warn("[DagInstance] 并行网关节点实例不存在: instanceId={} jobKey={}", dagInstanceId, node.jobKey());
      return;
    }

    // 判断是 Fork 还是 Join 模式
    boolean isForkMode = incoming.size() <= 1 && outgoing.size() > 1;
    boolean isJoinMode = incoming.size() > 1 && outgoing.size() <= 1;

    if (isForkMode) {
      // Fork 模式：标记节点 SUCCESS，同时触发所有后继
      LocalDateTime now = LocalDateTime.now();
      dagNodeInstanceRepository.markFinished(
          nodeInstance.getId(), DagNodeStatus.SUCCESS.name(), now, 0, null, null, null);
      incrementCounterAndTryFinalize(dagInstanceId, "success");

      log.info(
          "[DagInstance] 并行网关 Fork: instanceId={} jobKey={} branches={}",
          dagInstanceId,
          node.jobKey(),
          outgoing.size());

      for (DagEdge edge : outgoing) {
        DagNode successor = definition.findNode(edge.to());
        if (successor != null) {
          dispatchNode(dagInstanceId, dagId, successor, definition);
        }
      }
    } else if (isJoinMode) {
      // P0-1: Join 模式通过 Redis 持久化计数器记录入边完成数，Leader 切换后由新 Leader 继续读取
      String counterKey = dagInstanceId + ":" + node.jobKey();
      long redisCount = dagJoinCounterBridge.incrementJoinCount(dagInstanceId, node.jobKey());
      int completedCount;
      if (redisCount < 0L) {
        // P0-1: Redis 异常降级 — 使用本地内存缓存兜底（仅保证本 JVM 任期内连续）
        completedCount = localJoinCounterFallback.merge(counterKey, 1, Integer::sum);
        log.warn(
            "[DagInstance] Join 计数器 Redis 异常, 降级本地缓存: instanceId={} jobKey={}"
                + " completed={}/{}",
            dagInstanceId,
            node.jobKey(),
            completedCount,
            incoming.size());
      } else {
        completedCount = (int) redisCount;
      }

      log.info(
          "[DagInstance] 并行网关 Join 计数: instanceId={} jobKey={} completed={}/{}",
          dagInstanceId,
          node.jobKey(),
          completedCount,
          incoming.size());

      if (completedCount >= incoming.size()) {
        // 所有前置节点已完成，触发后继
        // P0-1: 清理 Redis Join 计数器（本地缓存同步清理）
        dagJoinCounterBridge.clearJoinCounter(dagInstanceId, node.jobKey());
        localJoinCounterFallback.remove(counterKey);
        LocalDateTime now = LocalDateTime.now();
        dagNodeInstanceRepository.markFinished(
            nodeInstance.getId(), DagNodeStatus.SUCCESS.name(), now, 0, null, null, null);
        incrementCounterAndTryFinalize(dagInstanceId, "success");

        for (DagEdge edge : outgoing) {
          DagNode successor = definition.findNode(edge.to());
          if (successor != null) {
            dispatchNode(dagInstanceId, dagId, successor, definition);
          }
        }
      }
      // 否则等待更多前置节点完成
    } else {
      // 既不是 Fork 也不是 Join（如 1→1 直通），当作普通路由处理
      log.info(
          "[DagInstance] 并行网关直通: instanceId={} jobKey={} in={} out={}",
          dagInstanceId,
          node.jobKey(),
          incoming.size(),
          outgoing.size());
      LocalDateTime now = LocalDateTime.now();
      dagNodeInstanceRepository.markFinished(
          nodeInstance.getId(), DagNodeStatus.SUCCESS.name(), now, 0, null, null, null);
      incrementCounterAndTryFinalize(dagInstanceId, "success");

      for (DagEdge edge : outgoing) {
        DagNode successor = definition.findNode(edge.to());
        if (successor != null && areAllPredecessorsSuccessful(dagInstanceId, edge.to(), definition)) {
          dispatchNode(dagInstanceId, dagId, successor, definition);
        }
      }
    }
  }

  /** 派发 TASK 类型节点（现有逻辑：调用 handler 执行）。 */
  private void dispatchTaskNode(
      String dagInstanceId, String dagId, DagNode node, DagDefinition definition) {
    JobVO job = jobRepository.findById(node.jobId()).orElse(null);
    if (job == null) {
      log.warn(
          "[DagInstance] 节点任务不存在, 标记 FAILED: instanceId={} jobKey={}",
          dagInstanceId,
          node.jobKey());
      markNodeFailed(dagInstanceId, node.jobKey(), "任务不存在");
      return;
    }
    if (!"NORMAL".equals(job.getStatus())) {
      log.info(
          "[DagInstance] 节点任务非 NORMAL 状态, 标记 SKIPPED: instanceId={} jobKey={} status={}",
          dagInstanceId,
          node.jobKey(),
          job.getStatus());
      markNodeSkipped(dagInstanceId, node.jobKey());
      return;
    }

    // 标记节点 RUNNING
    JobDagNodeInstanceVO nodeInstance =
        dagNodeInstanceRepository.findByDagInstanceAndJob(dagInstanceId, node.jobId());
    if (nodeInstance == null) {
      log.warn("[DagInstance] 节点实例不存在: instanceId={} jobId={}", dagInstanceId, node.jobId());
      return;
    }
    dagNodeInstanceRepository.markRunning(nodeInstance.getId(), LocalDateTime.now());

    // 派发任务（triggerType=DEPENDENT, 抢锁），TaskDispatcher 不可用时跳过
    if (taskDispatcher == null) {
      log.warn("[DagInstance] TaskDispatcher 不可用，跳过 DAG 节点派发: instanceId={} jobKey={}", dagInstanceId, node.jobKey());
      return;
    }
    String logId = taskDispatcher.dispatch(job, null, "DEPENDENT");
    log.info(
        "[DagInstance] 节点派发: instanceId={} jobKey={} logId={}",
        dagInstanceId,
        node.jobKey(),
        logId);

    // 如果 dispatch 同步返回 logId 且任务已执行完成（MANUAL 触发同步执行），
    // 节点状态可能已经通过事件更新，这里不重复处理
    if (logId != null) {
      // 更新节点实例的 logId
      JobDagNodeInstanceVO update = new JobDagNodeInstanceVO();
      update.setId(nodeInstance.getId());
      update.setLogId(logId);
      dagNodeInstanceRepository.updateById(update);
    }
  }

  // ==================== 节点完成处理 ====================

  private void handleNodeCompletion(TaskCompletedEvent event) {
    // 查询是否有 PENDING/RUNNING 状态的节点实例匹配此 jobId
    // 注意：一个 jobId 可能同时属于多个 DAG 实例（不同 DAG 定义包含同一任务）
    // 这里只处理最先匹配的一个（PENDING/RUNNING 状态）
    List<JobDagNodeInstanceVO> candidates = findRunningNodesByJobId(event.jobId());
    if (candidates.isEmpty()) {
      return; // 非 DAG 节点，跳过
    }

    for (JobDagNodeInstanceVO nodeInstance : candidates) {
      processNodeCompletion(nodeInstance, event);
    }
  }

  /**
   * 查询 PENDING/RUNNING 状态的节点实例。
   *
   * <p>P1-P4 性能优化：单条 SQL 按 job_id 过滤活跃节点（PENDING/RUNNING），复杂度 O(1)。
   *
   * @param jobId 任务 ID
   * @return 活跃状态的节点实例列表
   */
  private List<JobDagNodeInstanceVO> findRunningNodesByJobId(String jobId) {
    List<JobDagNodeInstanceVO> activeNodes = dagNodeInstanceRepository.selectActiveByJobId(jobId);
    if (activeNodes.isEmpty()) {
      return List.of();
    }
    return activeNodes.stream()
        .filter(
            ni ->
                ni != null
                    && (DagNodeStatus.PENDING.name().equals(ni.getNodeStatus())
                        || DagNodeStatus.RUNNING.name().equals(ni.getNodeStatus())))
        .toList();
  }

  private void processNodeCompletion(JobDagNodeInstanceVO nodeInstance, TaskCompletedEvent event) {
    String dagInstanceId = nodeInstance.getDagInstanceId();
    DagNodeStatus finalStatus = event.success() ? DagNodeStatus.SUCCESS : DagNodeStatus.FAILED;
    LocalDateTime now = LocalDateTime.now();
    long durationMs =
        nodeInstance.getStartedAt() != null
            ? DateUtils.millisBetween(nodeInstance.getStartedAt(), now)
            : 0;

    // P2-5: 通过 logId 查询 JobLog 获取节点执行结果
    String nodeResultJson = null;
    if (event.success() && event.logId() != null) {
      try {
        JobLogVO jobLog = jobLogRepository.findById(event.logId()).orElse(null);
        if (jobLog != null) {
          nodeResultJson = jobLog.getResultJson();
        }
      } catch (Exception e) {
        log.warn(
            "[DagInstance] 查询节点执行结果异常, 忽略上下文合并: logId={} reason={}", event.logId(), e.getMessage());
      }
    }

    // 更新节点状态（含 resultJson）
    int updated =
        dagNodeInstanceRepository.markFinished(
            nodeInstance.getId(),
            finalStatus.name(),
            now,
            durationMs,
            nodeResultJson,
            event.success() ? null : "任务执行失败",
            event.logId());

    // P0-4: markFinished 返回 0 表示节点状态非 RUNNING（CAS 失败）。
    if (updated == 0) {
      log.debug(
          "[DagInstance] 节点状态非 RUNNING, CAS 失败跳过完成处理: instanceId={} jobKey={} currentStatus={}",
          dagInstanceId,
          nodeInstance.getJobKey(),
          nodeInstance.getNodeStatus());
      return;
    }

    log.info(
        "[DagInstance] 节点完成: instanceId={} jobKey={} status={}",
        dagInstanceId,
        nodeInstance.getJobKey(),
        finalStatus);

    // P2-5: 节点成功时，将结果合并到 DAG 实例级上下文
    if (event.success() && nodeResultJson != null) {
      mergeNodeResultToContext(dagInstanceId, nodeInstance.getJobKey(), nodeResultJson);
    }

    // 加载 DAG 实例和定义
    JobDagInstanceVO instance = dagInstanceRepository.findById(dagInstanceId).orElse(null);
    if (instance == null || !DagInstanceStatus.RUNNING.name().equals(instance.getInstanceStatus())) {
      // P1-4: 实例非 RUNNING 状态（如 PAUSED/CANCELED），不触发后继
      log.info(
          "[DagInstance] 实例非 RUNNING 状态, 不触发后继: instanceId={} status={}",
          dagInstanceId,
          instance == null ? "null" : instance.getInstanceStatus());
      return;
    }
    JobDagVO dag = jobDagRepository.findById(instance.getDagId()).orElse(null);
    if (dag == null) {
      return;
    }
    DagDefinition definition = dagDefinitionCodec.fromJson(dag.getDagDefinition());

    if (event.success()) {
      // P1-11: 增量更新成功计数器并尝试终结
      incrementCounterAndTryFinalize(dagInstanceId, "success");
      // 节点成功：触发后继
      triggerSuccessors(dagInstanceId, instance.getDagId(), nodeInstance.getJobKey(), definition);
    } else {
      // P1-11: 增量更新失败计数器
      dagInstanceRepository.incrementNodeCounter(dagInstanceId, "failed");
      // 节点失败：根据 DAG 级失败策略处理（P2-6 增强）
      DagFailureStrategy dagStrategy = DagFailureStrategy.parse(dag.getFailStrategy());
      handleNodeFailure(dagInstanceId, instance.getDagId(), nodeInstance, definition, dagStrategy);
    }
  }

  /**
   * P2-6: 节点失败时的策略处理。
   *
   * <p>支持四种 DAG 级失败策略：RETRY / ABORT / SKIP_SUBSEQUENT / CONTINUE。
   */
  private void handleNodeFailure(
      String dagInstanceId,
      String dagId,
      JobDagNodeInstanceVO nodeInstance,
      DagDefinition definition,
      DagFailureStrategy dagStrategy) {
    String jobKey = nodeInstance.getJobKey();
    // P2-6: RETRY 策略优先处理
    if (dagStrategy == DagFailureStrategy.RETRY) {
      if (tryRetryNode(nodeInstance, definition)) {
        log.info(
            "[DagInstance] RETRY 重试节点: instanceId={} jobKey={} retry={}/{}",
            dagInstanceId,
            jobKey,
            nodeInstance.getRetryCount() + 1,
            nodeInstance.getMaxRetries());
        return;
      }
      // 重试次数用尽，降级为 ABORT
      log.info("[DagInstance] RETRY 重试次数用尽, 按 ABORT 处理: instanceId={} jobKey={}", dagInstanceId, jobKey);
      int skipped = skipPendingNodes(dagInstanceId);
      if (skipped > 0) {
        incrementCounterAndTryFinalize(dagInstanceId, "skipped");
      } else {
        // 没有跳过的节点，直接尝试终结
        incrementCounterAndTryFinalize(dagInstanceId, "success");
      }
      return;
    }

    if (dagStrategy == DagFailureStrategy.ABORT) {
      int skipped = skipPendingNodes(dagInstanceId);
      log.info("[DagInstance] ABORT, 跳过未完成节点: instanceId={} skipped={}", dagInstanceId, skipped);
      if (skipped > 0) {
        incrementCounterAndTryFinalize(dagInstanceId, "skipped");
      } else {
        incrementCounterAndTryFinalize(dagInstanceId, "success");
      }
    } else if (dagStrategy == DagFailureStrategy.SKIP_SUBSEQUENT) {
      int skipped = skipSubsequentNodes(dagInstanceId, jobKey, definition);
      log.info(
          "[DagInstance] SKIP_SUBSEQUENT, 跳过失败节点后继: instanceId={} jobKey={} skipped={}",
          dagInstanceId,
          jobKey,
          skipped);
      if (skipped > 0) {
        incrementCounterAndTryFinalize(dagInstanceId, "skipped");
      } else {
        incrementCounterAndTryFinalize(dagInstanceId, "success");
      }
    } else {
      // CONTINUE: 仍然触发后继
      triggerSuccessors(dagInstanceId, dagId, jobKey, definition, false);
      // 尝试终结（可能所有后继都已完成）
      incrementCounterAndTryFinalize(dagInstanceId, "success");
    }
  }

  private boolean tryRetryNode(JobDagNodeInstanceVO nodeInstance, DagDefinition definition) {
    int updated = dagNodeInstanceRepository.markRetry(nodeInstance.getId());
    if (updated == 0) {
      return false;
    }
    // 重新查询节点实例获取最新状态（retryCount 已递增）
    JobDagNodeInstanceVO refreshed = dagNodeInstanceRepository.findById(nodeInstance.getId());
    if (refreshed == null) {
      return false;
    }
    // P0-3: 优先使用原始 jobKey 查找 DagNode；LOOP iter 后缀场景下去缀后重试
    DagNode node = definition.findNode(refreshed.getJobKey());
    if (node == null && isLoopIterJobKey(refreshed.getJobKey())) {
      String strippedKey = stripLoopSuffix(refreshed.getJobKey());
      node = definition.findNode(strippedKey);
      log.debug(
          "[DagInstance] RETRY 使用去缀 jobKey 查找 DagNode: original={} stripped={}",
          refreshed.getJobKey(),
          strippedKey);
    }
    if (node == null) {
      log.warn(
          "[DagInstance] RETRY findNode 失败, 节点状态异常: instanceId={} jobKey={}",
          refreshed.getDagInstanceId(),
          refreshed.getJobKey());
      return false;
    }
    dispatchNode(refreshed.getDagInstanceId(), refreshed.getDagId(), node, definition);
    return true;
  }

  private int skipSubsequentNodes(
      String dagInstanceId, String failedJobKey, DagDefinition definition) {
    List<DagEdge> outgoing = definition.outgoingEdges(failedJobKey);
    int skipped = 0;
    for (DagEdge edge : outgoing) {
      skipped += skipNodeAndSubsequent(dagInstanceId, edge.to(), definition);
    }
    return skipped;
  }

  /**
   * 跳过指定节点及其后继节点。
   *
   * @return 跳过的节点数
   */
  private int skipNodeAndSubsequent(
      String dagInstanceId, String jobKey, DagDefinition definition) {
    DagNode node = definition.findNode(jobKey);
    if (node == null) {
      return 0;
    }
    int skipped = 0;
    JobDagNodeInstanceVO nodeInstance =
        dagNodeInstanceRepository.findByDagInstanceAndJobKey(dagInstanceId, jobKey);
    if (nodeInstance != null && DagNodeStatus.PENDING.name().equals(nodeInstance.getNodeStatus())) {
      dagNodeInstanceRepository.markSkipped(nodeInstance.getId());
      skipped++;
      log.debug("[DagInstance] SKIP_SUBSEQUENT 跳过节点: instanceId={} jobKey={}", dagInstanceId, jobKey);
    }
    // 递归跳过后继
    for (DagEdge edge : definition.outgoingEdges(jobKey)) {
      skipped += skipNodeAndSubsequent(dagInstanceId, edge.to(), definition);
    }
    return skipped;
  }

  private int resolveNodeMaxRetries(String jobId) {
    try {
      JobVO job = jobRepository.findById(jobId).orElse(null);
      if (job != null && job.getMaxRetries() != null) {
        return job.getMaxRetries();
      }
    } catch (Exception e) {
      log.warn("[DagInstance] 读取 maxRetries 异常, 默认 0: jobId={} reason={}", jobId, e.getMessage());
    }
    return 0;
  }

  private void triggerSuccessors(
      String dagInstanceId, String dagId, String completedJobKey, DagDefinition definition) {
    triggerSuccessors(dagInstanceId, dagId, completedJobKey, definition, true);
  }

  private void triggerSuccessors(
      String dagInstanceId,
      String dagId,
      String completedJobKey,
      DagDefinition definition,
      boolean predecessorSuccess) {
    List<DagEdge> outgoing = definition.outgoingEdges(completedJobKey);
    for (DagEdge edge : outgoing) {
      DagNode successor = definition.findNode(edge.to());
      if (successor == null) {
        continue;
      }
      // P2-6: 边级失败策略判断
      if (!predecessorSuccess) {
        DagFailureStrategy edgeStrategy = edge.resolveFailStrategy();
        if (!edgeStrategy.shouldTriggerOnFailure()) {
          log.debug(
              "[DagInstance] 边级策略不触发后继: instanceId={} edge={}→{} strategy={}",
              dagInstanceId,
              edge.from(),
              edge.to(),
              edgeStrategy);
          continue;
        }
      }
      if (areAllPredecessorsSuccessful(dagInstanceId, edge.to(), definition)) {
        dispatchNode(dagInstanceId, dagId, successor, definition);
      }
    }
  }

  private boolean areAllPredecessorsSuccessful(
      String dagInstanceId, String jobKey, DagDefinition definition) {
    List<DagEdge> incoming = definition.incomingEdges(jobKey);
    if (incoming.isEmpty()) {
      return true;
    }
    for (DagEdge edge : incoming) {
      DagNode predDagNode = definition.findNode(edge.from());
      JobDagNodeInstanceVO predNode =
          dagNodeInstanceRepository.findByDagInstanceAndJob(dagInstanceId, predDagNode.jobId());
      if (predNode == null || !DagNodeStatus.SUCCESS.name().equals(predNode.getNodeStatus())) {
        return false;
      }
    }
    return true;
  }

  /**
   * 跳过所有 PENDING 状态的节点。
   *
   * @param dagInstanceId DAG 实例 ID
   * @return 跳过的节点数
   */
  private int skipPendingNodes(String dagInstanceId) {
    List<JobDagNodeInstanceVO> nodes = dagNodeInstanceRepository.findByDagInstanceId(dagInstanceId);
    int skipped = 0;
    for (JobDagNodeInstanceVO node : nodes) {
      if (DagNodeStatus.PENDING.name().equals(node.getNodeStatus())) {
        dagNodeInstanceRepository.markSkipped(node.getId());
        skipped++;
      }
    }
    return skipped;
  }

  // ==================== DAG 实例终态处理 ====================

  /**
   * P1-11: 增量更新节点计数器并尝试终结 DAG 实例。
   *
   * <p>性能优化：原实现每次节点完成都全表扫描节点实例表 O(N)
   * 统计各状态计数，总复杂度 O(N²)。新实现：
   *
   * <ol>
   *   <li>原子递增对应计数器（success/failed/skipped），O(1)</li>
   *   <li>读取实例行获取当前计数，判断是否所有节点已完成</li>
   *   <li>若完成，条件 CAS 更新终态，仅有一个 Leader 能成功</li>
   * </ol>
   *
   * @param dagInstanceId DAG 实例 ID
   * @param counter       计数器名称: success / failed / skipped
   */
  private void incrementCounterAndTryFinalize(String dagInstanceId, String counter) {
    // 1. 原子递增计数器
    dagInstanceRepository.incrementNodeCounter(dagInstanceId, counter);

    // 2. 读取实例行获取当前计数
    JobDagInstanceVO instance = dagInstanceRepository.findById(dagInstanceId).orElse(null);
    if (instance == null || !"RUNNING".equals(instance.getInstanceStatus())) {
      return;
    }
    Integer total = instance.getTotalNodes();
    Integer success = instance.getSuccessNodes() != null ? instance.getSuccessNodes() : 0;
    Integer failed = instance.getFailedNodes() != null ? instance.getFailedNodes() : 0;
    Integer skipped = instance.getSkippedNodes() != null ? instance.getSkippedNodes() : 0;

    // 3. 判断是否所有节点已完成
    if (total == null || (success + failed + skipped) < total) {
      return; // 尚有节点未完成
    }

    // 4. 确定终态
    DagInstanceStatus finalStatus;
    String errorMessage;
    if (failed == 0 && skipped == 0) {
      finalStatus = DagInstanceStatus.SUCCESS;
      errorMessage = null;
    } else if (success == 0) {
      finalStatus = DagInstanceStatus.FAILED;
      errorMessage = "所有节点执行失败";
    } else {
      finalStatus = DagInstanceStatus.PARTIAL_SUCCESS;
      errorMessage = "部分节点失败: failed=" + failed + " skipped=" + skipped;
    }

    // 5. 条件 CAS 更新终态
    LocalDateTime now = LocalDateTime.now();
    long durationMs = instance.getStartedAt() != null
        ? DateUtils.millisBetween(instance.getStartedAt(), now)
        : 0;
    int updated = dagInstanceRepository.tryFinalizeInstance(
        dagInstanceId, finalStatus.name(), now, durationMs, errorMessage);

    if (updated > 0) {
      // 更新 DAG 定义的统计计数
      dagInstanceRepository.updateResultStats(instance.getDagId(), finalStatus == DagInstanceStatus.SUCCESS);
      log.info(
          "[DagInstance] 执行完成: instanceId={} status={} total={} success={} failed={} skipped={} durationMs={}",
          dagInstanceId, finalStatus, total, success, failed, skipped, durationMs);
    } else {
      log.debug("[DagInstance] 实例已被其他 Leader 终结: instanceId={}", dagInstanceId);
    }
  }

  private void markInstanceFailed(String dagInstanceId, String errorMessage) {
    try {
      JobDagInstanceVO instance = dagInstanceRepository.findById(dagInstanceId).orElse(null);
      if (instance == null) {
        return;
      }
      LocalDateTime now = LocalDateTime.now();
      long durationMs =
          instance.getStartedAt() != null
              ? DateUtils.millisBetween(instance.getStartedAt(), now)
              : 0;
      dagInstanceRepository.markFinished(
          dagInstanceId,
          DagInstanceStatus.FAILED.name(),
          now,
          durationMs,
          errorMessage,
          0,
          0,
          0,
          0);
    } catch (Exception e) {
      log.error("[DagInstance] 标记实例 FAILED 异常: instanceId={}", dagInstanceId, e);
    }
  }

  private void markNodeFailed(String dagInstanceId, String jobKey, String errorMessage) {
    JobDagNodeInstanceVO node =
        dagNodeInstanceRepository.findByDagInstanceAndJobKey(dagInstanceId, jobKey);
    if (node == null) {
      return;
    }
    LocalDateTime now = LocalDateTime.now();
    long durationMs =
        node.getStartedAt() != null ? DateUtils.millisBetween(node.getStartedAt(), now) : 0;
    dagNodeInstanceRepository.markFinished(
        node.getId(), DagNodeStatus.FAILED.name(), now, durationMs, null, errorMessage, null);
  }

  private void markNodeSkipped(String dagInstanceId, String jobKey) {
    JobDagNodeInstanceVO node =
        dagNodeInstanceRepository.findByDagInstanceAndJobKey(dagInstanceId, jobKey);
    if (node == null) {
      return;
    }
    dagNodeInstanceRepository.markSkipped(node.getId());
    // P1-11: 增量更新跳过计数器并尝试终结
    incrementCounterAndTryFinalize(dagInstanceId, "skipped");
  }

  // ==================== P2-5: 跨节点上下文传递 ====================

  private void mergeNodeResultToContext(
      String dagInstanceId, String jobKey, String nodeResultJson) {
    try {
      Object parsed;
      try {
        parsed = YdszJson.parseObject(nodeResultJson);
      } catch (Exception parseEx) {
        parsed = nodeResultJson;
      }
      ObjectNode mergeFragment = new ObjectNode();
      mergeFragment.put(jobKey, parsed);
      String mergeJson = YdszJson.toJson(mergeFragment);

      dagInstanceRepository.mergeContextAtomic(dagInstanceId, mergeJson);
      log.debug("[DagInstance] 上下文原子合并: instanceId={} jobKey={}", dagInstanceId, jobKey);
    } catch (Exception e) {
      log.warn(
          "[DagInstance] 上下文合并异常, 不影响主流程: instanceId={} jobKey={} reason={}",
          dagInstanceId,
          jobKey,
          e.getMessage());
    }
  }

  private ObjectNode parseContextJson(String contextJson) {
    if (contextJson == null || contextJson.isBlank()) {
      return new ObjectNode();
    }
    try {
      ObjectNode parsed = YdszJson.parseObject(contextJson);
      if (parsed != null) {
        return parsed;
      }
    } catch (Exception e) {
      log.warn("[DagExecutor] 上下文JSON解析失败，使用空上下文: error={}", e.getMessage());
    }
    return new ObjectNode();
  }

  private boolean isLoopIterJobKey(String jobKey) {
    return jobKey != null && jobKey.contains("#loop");
  }

  private String stripLoopSuffix(String jobKey) {
    if (jobKey == null) {
      return null;
    }
    int idx = jobKey.indexOf("#loop");
    return idx > 0 ? jobKey.substring(0, idx) : jobKey;
  }

  /**
   * P2-4: 审批节点拒绝后的回调。
   *
   * <p>审批超时自动拒绝或人工拒绝后调用，递增失败计数器并尝试终结 DAG 实例。
   * 审批拒绝在 DAG 语义中等同于节点执行失败，按 DAG 级 failStrategy 处理。
   *
   * @param dagInstanceId DAG 实例 ID
   */
  public void onApprovalRejected(String dagInstanceId) {
    incrementCounterAndTryFinalize(dagInstanceId, "failed");
  }

  /**
   * P2-5: 获取 DAG 实例级上下文（供业务侧查询跨节点传递的参数）。
   *
   * @param dagInstanceId DAG 实例 ID
   * @return 上下文 JSON 对象（不可变副本）；实例不存在或无上下文返回空对象
   */
  public Map<String, Object> getDagContext(String dagInstanceId) {
    JobDagInstanceVO instance = dagInstanceRepository.findById(dagInstanceId).orElse(null);
    if (instance == null) {
      return new LinkedHashMap<>(0);
    }
    ObjectNode parsed = parseContextJson(instance.getContextJson());
    Object ctxValue = parsed.asValue();
    if (ctxValue instanceof Map<?, ?> rawMap) {
      Map<String, Object> result = new LinkedHashMap<>(rawMap.size());
      rawMap.forEach((k, v) -> {
        if (k instanceof String ks) {
          result.put(ks, v);
        }
      });
      return result;
    }
    return new LinkedHashMap<>(COLLECTION_CAPACITY);
  }
}
