package com.njydsz.generator.service;

import java.sql.Connection;
import java.sql.DriverManager;
import java.util.List;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.njydsz.generator.converter.DatasourceConverter;
import com.njydsz.generator.domain.repository.GenDatasourceRepository;
import com.njydsz.generator.entity.GenDatasource;
import com.njydsz.generator.enums.DbDialectEnum;
import com.njydsz.generator.vo.GenDatasourceRespVO;

/**
 * 数据源领域服务。
 *
 * <p>管理代码生成器的数据库连接配置（多数据源），提供连接测试、CRUD 等能力。
 *
 * @author ydsz-team
 * @since 26.09.05
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DatasourceService {

  private final GenDatasourceRepository datasourceRepository;

  /**
   * 查询全部数据源（响应 VO，不含敏感字段）。
   *
   * @return 数据源 VO 列表
   */
  public List<GenDatasourceRespVO> listAllVO() {
    return DatasourceConverter.toRespVOList(datasourceRepository.findAll());
  }

  /**
   * 查询默认数据源（响应 VO，不含敏感字段）。
   *
   * @return 数据源 VO
   */
  public GenDatasourceRespVO getDefaultVO() {
    return datasourceRepository.findByDefaultTrue()
        .map(DatasourceConverter::toRespVO)
        .orElse(null);
  }

  /**
   * 根据 ID 查询数据源。
   *
   * @param id 数据源 ID
   * @return Optional 数据源
   */
  public GenDatasource getById(String id) {
    return datasourceRepository.findById(id).orElse(null);
  }

  /**
   * 测试数据库连接。
   *
   * @param datasource 待测试的数据源
   * @return 连接是否成功
   */
  public boolean testConnection(GenDatasource datasource) {
    try {
      String driverClass = datasource.getDialect() != null
          ? DbDialectEnum.valueOf(datasource.getDialect()).getDriverClass()
          : DbDialectEnum.fromUrl(datasource.getJdbcUrl()).getDriverClass();
      Class.forName(driverClass);
      try (Connection conn = DriverManager.getConnection(
          datasource.getJdbcUrl(), datasource.getUsername(), datasource.getPassword())) {
        return conn != null && !conn.isClosed();
      }
    } catch (Exception e) {
      log.warn("数据源连接测试失败 name={} error={}", datasource.getName(), e.getMessage());
      return false;
    }
  }

  /**
   * 创建数据源。
   *
   * @param datasource 数据源实体
   * @return 持久化后的实体
   */
  @Transactional(rollbackFor = Exception.class)
  public GenDatasource create(GenDatasource datasource) {
    datasource.setId(null);
    if (datasource.getDialect() == null) {
      datasource.setDialect(DbDialectEnum.fromUrl(datasource.getJdbcUrl()).getDialect());
    }
    return datasourceRepository.save(datasource);
  }

  /**
   * 创建数据源并返回响应 VO（不含敏感字段）。
   *
   * @param datasource 数据源实体
   * @return 持久化后的响应 VO
   */
  @Transactional(rollbackFor = Exception.class)
  public GenDatasourceRespVO createAndReturnVO(GenDatasource datasource) {
    GenDatasource saved = create(datasource);
    return DatasourceConverter.toRespVO(saved);
  }

  /**
   * 更新数据源。
   *
   * @param datasource 数据源实体
   * @return 持久化后的实体
   */
  @Transactional(rollbackFor = Exception.class)
  public GenDatasource update(GenDatasource datasource) {
    if (datasource.getDialect() == null) {
      datasource.setDialect(DbDialectEnum.fromUrl(datasource.getJdbcUrl()).getDialect());
    }
    return datasourceRepository.save(datasource);
  }

  /**
   * 更新数据源并返回响应 VO（不含敏感字段）。
   *
   * @param datasource 数据源实体
   * @return 持久化后的响应 VO
   */
  @Transactional(rollbackFor = Exception.class)
  public GenDatasourceRespVO updateAndReturnVO(GenDatasource datasource) {
    GenDatasource saved = update(datasource);
    return DatasourceConverter.toRespVO(saved);
  }

  /**
   * 删除数据源。
   *
   * @param id 数据源 ID
   */
  @Transactional(rollbackFor = Exception.class)
  public void deleteById(String id) {
    datasourceRepository.deleteById(id);
    log.info("删除数据源 id={}", id);
  }

  /**
   * 统计数据源总数。
   *
   * @return 总数
   */
  public long count() {
    return datasourceRepository.count();
  }
}
