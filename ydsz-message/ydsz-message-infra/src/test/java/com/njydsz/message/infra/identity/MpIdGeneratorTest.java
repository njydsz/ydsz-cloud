package com.njydsz.message.infra.identity;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.njydsz.common.util.id.SnowflakeIdGenerator;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link MpIdGenerator} 委托契约测试（ADR-008：ID 生成统一走 common-util）。
 *
 * @author ydsz-team
 * @since 26.12.01
 */
@DisplayName("MpIdGenerator：委托 common-util 雪花生成器")
class MpIdGeneratorTest {

  @Test
  @DisplayName("nextId 返回数字字符串，nextLong 返回原始 Long")
  void should_delegate_to_snowflake() {
    SnowflakeIdGenerator snowflakeIdGenerator = org.mockito.Mockito.mock(SnowflakeIdGenerator.class);
    org.mockito.Mockito.when(snowflakeIdGenerator.nextId()).thenReturn(1234567890123456789L);
    MpIdGenerator generator = new MpIdGenerator(snowflakeIdGenerator);

    assertThat(generator.nextId()).isEqualTo("1234567890123456789");
    assertThat(generator.nextLong()).isEqualTo(1234567890123456789L);
  }
}
