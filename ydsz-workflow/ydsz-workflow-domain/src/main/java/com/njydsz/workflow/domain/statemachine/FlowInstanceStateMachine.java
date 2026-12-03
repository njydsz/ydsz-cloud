package com.njydsz.workflow.domain.statemachine;

import java.util.List;
import java.util.Map;
import java.util.Set;

import lombok.extern.slf4j.Slf4j;

import com.njydsz.common.locales.util.I18n;
import com.njydsz.workflow.domain.enums.FlowInstanceStatus;
import com.njydsz.workflow.domain.exception.WorkflowException;
import com.njydsz.workflow.domain.exception.WorkflowExceptionCode;

/**
 * 流程实例状态机（Domain 层）。
 *
 * <p>封装 {@link FlowInstanceStatus} 的状态流转规则，提供统一的状态变更入口和校验能力。
 * 所有流程实例状态变更必须通过本状态机进行，禁止直接设置 {@code flowStatus} 字段。
 *
 * <p><b>设计原则：</b>
 *
 * <ul>
 *   <li>单一职责：只负责状态流转校验，不涉及业务逻辑
 *   <li>不可变：状态机无状态，可安全注入为 Spring 单例
 *   <li>早失败：状态流转非法时立即抛出异常，避免脏数据
 *   <li>对称设计：与 {@link FlowTaskStateMachine}（任务级状态机）形成对称结构
 * </ul>
 *
 * <p><b>使用示例：</b>
 *
 * <pre>{@code
 * // 校验状态流转是否合法
 * stateMachine.validateTransition(currentStatus, targetStatus);
 *
 * // 执行状态变更（带校验）
 * stateMachine.requireTransition(currentStatus, targetStatus);
 *
 * // 获取当前状态可流转的目标状态集合
 * Set<FlowInstanceStatus> available = stateMachine.getAvailableTransitions(currentStatus);
 * }</pre>
 *
 * <p><b>状态流转规则：</b>
 *
 * <ul>
 *   <li>RUNNING → SUSPENDED / COMPLETED / TERMINATED / REJECTED / ERROR / ROLLED_BACK
 *   <li>SUSPENDED → RUNNING（恢复）/ TERMINATED / REJECTED / ERROR
 *   <li>ERROR → RUNNING（重试）/ TERMINATED / REJECTED / ROLLED_BACK
 *   <li>COMPLETED → ROLLED_BACK（撤销已完成的实例）
 *   <li>TERMINATED / REJECTED / ROLLED_BACK 为终态，不可再流转
 * </ul>
 *
 * @author ydsz-team
 * @since 26.10.01
 * @see FlowInstanceStatus 流程实例状态枚举
 * @see FlowTaskStateMachine 任务级状态机（对称设计）
 */
@Slf4j
public class FlowInstanceStateMachine {

  // ============================== 状态流转规则表 ==============================

  /** 运行态可流转目标状态集合 */
  private static final Map<FlowInstanceStatus, Set<FlowInstanceStatus>> RUNNING_TRANSITIONS =
      Map.of(
          FlowInstanceStatus.RUNNING,
          Set.of(
              FlowInstanceStatus.SUSPENDED,
              FlowInstanceStatus.COMPLETED,
              FlowInstanceStatus.TERMINATED,
              FlowInstanceStatus.REJECTED,
              FlowInstanceStatus.ERROR,
              FlowInstanceStatus.ROLLED_BACK),
          FlowInstanceStatus.SUSPENDED,
          Set.of(
              FlowInstanceStatus.RUNNING,
              FlowInstanceStatus.TERMINATED,
              FlowInstanceStatus.REJECTED,
              FlowInstanceStatus.ERROR),
          FlowInstanceStatus.ERROR,
          Set.of(
              FlowInstanceStatus.RUNNING,
              FlowInstanceStatus.TERMINATED,
              FlowInstanceStatus.REJECTED,
              FlowInstanceStatus.ROLLED_BACK));

  /** 已完成态可流转目标状态集合（仅支持回滚） */
  private static final Map<FlowInstanceStatus, Set<FlowInstanceStatus>> COMPLETED_TRANSITIONS =
      Map.of(FlowInstanceStatus.COMPLETED, Set.of(FlowInstanceStatus.ROLLED_BACK));

