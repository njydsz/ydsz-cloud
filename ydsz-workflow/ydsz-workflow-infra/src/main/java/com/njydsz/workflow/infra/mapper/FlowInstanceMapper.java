package com.njydsz.workflow.infra.mapper;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import com.njydsz.workflow.domain.entity.FlowInstance;
import com.njydsz.workflow.domain.query.FlowInstancePageQuery;

/**
 * 流程实例 Mapper
 *
 * <p>对应数据表 <code>ydsz_flow_instance</code>，存储每次流程发起生成的运行实例。
 *
 * <p>流程实例是「流程定义的一次具体执行」（含发起人/业务关联/当前节点/状态/变量），按 RUNNING/APPROVED/REJECTED 状态推进，结束态归档到 {@code
 * ydsz_flow_his_instance}。
 *
 * <p><b>主要索引：</b>
 *
 * <ul>
 *   <li>uk_business — (tenantId+businessType+businessId) 唯一索引（一业务一实例）
 *   <li>idx_initiator — 发起人维度索引
 *   <li>idx_flow_status — 流程状态过滤索引（待办/已办查询）
 * </ul>
 *
 * <p><b>多租户：</b>由 MyBatis 拦截器自动注入 {@code tenant_id} 过滤条件，本接口不感知。
 *
 * <p><b>逻辑删除：</b>{@code deleted} 字段标识，所有查询自动过滤已删除记录。
 *
 * @author ydsz-team
 * @since 26.10.01
 * @see com.njydsz.workflow.domain.entity.FlowInstance 流程实例实体
 * @see com.njydsz.workflow.server.service.FlowInstanceService 流程实例 Service
 * @see com.baomidou.mybatisplus.core.mapper.BaseMapper MyBatis-Plus 通用 Mapper
 */
@Mapper
public interface FlowInstanceMapper extends BaseMapper<FlowInstance> {

  /**
   * 根据业务关联查实例（P1-2: 含 tenant_id 过滤 + 仅活跃状态）
   *
   * @param tenantId 租户 ID
   * @param businessType 业务类型编码
   * @param businessId 业务单据 ID
   * @return 匹配的流程实例；不存在返回 null
   */
  FlowInstance selectByBusiness(
      @Param("tenantId") String tenantId,
      @Param("businessType") String businessType,
      @Param("businessId") String businessId);

  /**
   * 根据业务类型 + 业务单据 ID + 状态查询流程实例（草稿场景）
   *
   * @param businessType 业务类型
   * @param businessId 业务单据 ID
   * @param flowStatus 流程状态（如 DRAFT）
   * @return 流程实例实体；不存在返回 null
   */
  FlowInstance selectByBusinessAndStatus(
      @Param("businessType") String businessType,
      @Param("businessId") String businessId,
      @Param("flowStatus") String flowStatus);

  /**
   * 状态更新
   *
   * @param id 流程实例 ID
   * @param flowStatus 目标流程状态
   * @param currentNodeCode 当前节点编码
   * @param currentNodeName 当前节点名称
   * @param endAt 实例结束时间（进行中传 null）
   * @param durationMs 运行耗时毫秒
   * @param updatedBy 更新人用户 ID
   * @return 受影响行数
   */
  int updateStatus(
      @Param("id") String id,
      @Param("flowStatus") String flowStatus,
      @Param("currentNodeCode") String currentNodeCode,
      @Param("currentNodeName") String currentNodeName,
      @Param("endAt") LocalDateTime endAt,
      @Param("durationMs") Long durationMs,
      @Param("updatedBy") Long updatedBy);

  /**
   * P2-18: 更新流程变量 JSON（用于持久化 terminate reason 等元信息）
   *
   *
   * @param id 流程实例 ID
   * @param variable 流程变量 JSON 字符串
   * @param updatedBy 更新人用户 ID
   * @return 受影响行数
   */
    int updateVariable(
      @Param("id") String id,
      @Param("variable") String variable,
      @Param("updatedBy") Long updatedBy);

  /**
   * 发起人维度查询
   *
   * @param initiatorId 发起人用户 ID
   * @param flowStatus 流程状态过滤条件（可空）
   * @return 实例列表
   */
  List<FlowInstance> selectByInitiator(
      @Param("initiatorId") String initiatorId, @Param("flowStatus") String flowStatus);

  /**
   * P2-23: 实例多维分页查询
   *
   * <p>P1-3: 新增 {@code dataScopeFilter} 参数，支持数据权限 SQL 片段注入。
   *
   * @param query 分页查询参数对象（含筛选条件、分页参数、数据权限 SQL 片段）
   * @return 实例列表
   */
  List<FlowInstance> selectPage(@Param("query") FlowInstancePageQuery query);

  /**
   * P2-23: 实例多维分页计数
   *
   * @param query 分页查询参数对象（含筛选条件、数据权限 SQL 片段）
   * @return 总数
   */
  long countPage(@Param("query") FlowInstancePageQuery query);

  /**
   * 更新实例的 dueAt 字段（子流程超时用）
   *
   *
   * @param id 流程实例 ID
   * @param dueAt 截止日期时间
   * @param updatedBy 更新人用户 ID
   * @return 受影响行数
   */
  int updateDueAt(
      @Param("id") String id,
      @Param("dueAt") LocalDateTime dueAt,
      @Param("updatedBy") Long updatedBy);

  /**
   * 查询超期的子流程实例（dueAt < now 且状态为 RUNNING 且有 parentInstanceId）
   *
   * @param tenantId 租户 ID（可空）
   * @return 超期子流程实例列表
   */
  List<FlowInstance> selectOverdueInstances(@Param("tenantId") String tenantId);

