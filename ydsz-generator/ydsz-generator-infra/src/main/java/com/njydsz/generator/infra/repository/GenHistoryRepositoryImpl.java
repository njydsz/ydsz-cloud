package com.njydsz.generator.infra.repository;

import java.util.List;
import java.util.Optional;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Repository;

import com.njydsz.generator.domain.repository.GenHistoryRepository;
import com.njydsz.generator.entity.GenHistory;
import com.njydsz.generator.mapper.GenHistoryMapper;

/**
 * 代码生成任务历史 Repository 实现。
 *
 * <p>基于 MyBatis-Plus BaseMapper，直接使用 domain Entity 作为持久化实体。
 *
 * @author ydsz-team
 * @since 26.09.05
 */
@Slf4j
@Repository
@RequiredArgsConstructor
public class GenHistoryRepositoryImpl implements GenHistoryRepository {

  /** 单次查询最大记录数限制，防止分页参数过载。 */
  private static final int MAX_QUERY_LIMIT = 100;

  private final GenHistoryMapper mapper;

  @Override
  public GenHistory save(final GenHistory history) {
    if (history.getId() == null) {
      mapper.insert(history);
    } else {
      mapper.updateById(history);
    }
    log.info("保存生成任务 id={} status={}", history.getId(), history.getTaskStatus());
    return history;
  }

  @Override
  public Optional<GenHistory> findById(final String id) {
    return Optional.ofNullable(mapper.selectById(id));
  }

  @Override
  public List<GenHistory> findRecent(final int limit) {
    int safeLimit = Math.min(Math.max(limit, 1), MAX_QUERY_LIMIT);
    LambdaQueryWrapper<GenHistory> wrapper = new LambdaQueryWrapper<>();
    wrapper.orderByDesc(GenHistory::getStartedAt)
        .last("LIMIT " + safeLimit);
    return mapper.selectList(wrapper);
  }

  @Override
  public List<GenHistory> findByStatus(final String status) {
    LambdaQueryWrapper<GenHistory> wrapper = new LambdaQueryWrapper<>();
    wrapper.eq(GenHistory::getTaskStatus, status)
        .orderByDesc(GenHistory::getStartedAt);
    return mapper.selectList(wrapper);
  }

  @Override
  public void deleteById(final String id) {
    mapper.deleteById(id);
    log.info("删除任务记录 id={}", id);
  }

  @Override
  public long count() {
    return mapper.selectCount(null);
  }
}
