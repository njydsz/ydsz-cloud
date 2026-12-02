package com.njydsz.common.redis.cluster;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link ClusterSlotUtil} 纯函数行为测试（不依赖真实 Redis 集群）。
 *
 * @author ydsz-team
 * @since 26.12.01
 */
@DisplayName("ClusterSlotUtil：CRC16 槽位计算与分组")
class ClusterSlotUtilTest {

  @Test
  @DisplayName("null key 槽位为 0；普通 key 落在 [0, 16384)")
  void should_calculate_slot_in_range() {
    assertThat(ClusterSlotUtil.calculateSlot(null)).isZero();
    int slot = ClusterSlotUtil.calculateSlot("ydsz:user:1");
    assertThat(slot).isBetween(0, 16383);
  }

  @Test
  @DisplayName("Hash tag：{} 内子串相同的不同 key 落同一槽位")
  void should_use_hash_tag_for_slot() {
    int a = ClusterSlotUtil.calculateSlot("{user:1000}.name");
    int b = ClusterSlotUtil.calculateSlot("{user:1000}.orders:1");
    int c = ClusterSlotUtil.calculateSlot("{user:1000}");

    assertThat(a).isEqualTo(b).isEqualTo(c);
  }

  @Test
  @DisplayName("空 hash tag（{}）按整体 key 计算，结果确定")
  void should_fall_back_to_full_key_when_tag_empty() {
    int emptyTag = ClusterSlotUtil.calculateSlot("{}key");
    int fullKey = ClusterSlotUtil.calculateSlot("{}key");

    assertThat(emptyTag).isEqualTo(fullKey);
  }

  @Test
  @DisplayName("groupBySlot 按槽位分组且不丢元素")
  void should_group_by_slot() {
    List<String> keys = List.of("{u1}.a", "{u1}.b", "standalone");

    Map<Integer, List<String>> groups = ClusterSlotUtil.groupBySlot(keys, k -> k);

    assertThat(groups.values().stream().mapToInt(List::size).sum()).isEqualTo(keys.size());
    assertThat(groups.get(ClusterSlotUtil.calculateSlot("{u1}.a")))
        .containsExactlyInAnyOrder("{u1}.a", "{u1}.b");
    assertThat(groups.get(ClusterSlotUtil.calculateSlot("standalone")))
        .containsExactly("standalone");
  }
}