  /** 草稿态可流转目标状态集合（提交审批 / 取消草稿） */
  private static final Map<FlowInstanceStatus, Set<FlowInstanceStatus>> DRAFT_TRANSITIONS =
      Map.of(
          FlowInstanceStatus.DRAFT,
          Set.of(FlowInstanceStatus.RUNNING, FlowInstanceStatus.TERMINATED));

  // ============================== 核心方法 ==============================

  /**
   * 校验状态流转是否合法。
   *
   * <p>与 {@link FlowInstanceStatus#canTransitTo} 语义对齐，额外提供日志记录和详细错误信息。
   *
   * @param current 当前状态（不可为 null）
   * @param target 目标状态（不可为 null）
   * @return true=允许流转；false=非法流转
   * @throws IllegalArgumentException 当 current 或 target 为 null 时
   */
  public boolean validateTransition(FlowInstanceStatus current, FlowInstanceStatus target) {
    if (current == null || target == null) {
      throw new WorkflowException(
          "workflow.validation.transition_params_required",
          I18n.message(
              "workflow.validation.transition_params_required",
              new Object[] {current, target}));
    }
    if (current == target) {
      log.debug(I18n.message("workflow.statemachine.instance.state.unchanged", new Object[]{current}));
      return true;
    }
    boolean allowed = current.canTransitTo(target);
    if (!allowed) {
      log.warn(I18n.message("workflow.statemachine.instance.illegal.transition", new Object[]{current, target}));
    }
    return allowed;
  }

  /**
   * 校验状态流转，非法时抛出异常。
   *
   * <p>适用于业务层需要强制校验状态流转的场景，异常信息包含当前状态和目标状态。
   *
   * @param current 当前状态（不可为 null）
   * @param target 目标状态（不可为 null）
   * @throws WorkflowException 当状态流转非法时，异常码为 {@link
   *     WorkflowExceptionCode#ILLEGAL_STATE_TRANSITION} 或参数为 null 时码为 {@link
   *     WorkflowExceptionCode#FLOW_STATE_INVALID}
   */
  public void requireTransition(FlowInstanceStatus current, FlowInstanceStatus target) {
    if (current == null || target == null) {
      throw new WorkflowException(
          "workflow.validation.transition_params_required",
          I18n.message(
              "workflow.validation.transition_params_required",
              new Object[] {current, target}));
    }
    if (!validateTransition(current, target)) {
      throw new WorkflowException(WorkflowExceptionCode.ILLEGAL_STATE_TRANSITION, current.name() + " -> " + target.name());
    }
  }

  /**
   * 获取当前状态可流转的目标状态集合。
   *
   * <p>适用于前端展示可用操作按钮、或业务层需要动态判断可用操作的场景。
   *
   * <p>集合内容与 {@link FlowInstanceStatus#canTransitTo} 严格同源：规则表按状态穷举，终态里没有
   * 出边的状态返回空集合。<b>COMPLETED 是"终态但有出边"的例外</b>（撤销已完成实例 → ROLLED_BACK），
   * 因此不能用 {@code isTerminal()} 提前短路——曾经这样做，导致 COMPLETED_TRANSITIONS 表不可达、
   * 前端拿到的可用操作集永远不含"撤销"，而 {@code requireTransition(COMPLETED, ROLLED_BACK)} 却放行。
   *
   * @param current 当前状态（不可为 null）
   * @return 可流转的目标状态集合（不可变集合，无出边的状态返回空集合）
   * @throws WorkflowException 当 current 为 null 时
   */
  public Set<FlowInstanceStatus> getAvailableTransitions(FlowInstanceStatus current) {
    if (current == null) {
      throw new WorkflowException("workflow.validation.current_status_required", I18n.message("workflow.validation.current_status_required"));
    }
    Set<FlowInstanceStatus> transitions = RUNNING_TRANSITIONS.get(current);
    if (transitions != null) {
      return transitions;
    }
    transitions = COMPLETED_TRANSITIONS.get(current);
    if (transitions != null) {
      return transitions;
    }
    transitions = DRAFT_TRANSITIONS.get(current);
    return transitions != null ? transitions : Set.of();
  }

  /**
   * 判断当前状态是否为终态。
   *
   * @param status 状态（不可为 null）
   * @return true=终态；false=非终态
   * @throws IllegalArgumentException 当 status 为 null 时
   */
  public boolean isTerminal(FlowInstanceStatus status) {
    if (status == null) {
      throw new WorkflowException("workflow.validation.status_required", I18n.message("workflow.validation.status_required"));
    }
    return status.isTerminal();
  }

