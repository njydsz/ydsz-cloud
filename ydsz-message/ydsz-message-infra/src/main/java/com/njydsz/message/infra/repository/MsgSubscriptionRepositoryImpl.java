package com.njydsz.message.infra.repository;

import java.util.List;
import java.util.Optional;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Repository;

import com.njydsz.common.core.constant.PageConstants;
import com.njydsz.common.core.response.PageResponse;
import com.njydsz.common.domain.query.OrderItem;
import com.njydsz.message.domain.converter.MessageConverter;
import com.njydsz.message.domain.entity.MsgSubscription;
import com.njydsz.message.domain.query.MsgSubscriptionQuery;
import com.njydsz.message.domain.repository.MsgSubscriptionRepository;
import com.njydsz.message.domain.vo.MsgSubscriptionVO;
import com.njydsz.message.infra.mapper.config.MsgSubscriptionMapper;

/**
 * 消息订阅关系仓储实现（Infra 层）。
 *
 * <p>实现 {@link MsgSubscriptionRepository} 接口，封装 MsgSubscriptionMapper 数据访问细节。
 *
 * @author ydsz-team
 * @since 26.10.01
 */
@Repository
@RequiredArgsConstructor
public class MsgSubscriptionRepositoryImpl implements MsgSubscriptionRepository {

  private final MsgSubscriptionMapper msgSubscriptionMapper;

  private final MessageConverter converter;

  @Override
  public boolean save(MsgSubscriptionVO vo) {
    MsgSubscription entity = voToEntity(vo);
    return msgSubscriptionMapper.insert(entity) > 0;
  }

  @Override
  public boolean update(MsgSubscriptionVO vo) {
    MsgSubscription entity = voToEntity(vo);
    return msgSubscriptionMapper.updateById(entity) > 0;
  }

  @Override
  public Optional<MsgSubscriptionVO> findOne(MsgSubscriptionQuery query) {
    QueryWrapper<MsgSubscription> wrapper = buildWrapper(query);
    return Optional.ofNullable(msgSubscriptionMapper.selectOne(wrapper)).map(converter::entityToVO);
  }

  @Override
  public List<MsgSubscriptionVO> findList(MsgSubscriptionQuery query) {
    QueryWrapper<MsgSubscription> wrapper = buildWrapper(query);
    applyPagination(wrapper, query.getPageNum(), query.getPageSize());
    return converter.subscriptionListToVO(msgSubscriptionMapper.selectList(wrapper));
  }

  @Override
  public long count(MsgSubscriptionQuery query) {
    QueryWrapper<MsgSubscription> wrapper = buildWrapper(query);
    Long count = msgSubscriptionMapper.selectCount(wrapper);
    return count != null ? count : 0L;
  }

  @Override
  public PageResponse<List<MsgSubscriptionVO>> findPage(MsgSubscriptionQuery query) {
    Page<MsgSubscription> page = new Page<>(query.getPageNum(), query.getPageSize());
    QueryWrapper<MsgSubscription> wrapper = buildWrapper(query);
    wrapper.orderByDesc("created_at");
    IPage<MsgSubscription> entityPage = msgSubscriptionMapper.selectPage(page, wrapper);
    List<MsgSubscriptionVO> vos = converter.subscriptionListToVO(entityPage.getRecords());
    return PageResponse.success(entityPage.getTotal(), (long) query.getPageNum(), (long) query.getPageSize(), vos);
  }

  private QueryWrapper<MsgSubscription> buildWrapper(MsgSubscriptionQuery query) {
    QueryWrapper<MsgSubscription> wrapper = new QueryWrapper<>();
    if (query.getUserId() != null && !query.getUserId().isBlank()) {
      wrapper.eq("user_id", query.getUserId());
    }
    if (query.getTopicCode() != null && !query.getTopicCode().isBlank()) {
      wrapper.eq("topic_code", query.getTopicCode());
    }
    if (query.getChannel() != null && !query.getChannel().isBlank()) {
      wrapper.eq("channel", query.getChannel());
    }
    if (query.getStatus() != null && !query.getStatus().isBlank()) {
      wrapper.eq("status", query.getStatus());
    }
    wrapper.eq("is_deleted", 0);
    // 处理排序
    if (query.getOrderItems() != null) {
      for (OrderItem item : query.getOrderItems()) {
        if (item != null && item.getColumn() != null && !item.getColumn().isBlank()) {
          if (item.getDirection() == OrderItem.Direction.ASC) {
            wrapper.orderByAsc(item.getColumn());
          } else {
            wrapper.orderByDesc(item.getColumn());
          }
        }
      }
    }
    return wrapper;
  }

  private MsgSubscription voToEntity(MsgSubscriptionVO vo) {
    if (vo == null) {
      return null;
    }
    MsgSubscription entity = new MsgSubscription();
    entity.setId(vo.getId());
    entity.setUserId(vo.getUserId());
    entity.setTopicCode(vo.getTopicCode());
    entity.setChannel(vo.getChannel());
    entity.setStatus(vo.getStatus());
    entity.setRoleScope(vo.getRoleScope());
    entity.setExtra(vo.getExtra());
    entity.setUnsubscribedAt(vo.getUnsubscribedAt());
    return entity;
  }

  /**
   * 当查询 DTO 携带分页参数时，为 wrapper 追加 LIMIT/OFFSET。
   *
   * <p>调用方（如健康探针、批量对账）可通过 {@code PageQuery.pageNum/pageSize}
   * 限制返回量；未设置分页时不改变既有行为（向后兼容）。
   *
   * @param wrapper MyBatis-Plus 查询条件构造器
   * @param pageNum 页码（从 1 开始），null 或 &lt;=0 表示不分页
   * @param pageSize 每页条数，null 或 &lt;=0 表示不分页
   */
  protected void applyPagination(
      QueryWrapper<?> wrapper,
      Integer pageNum,
      Integer pageSize) {
    if (pageNum == null || pageSize == null || pageNum <= 0 || pageSize <= 0) {
      return;
    }
    int safePageSize = Math.min(pageSize, PageConstants.MAX_PAGE_SIZE);
    wrapper.last("LIMIT " + safePageSize + " OFFSET " + (long) (pageNum - 1) * safePageSize);
  }

}
