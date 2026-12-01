package com.njydsz.literule.web;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.cloud.client.discovery.EnableDiscoveryClient;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.FilterType;
import org.springframework.scheduling.annotation.EnableScheduling;

import com.njydsz.common.audit.annotation.EnableYdszAudit;
import com.njydsz.common.auth.annotation.EnableYdszAuth;
import com.njydsz.common.feign.annotation.EnableYdszFeign;
import com.njydsz.common.locales.config.EnableYdszI18n;
import com.njydsz.common.safe.annotation.EnableYdszSafe;

/**
 * 规则引擎服务启动类
 *
 * <p>承载 YDSZ 规则引擎核心能力：规则定义/编排/评估/灰度/回放/审批/CEP。
 *
 * <p>独立部署、独立 JVM 进程，注册到 Nacos，对外提供 REST API（{@code /ruleEngine/**}）。
 *
 * <h3>端口与构建顺序</h3>
 *
 * <ul>
 *   <li>端口：9007（按构建顺序 8/10）
 *   <li>服务名：{@code ydsz-literule}
 *   <li>配置中心：Nacos（共享 {@code ydsz-common.yaml} + 本服务 data-id）
 * </ul>
 *
 * <h3>跨服务联动</h3>
 *
 * <ul>
 *   <li>规则触发 → 通过 {@code CronjobServiceClient} 联动定时任务
 *   <li>规则触发 → 通过 {@code WorkflowServiceClient} 联动工作流审批
 *   <li>规则触发 → 通过 {@code DefaultAlertActionHandler} 联动消息中心告警
 * </ul>
 *
 * @author ydsz-team
 * @since 26.10.01
 */
@ComponentScan(
    basePackages = {"com.njydsz.literule", "com.njydsz.common"},
    excludeFilters =
        @ComponentScan.Filter(type = FilterType.ANNOTATION, classes = AutoConfiguration.class))
@SpringBootApplication
@EnableDiscoveryClient
@EnableYdszAuth
@EnableYdszSafe
@EnableYdszAudit
@EnableYdszFeign
@EnableYdszI18n
@EnableScheduling
public class LiteruleApplication {

  /**
   * 应用入口方法
   *
   * @param args 启动参数
   */
  public static void main(String[] args) {
    SpringApplication.run(LiteruleApplication.class, args);
  }
}
