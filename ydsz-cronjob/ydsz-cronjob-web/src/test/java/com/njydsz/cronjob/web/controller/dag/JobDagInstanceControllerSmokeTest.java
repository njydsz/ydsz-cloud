package com.njydsz.cronjob.web.controller.dag;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.MediaType;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.web.servlet.MockMvc;

import com.njydsz.common.exception.code.CoreExceptionCode;
import com.njydsz.common.exception.custom.SysException;
import com.njydsz.common.exception.handler.MvcExceptionHandler;
import com.njydsz.common.test.BaseControllerMockTest;
import com.njydsz.cronjob.domain.enums.CronjobExceptionCode;
import com.njydsz.cronjob.domain.vo.JobDagInstanceVO;
import com.njydsz.cronjob.domain.vo.JobDagNodeInstanceVO;
import com.njydsz.cronjob.server.service.dag.JobDagInstanceService;
import com.njydsz.cronjob.server.vo.DagInstanceVisualizationVO;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * {@link JobDagInstanceController} Smoke Test。
 *
 * <p>覆盖 DAG 实例查询/控制端点 {@code /cronjob/dag/instance/**}：
 *
 * <ul>
 *   <li>GET {@code /{instanceId}} — 实例详情
 *   <li>GET {@code /dag/{dagId}} — 按 DAG 查实例（limit 默认 20）
 *   <li>GET {@code /status/{status}} — 按状态查实例
 *   <li>GET {@code /{instanceId}/nodes} — 节点列表
 *   <li>GET {@code /{instanceId}/visualization} — 可视化数据
 *   <li>GET {@code /{instanceId}/mermaid} — Mermaid 文本
 *   <li>PUT {@code /{instanceId}/pause|resume|cancel|context} — 运行时控制
 * </ul>
 *
 * <p>验证路径变量/请求参数绑定、{@code limit} 默认值、成功信封字段、 以及 Service 抛 {@link SysException} 时经
 * {@link MvcExceptionHandler} 产出的错误信封。
 *
 * <p><b>为什么异常分支要装配 advice：</b>未装配 advice 的 {@code standaloneSetup} 下，Controller 抛出的异常会直接
 * 冒泡成 {@code ServletException}（MockMvc 的默认 resolver 只处理框架级异常），测试只能断言 5xx 而无法验证错误码；
 * 生产环境由 {@code MvcExceptionHandler} 统一把 {@code SysException} 映射为
 * {@code HTTP 状态码（取自异常）+ YdszResponse{code,msg}}，这里显式装配以断言真实生产行为。
 *
 * @author ydsz-smoke-test
 * @since 26.11.06
 */
class JobDagInstanceControllerSmokeTest extends BaseControllerMockTest {

  private MockMvc mockMvc;
  private MockMvc adviceMockMvc;

  @org.mockito.Mock
  private JobDagInstanceService jobDagInstanceService;

  @org.mockito.InjectMocks
  private JobDagInstanceController controller;

  @BeforeEach
  void setUp() {
    mockMvc = standaloneSetup(controller);
    adviceMockMvc =
        standaloneSetupWithAdvice(
            new MvcExceptionHandler(
                new MockEnvironment(), null, absentProvider(), absentProvider(), absentProvider()),
            controller);
  }

  /**
   * 构造一个「容器里没有这个 bean」的 {@code ObjectProvider}，用于脱离 Spring 容器手工装配 advice。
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

  private JobDagInstanceVO instanceVo() {
    JobDagInstanceVO vo = new JobDagInstanceVO();
    vo.setId("inst-001");
    vo.setDagId("dag-001");
    vo.setDagKey("demo-dag");
    vo.setInstanceStatus("RUNNING");
    vo.setTriggerType("MANUAL");
    vo.setTriggerBy("user-001");
    vo.setTotalNodes(3);
    vo.setSuccessNodes(1);
    vo.setFailedNodes(0);
    return vo;
  }

  private JobDagNodeInstanceVO nodeVo() {
    JobDagNodeInstanceVO vo = new JobDagNodeInstanceVO();
    vo.setId("node-inst-001");
    vo.setDagInstanceId("inst-001");
    vo.setJobKey("job-key-A");
    vo.setNodeStatus("SUCCESS");
    return vo;
  }

  @Nested
  @DisplayName("GET /cronjob/dag/instance/{instanceId}")
  class GetInstance {

    @Test
    @DisplayName("should return instance detail in success envelope")
    void should_return_instance_detail() throws Exception {
      when(jobDagInstanceService.getInstanceById("inst-001")).thenReturn(instanceVo());

      mockMvc.perform(get("/cronjob/dag/instance/{instanceId}", "inst-001"))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.code").value(SUCCESS_CODE))
          .andExpect(jsonPath("$.data.id").value("inst-001"))
          .andExpect(jsonPath("$.data.instanceStatus").value("RUNNING"));
    }

    @Test
    @DisplayName("should return B92103 + HTTP 404 when instance not found (advice)")
    void should_surface_not_found() throws Exception {
      // Service 按契约抛 SysException(DAG_INSTANCE_NOT_FOUND)：code=B92103 / httpStatus=404
      when(jobDagInstanceService.getInstanceById("inst-404"))
          .thenThrow(SysException.of(CronjobExceptionCode.DAG_INSTANCE_NOT_FOUND));

      adviceMockMvc
          .perform(get("/cronjob/dag/instance/{instanceId}", "inst-404"))
          .andExpect(status().isNotFound())
          .andExpect(jsonPath("$.code").value("B92103"))
          .andExpect(jsonPath("$.msg").value("cronjob.dag.instance.not.found"));
    }
  }

  @Nested
  @DisplayName("GET /cronjob/dag/instance/dag/{dagId}")
  class ListByDag {

    @Test
    @DisplayName("should default limit to 20 when param absent")
    void should_default_limit() throws Exception {
      when(jobDagInstanceService.listByDagId("dag-001", 20)).thenReturn(List.of(instanceVo()));

      mockMvc.perform(get("/cronjob/dag/instance/dag/{dagId}", "dag-001"))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.code").value(SUCCESS_CODE))
          .andExpect(jsonPath("$.data[0].id").value("inst-001"));

      verify(jobDagInstanceService).listByDagId("dag-001", 20);
    }

    @Test
    @DisplayName("should bind explicit limit param")
    void should_bind_limit_param() throws Exception {
      when(jobDagInstanceService.listByDagId("dag-001", 5)).thenReturn(List.of());

      mockMvc.perform(get("/cronjob/dag/instance/dag/{dagId}", "dag-001").param("limit", "5"))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.code").value(SUCCESS_CODE))
          .andExpect(jsonPath("$.data").isEmpty());

      verify(jobDagInstanceService).listByDagId("dag-001", 5);
    }
  }

  @Nested
  @DisplayName("GET /cronjob/dag/instance/status/{status}")
  class ListByStatus {

    @Test
    @DisplayName("should return instances filtered by status")
    void should_list_by_status() throws Exception {
      when(jobDagInstanceService.listByStatus("FAILED")).thenReturn(List.of(instanceVo()));

      mockMvc.perform(get("/cronjob/dag/instance/status/{status}", "FAILED"))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.code").value(SUCCESS_CODE))
          .andExpect(jsonPath("$.data[0].instanceStatus").value("RUNNING"));

      verify(jobDagInstanceService).listByStatus("FAILED");
    }
  }

  @Nested
  @DisplayName("GET /cronjob/dag/instance/{instanceId}/nodes")
  class ListNodes {

    @Test
    @DisplayName("should return node list for instance")
    void should_return_nodes() throws Exception {
      when(jobDagInstanceService.listNodes("inst-001")).thenReturn(List.of(nodeVo()));

      mockMvc.perform(get("/cronjob/dag/instance/{instanceId}/nodes", "inst-001"))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.code").value(SUCCESS_CODE))
          .andExpect(jsonPath("$.data[0].jobKey").value("job-key-A"))
          .andExpect(jsonPath("$.data[0].nodeStatus").value("SUCCESS"));
    }
  }

  @Nested
  @DisplayName("GET /cronjob/dag/instance/{instanceId}/visualization|mermaid")
  class Visualization {

    @Test
    @DisplayName("should return visualization VO in success envelope")
    void should_return_visualization() throws Exception {
      DagInstanceVisualizationVO vo = new DagInstanceVisualizationVO();
      vo.setInstance(instanceVo());
      vo.setNodeInstances(List.of(nodeVo()));
      when(jobDagInstanceService.getVisualization("inst-001")).thenReturn(vo);

      mockMvc.perform(get("/cronjob/dag/instance/{instanceId}/visualization", "inst-001"))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.code").value(SUCCESS_CODE))
          .andExpect(jsonPath("$.data.instance.id").value("inst-001"))
          .andExpect(jsonPath("$.data.nodeInstances[0].jobKey").value("job-key-A"));
    }

    @Test
    @DisplayName("should return mermaid text")
    void should_return_mermaid() throws Exception {
      when(jobDagInstanceService.getMermaidDiagram("inst-001"))
          .thenReturn("```mermaid\ngraph TD\n  A-->B\n```");

      mockMvc.perform(get("/cronjob/dag/instance/{instanceId}/mermaid", "inst-001"))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.code").value(SUCCESS_CODE))
          .andExpect(jsonPath("$.data").value("```mermaid\ngraph TD\n  A-->B\n```"));
    }
  }

  @Nested
  @DisplayName("PUT /cronjob/dag/instance/{instanceId}/pause|resume|cancel")
  class Control {

    @Test
    @DisplayName("should pause instance and return success(null) envelope")
    void should_pause() throws Exception {
      mockMvc.perform(put("/cronjob/dag/instance/{instanceId}/pause", "inst-001"))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.code").value(SUCCESS_CODE))
          .andExpect(jsonPath("$.data").doesNotExist());

      verify(jobDagInstanceService).pauseInstance("inst-001");
    }

    @Test
    @DisplayName("should resume instance")
    void should_resume() throws Exception {
      mockMvc.perform(put("/cronjob/dag/instance/{instanceId}/resume", "inst-001"))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.code").value(SUCCESS_CODE))
          .andExpect(jsonPath("$.data").doesNotExist());

      verify(jobDagInstanceService).resumeInstance("inst-001");
    }

    @Test
    @DisplayName("should cancel instance")
    void should_cancel() throws Exception {
      mockMvc.perform(put("/cronjob/dag/instance/{instanceId}/cancel", "inst-001"))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.code").value(SUCCESS_CODE))
          .andExpect(jsonPath("$.data").doesNotExist());

      verify(jobDagInstanceService).cancelInstance("inst-001");
    }

    @Test
    @DisplayName("should return B92103 + HTTP 404 when pause throws SysException (advice)")
    void should_surface_pause_exception() throws Exception {
      doThrow(SysException.of(CronjobExceptionCode.DAG_INSTANCE_NOT_FOUND))
          .when(jobDagInstanceService)
          .pauseInstance("inst-404");

      adviceMockMvc
          .perform(put("/cronjob/dag/instance/{instanceId}/pause", "inst-404"))
          .andExpect(status().isNotFound())
          .andExpect(jsonPath("$.code").value("B92103"))
          .andExpect(jsonPath("$.msg").value("cronjob.dag.instance.not.found"));
    }
  }

  @Nested
  @DisplayName("PUT /cronjob/dag/instance/{instanceId}/context")
  class UpdateContext {

    @Test
    @DisplayName("should bind raw JSON string body and delegate to service")
    void should_update_context() throws Exception {
      mockMvc.perform(
              put("/cronjob/dag/instance/{instanceId}/context", "inst-001")
                  .contentType(MediaType.APPLICATION_JSON)
                  .content("{\"orderId\":\"o-1\"}"))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.code").value(SUCCESS_CODE))
          .andExpect(jsonPath("$.data").doesNotExist());

      verify(jobDagInstanceService).updateContext(eq("inst-001"), eq("{\"orderId\":\"o-1\"}"));
    }

    @Test
    @DisplayName("should return B92103 + HTTP 404 when instance missing (advice)")
    void should_surface_update_exception() throws Exception {
      doThrow(SysException.of(CronjobExceptionCode.DAG_INSTANCE_NOT_FOUND))
          .when(jobDagInstanceService)
          .updateContext(any(), any());

      adviceMockMvc
          .perform(
              put("/cronjob/dag/instance/{instanceId}/context", "inst-404")
                  .contentType(MediaType.APPLICATION_JSON)
                  .content("{}"))
          .andExpect(status().isNotFound())
          .andExpect(jsonPath("$.code").value("B92103"))
          .andExpect(jsonPath("$.msg").value("cronjob.dag.instance.not.found"));
    }
  }
}