  /**
   * P2-4: 按 flow_status 分组计数（监控概览用，避免多次 count 查询）
   *
   * @param tenantId 租户 ID（可空）
   * @return 每种状态一行：flowStatus / cnt
   */
  List<Map<String, Object>> selectCountGroupByStatus(@Param("tenantId") String tenantId);

  /**
   * P2-4: 统计今日新增/完成实例数
   *
   * <p>今日新增按 start_at &gt;= 今日 00:00:00 过滤； 今日完成按 end_at &gt;= 今日 00:00:00 过滤。
   *
   * @param tenantId 租户 ID（可空）
   * @return 单行：todayNewCount / todayCompletedCount
   */
  Map<String, Object> selectTodayCount(@Param("tenantId") String tenantId);

  /**
   * P2-4: 按流程编码分组统计实例数（监控分布图用）
   *
   * @param tenantId 租户 ID（可空）
   * @param startTime start_at 下界（可空）
   * @param endTime start_at 上界（可空）
   * @return 每个流程一行：flowCode / flowName / cnt
   */
  List<Map<String, Object>> selectFlowTypeDistribution(
      @Param("tenantId") String tenantId,
      @Param("startTime") LocalDateTime startTime,
      @Param("endTime") LocalDateTime endTime);

  /**
   * P2-4: 按日期分组统计新增/完成实例数（监控趋势图用）
   *
   * <p>新增按 start_at 日期分组；完成按 end_at 日期分组；分别聚合后做外连接。 实现采用两次 GROUP BY 后在 Java 层合并（避免 SQL FULL OUTER
   * JOIN 复杂性）。
   *
   * @param tenantId 租户 ID（可空）
   * @param startTime start_at 下界
   * @param endTime start_at 上界
   * @return 每天一行：date / newCount
   */
  List<Map<String, Object>> selectDailyNewCount(
      @Param("tenantId") String tenantId,
      @Param("startTime") LocalDateTime startTime,
      @Param("endTime") LocalDateTime endTime);

  /**
   * P2-4: 按日期分组统计完成实例数
   *
   * @param tenantId 租户 ID（可空）
   * @param startTime end_at 下界
   * @param endTime end_at 上界
   * @return 每天一行：date / completedCount
   */
  List<Map<String, Object>> selectDailyCompletedCount(
      @Param("tenantId") String tenantId,
      @Param("startTime") LocalDateTime startTime,
      @Param("endTime") LocalDateTime endTime);

  /**
   * P2-5: 统计某流程定义的在途实例数（flow_status = 'RUNNING'）。
   *
   * <p>用于变更影响分析：判断老版本定义是否还有未完成的实例。
   *
   * @param definitionId 流程定义 ID
   * @return 在途实例数
   */
  long countRunningByDefinition(@Param("definitionId") String definitionId);

  /**
   * P2-5: 按当前节点分组统计某流程定义的在途实例数。
   *
   * <p>用于变更影响分析：识别哪些节点有在途实例，评估节点变更的影响范围。
   *
   * @param definitionId 流程定义 ID
   * @return 每个节点一行：currentNodeCode / currentNodeName / cnt
   */
  List<Map<String, Object>> selectRunningGroupByNode(@Param("definitionId") String definitionId);

  /**
   * P0-2: 查询 RUNNING 状态但无 PENDING/CLAIMED 任务的异常实例
   *
   * <p>用于一致性对账：找出「实例在运行但没有活跃任务」的数据不一致场景（可能由事务部分提交、JVM 崩溃等原因导致）。
   *
   * @param limit 返回条数上限（防止全表扫描）
   * @return 异常实例列表（id / flow_code / flow_name / business_type / business_id / start_at）
   */
  List<Map<String, Object>> selectRunningWithoutTask(@Param("limit") int limit);

  /**
   * P0-2: 批量更新实例状态为 ERROR（一致性修复用）
   *
   * @param instanceIds 实例 ID 列表
   * @return 更新行数
   */
  int batchMarkError(@Param("instanceIds") List<String> instanceIds);

  // ==================== F-06 异常告警检测 ====================

  /**
   * 查询卡住的运行实例（RUNNING 且 start_at 早于阈值）。
   *
   * @param tenantId 租户 ID
   * @param threshold 开始时间阈值
   * @return 卡住实例列表（instanceId / nodeCode / nodeName / stuckHours / createdAt）
   */
  List<Map<String, Object>> selectStuckInstances(
      @Param("tenantId") String tenantId,
      @Param("threshold") LocalDateTime threshold);

  /**
   * 统计超期未完成的运行实例数量。
   *
   * @param tenantId 租户 ID
   * @param now 当前时间
   * @return 超期实例数
   */
  long countOverdueInstances(
      @Param("tenantId") String tenantId,
      @Param("now") LocalDateTime now);

  /**
   * N+1 治理: 使用 PostgreSQL 递归 CTE 一次性计算流程实例的嵌套深度。
   *
   * <p>替代 {@code FlowSubProcessServiceImpl#getNestingDepth} 中 while 循环逐层 findById 的 N+1 查询。
   *
   * @param instanceId 起始流程实例 ID
   * @param maxDepth 最大追溯深度（安全上限）
   * @return 嵌套深度（0 = 顶层, 1 = 一级子流程, ...）
   */
  int selectNestingDepth(
      @Param("instanceId") String instanceId,
      @Param("maxDepth") int maxDepth);

  // ==================== F-04 变更影响预览 ====================

  /**
   * 查询指定流程定义下运行中的实例（含当前节点信息）。
   *
   * @param tenantId 租户 ID
   * @param definitionId 流程定义 ID
   * @return 运行中实例列表（instanceId / currentNodeCode / currentNodeName / businessId）
   */
  List<Map<String, Object>> selectRunningByDefinitionId(
      @Param("tenantId") String tenantId,
      @Param("definitionId") String definitionId);
}
