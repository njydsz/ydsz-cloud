package com.njydsz.system.infra.repository;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.njydsz.system.domain.converter.SystemConverter;
import com.njydsz.system.domain.dto.ConfigDTO;
import com.njydsz.system.domain.entity.Config;
import com.njydsz.system.domain.query.ConfigPageQuery;
import com.njydsz.system.domain.vo.ConfigVO;
import com.njydsz.system.infra.mapper.ConfigMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link ConfigRepositoryImpl} 纯 Mock 单测（不依赖数据库）。
 *
 * <p>覆盖「Mapper 调用委托 + Converter 映射 + 空值/边界分支」等纯逻辑路径， 属于 P1-5 infra 层补测试批次在 system 模块的落点。
 *
 * @author ydsz-team
 * @since 26.12.01
 */
@DisplayName("ConfigRepositoryImpl：仓储委托与边界分支")
@ExtendWith(MockitoExtension.class)
class ConfigRepositoryImplTest {

  @Mock private ConfigMapper configMapper;

  private ConfigRepositoryImpl repository;

  /**
   * 初始化 MyBatis-Plus 实体表信息缓存。
   *
   * <p>{@code LambdaQueryWrapper} 构建时需要从 TableInfo 缓存解析列名； 单测环境没有 ORM 引导，必须手工注册一次。
   */
  @BeforeAll
  static void initTableInfo() {
    MapperBuilderAssistant assistant =
        new MapperBuilderAssistant(new MybatisConfiguration(), "");
    TableInfoHelper.initTableInfo(assistant, Config.class);
  }

  @BeforeEach
  void setUp() {
    repository = new ConfigRepositoryImpl(configMapper, converterFake());
  }

  /**
   * 构造 {@link SystemConverter} 的动态代理替身。
   *
   * <p>infra 测试类路径没有 MapStruct 运行时（mapstruct 为 provided），无法用
   * {@code Mappers.getMapper}；Mockito 也无法直接 mock 该接口。这里按方法名返回
   * 最小可用映射结果，足以覆盖仓储层的委托与边界分支。
   *
   * @return 仅实现被测路径的 Converter 代理
   */
  private static SystemConverter converterFake() {
    return (SystemConverter)
        Proxy.newProxyInstance(
            SystemConverter.class.getClassLoader(),
            new Class<?>[] {SystemConverter.class},
          (proxy, method, args) ->
              switch (method.getName()) {
                case "entityToVO" -> {
                  Config source = (Config) args[0];
                  ConfigVO target = new ConfigVO();
                  target.setId(source.getId());
                  target.setConfigKey(source.getConfigKey());
                  target.setConfigGroup(source.getConfigGroup());
                  target.setStatus(source.getStatus());
                  yield target;
                }
                case "configListToVO" -> {
                  @SuppressWarnings("unchecked")
                  List<Config> sources = (List<Config>) args[0];
                  yield sources.stream()
                      .map(
                          source -> {
                            ConfigVO target = new ConfigVO();
                            target.setId(source.getId());
                            target.setConfigKey(source.getConfigKey());
                            target.setConfigGroup(source.getConfigGroup());
                            target.setStatus(source.getStatus());
                            return target;
                          })
                      .collect(Collectors.toList());
                }
                case "dtoToEntity" -> {
                  ConfigDTO dto = (ConfigDTO) args[0];
                  Config entity = new Config();
                  entity.setConfigKey(dto.getConfigKey());
                  entity.setConfigGroup(dto.getConfigGroup());
                  entity.setId("snow-1");
                  yield entity;
                }
                case "dtoToEntityWithId" -> {
                  ConfigDTO dto = (ConfigDTO) args[0];
                  Config entity = new Config();
                  entity.setId(dto.getId());
                  entity.setConfigKey(dto.getConfigKey());
                  entity.setConfigGroup(dto.getConfigGroup());
                  yield entity;
                }
                case "configDtosToEntities" -> {
                  @SuppressWarnings("unchecked")
                  List<ConfigDTO> dtos = (List<ConfigDTO>) args[0];
                  yield dtos.stream()
                      .map(
                          dto -> {
                            Config entity = new Config();
                            entity.setId(dto.getId());
                            entity.setConfigKey(dto.getConfigKey());
                            entity.setConfigGroup(dto.getConfigGroup());
                            return entity;
                          })
                      .collect(Collectors.toList());
                }
                default -> {
                  yield null;
                }
              });
  }

  private Config entity(String key) {
    Config config = new Config();
    config.setId("id-" + key);
    config.setConfigKey(key);
    config.setConfigGroup("sys");
    config.setStatus("ENABLED");
    return config;
  }

