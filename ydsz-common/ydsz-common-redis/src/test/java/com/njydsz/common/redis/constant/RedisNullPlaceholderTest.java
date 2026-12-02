package com.njydsz.common.redis.constant;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link RedisNullPlaceholder} 空值占位符契约测试。
 *
 * @author ydsz-team
 * @since 26.12.01
 */
@DisplayName("RedisNullPlaceholder：空值标记判定")
class RedisNullPlaceholderTest {

  @Test
  @DisplayName("MARKER 自身被识别，普通值与 null 不被误判")
  void should_identify_marker_only() {
    assertThat(RedisNullPlaceholder.isMarker(RedisNullPlaceholder.MARKER)).isTrue();
    assertThat(RedisNullPlaceholder.isMarker("real-value")).isFalse();
    assertThat(RedisNullPlaceholder.isMarker(null)).isFalse();
    assertThat(RedisNullPlaceholder.isMarker("")).isFalse();
  }

  @Test
  @DisplayName("常量类构造器私有且调用即抛 UnsupportedOperationException")
  void should_refuse_instantiation() throws Exception {
    var constructor = RedisNullPlaceholder.class.getDeclaredConstructor();
    constructor.setAccessible(true);

    assertThatThrownBy(constructor::newInstance)
        .isInstanceOf(java.lang.reflect.InvocationTargetException.class)
        .hasCauseInstanceOf(UnsupportedOperationException.class);
  }
}
