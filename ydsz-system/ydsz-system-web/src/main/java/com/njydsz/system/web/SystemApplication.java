package com.njydsz.system.web;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.cloud.client.discovery.EnableDiscoveryClient;
import org.springframework.cloud.openfeign.EnableFeignClients;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.FilterType;
import org.springframework.scheduling.annotation.EnableScheduling;

import com.njydsz.common.audit.annotation.EnableYdszAudit;
import com.njydsz.common.auth.annotation.EnableYdszAuth;
import com.njydsz.common.base.config.ConditionalOnPlatform;
import com.njydsz.common.base.config.PlatformMode;
import com.njydsz.common.feign.annotation.EnableYdszFeign;
import com.njydsz.common.locales.config.EnableYdszI18n;
import com.njydsz.common.safe.annotation.EnableYdszSafe;

/**
 * 系统基础服务启动类。
 *
 * <p>承载系统配置、数据字典、应用注册（OAuth2 client_id）、系统变量等横切关注点。 复用 common-config（热加载）、common-audit、common-cache
 * 等公共模块。
 *
 * @author ydsz-team
 * @since 26.10.01
 */
@ComponentScan(
    basePackages = {"com.njydsz.system", "com.njydsz.common"},
    excludeFilters =
        @ComponentScan.Filter(type = FilterType.ANNOTATION, classes = AutoConfiguration.class))
@SpringBootApplication
@EnableDiscoveryClient
@EnableYdszAuth
@EnableYdszAudit
@EnableYdszSafe
@EnableYdszFeign
@EnableFeignClients(basePackages = "com.njydsz.system.api.client")
@EnableYdszI18n
@ConditionalOnPlatform(PlatformMode.WEB)
@MapperScan("com.njydsz.system.infra.mapper")
@EnableScheduling
public class SystemApplication {

  /**
   * 系统基础服务启动入口。
   *
   * @param args 命令行参数
   */
  public static void main(String[] args) {
    SpringApplication.run(SystemApplication.class, args);
  }
}