  @Test
  @DisplayName("findEnabledByKey：命中映射为 VO，未命中返回 empty")
  void should_find_enabled_by_key() {
    Config entity = entity("a");
    lenient().when(configMapper.selectByConfigKey("a")).thenReturn(entity);
    lenient().when(configMapper.selectByConfigKey("missing")).thenReturn(null);

    Optional<ConfigVO> hit = repository.findEnabledByKey("a");
    assertThat(hit).isPresent();
    assertThat(hit.get().getConfigKey()).isEqualTo("a");
    assertThat(repository.findEnabledByKey("missing")).isEmpty();
  }

  @Test
  @DisplayName("findById：命中/未命中")
  void should_find_by_id() {
    Config entity = entity("b");
    lenient().when(configMapper.selectById("id-b")).thenReturn(entity);

    Optional<ConfigVO> hit = repository.findById("id-b");
    assertThat(hit).isPresent();
    assertThat(hit.get().getId()).isEqualTo("id-b");
    assertThat(repository.findById("nope")).isEmpty();
  }

  @Test
  @DisplayName("existsByGroupAndKey：count 为 null 或 0 时返回 false")
  void should_check_exists() {
    when(configMapper.selectCount(any())).thenReturn(1L);
    assertThat(repository.existsByGroupAndKey("sys", "k")).isTrue();

    when(configMapper.selectCount(any())).thenReturn(0L);
    assertThat(repository.existsByGroupAndKey("sys", "k")).isFalse();

    when(configMapper.selectCount(any())).thenReturn(null);
    assertThat(repository.existsByGroupAndKey("sys", "k")).isFalse();
  }

  @Test
  @DisplayName("loadGroupKeySet：空入参短路，非空时拼接 group/key")
  void should_load_group_key_set() {
    assertThat(repository.loadGroupKeySet(Set.of())).isEmpty();
    assertThat(repository.loadGroupKeySet(null)).isEmpty();

    when(configMapper.selectList(any())).thenReturn(List.of(entity("k1")));

    assertThat(repository.loadGroupKeySet(Set.of("sys"))).containsExactly("sys/k1");
  }

  @Test
  @DisplayName("findByPage：透传分页参数并组装 PageResponse")
  void should_find_by_page() {
    ConfigPageQuery query = new ConfigPageQuery();
    query.setPageNum(2);
    query.setPageSize(10);

    Page<Config> page = new Page<>(2, 10);
    page.setRecords(List.of(entity("p")));
    page.setTotal(1);
    when(configMapper.selectPage(any(), any())).thenReturn(page);

    var result = repository.findByPage(query);

    assertThat(result.getTotal()).isEqualTo(1);
    assertThat(result.getPageNum()).isEqualTo(2);
    assertThat(result.getPageSize()).isEqualTo(10);
    assertThat(result.getData()).hasSize(1);
    verify(configMapper).selectPage(any(), any());
  }

  @Test
  @DisplayName("insert：成功后回填 snowflake ID 到 DTO")
  void should_insert_and_backfill_id() {
    ConfigDTO dto = new ConfigDTO();
    dto.setConfigKey("n");
    dto.setConfigGroup("sys");
    when(configMapper.insert(any(Config.class))).thenReturn(1);

    assertThat(repository.insert(dto)).isTrue();
    assertThat(dto.getId()).isNotBlank();

    when(configMapper.insert(any(Config.class))).thenReturn(0);
    assertThat(repository.insert(dto)).isFalse();
  }

  @Test
  @DisplayName("updateById / deleteById / insertBatch 委托 Mapper 并返回布尔")
  void should_delegate_cud() {
    ConfigDTO dto = new ConfigDTO();
    dto.setId("id-u");
    dto.setConfigKey("u");
    dto.setConfigGroup("sys");
    when(configMapper.updateById(any(Config.class))).thenReturn(1);
    assertThat(repository.updateById(dto)).isTrue();

    when(configMapper.deleteById(anyString())).thenReturn(1);
    assertThat(repository.deleteById("id-u")).isTrue();

    when(configMapper.insertBatch(any())).thenReturn(1);
    assertThat(repository.insertBatch(List.of(dto))).isTrue();
  }

  @Test
  @DisplayName("findForCursor：无条件时仅按 is_deleted 过滤，映射结果透出")
  void should_find_for_cursor_without_filters() {
    when(configMapper.selectList(any())).thenReturn(List.of(entity("c")));

    List<ConfigVO> result = repository.findForCursor(null, null, null, 20);

    assertThat(result).hasSize(1);
    assertThat(result.get(0).getConfigKey()).isEqualTo("c");
  }
}