  /**
   * 判断当前状态是否为活跃态（流程正在运行中）。
   *
   * @param status 状态（不可为 null）
   * @return true=活跃态；false=非活跃态
   * @throws WorkflowException 当 status 为 null 时
   */
  public boolean isActive(FlowInstanceStatus status) {
    if (status == null) {
      throw new WorkflowException("workflow.validation.status_required", I18n.message("workflow.validation.status_required"));
    }
    return status == FlowInstanceStatus.RUNNING
        || status == FlowInstanceStatus.SUSPENDED
        || status == FlowInstanceStatus.ERROR;
  }

  /**
   * 获取所有活跃态状态集合。
   *
   * @return 活跃态状态集合（不可变集合）
   */
  public Set<FlowInstanceStatus> getActiveStatuses() {
    return Set.of(
        FlowInstanceStatus.RUNNING, FlowInstanceStatus.SUSPENDED, FlowInstanceStatus.ERROR);
  }

  /**
   * 返回真正不可再流转的终态集合。
   *
   * <p><b>不含 COMPLETED</b>：{@code canTransitTo} 允许 {@code COMPLETED → ROLLED_BACK}
   * （撤销已完成实例），因此 COMPLETED 不是终态。历史缺陷（26.11.06 修复）曾将
   * COMPLETED 列入本集合，与 {@code canTransitTo} 矛盾，会导致归档 Job 误把
   * 已完成实例当终态处理，与撤销逻辑冲突。
   *
   * <p>若需“流程已结束”语义（含正常完成），请用 {@link FlowInstanceStatus#isFinished()}。
   *
   * @return 终态集合（TERMINATED / REJECTED / ROLLED_BACK）
   */
  public Set<FlowInstanceStatus> getTerminalStatuses() {
    return Set.of(
        FlowInstanceStatus.TERMINATED,
        FlowInstanceStatus.REJECTED,
        FlowInstanceStatus.ROLLED_BACK);
  }

  /**
   * 判断当前状态是否为运行中。
   *
   * @param status 状态（不可为 null）
   * @return true=运行中；false=非运行中
   * @throws WorkflowException 当 status 为 null 时
   */
  public boolean isRunning(FlowInstanceStatus status) {
    if (status == null) {
      throw new WorkflowException("workflow.validation.status_required", I18n.message("workflow.validation.status_required"));
    }
    return status == FlowInstanceStatus.RUNNING;
  }

  /**
   * 获取状态流转的描述信息。
   *
   * <p>用于日志记录、审计追踪或前端展示。
   *
   * @param current 当前状态
   * @param target 目标状态
   * @return 状态流转描述（如 "RUNNING → COMPLETED: 流程完成"）
   */
  public String getTransitionDescription(FlowInstanceStatus current, FlowInstanceStatus target) {
    if (current == null || target == null) {
      return I18n.message("workflow.instance.transition.unknown");
    }
    if (current == target) {
      return I18n.message("workflow.instance.transition.no.change", new Object[] {current.name()});
    }
    return switch (target) {
      case RUNNING -> I18n.message("workflow.instance.transition.RUNNING", new Object[] {current});
      case SUSPENDED -> I18n.message("workflow.instance.transition.SUSPENDED", new Object[] {current});
      case COMPLETED -> I18n.message("workflow.instance.transition.COMPLETED", new Object[] {current});
      case TERMINATED -> I18n.message("workflow.instance.transition.TERMINATED", new Object[] {current});
      case REJECTED -> I18n.message("workflow.instance.transition.REJECTED", new Object[] {current});
      case ERROR -> I18n.message("workflow.instance.transition.ERROR", new Object[] {current});
      case ROLLED_BACK -> I18n.message("workflow.instance.transition.ROLLED_BACK", new Object[] {current});
      case DRAFT -> I18n.message("workflow.instance.transition.DRAFT", new Object[] {current});
    };
  }

  /**
   * 获取所有状态枚举值。
   *
   * @return 所有状态枚举值列表
   */
  public List<FlowInstanceStatus> getAllStates() {
    return List.of(FlowInstanceStatus.values());
  }
}
