package com.njydsz.message.infra.handler;

import java.sql.CallableStatement;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

import org.apache.ibatis.type.JdbcType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.njydsz.message.domain.enums.receipt.ReadStatusEnum;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link ReadStatusTypeHandler} int(0/1) ↔ 枚举双向转换测试。
 *
 * @author ydsz-team
 * @since 26.12.01
 */
@DisplayName("ReadStatusTypeHandler：已读状态类型转换")
class ReadStatusTypeHandlerTest {

  private PreparedStatement preparedStatement;
  private CallableStatement callableStatement;
  private ResultSet resultSet;

  private final ReadStatusTypeHandler handler = new ReadStatusTypeHandler();

  /**
   * 手工创建 mock（本模块测试类路径未引入 mockito-junit-jupiter）。
   */
  @BeforeEach
  void setUp() {
    preparedStatement = org.mockito.Mockito.mock(PreparedStatement.class);
    callableStatement = org.mockito.Mockito.mock(CallableStatement.class);
    resultSet = org.mockito.Mockito.mock(ResultSet.class);
  }

  @Test
  @DisplayName("setNonNullParameter：READ→1，其余→0")
  void should_map_enum_to_int() throws SQLException {
    handler.setNonNullParameter(preparedStatement, 3, ReadStatusEnum.READ, JdbcType.INTEGER);
    verify(preparedStatement).setInt(3, 1);

    handler.setNonNullParameter(preparedStatement, 4, ReadStatusEnum.UNREAD, null);
    verify(preparedStatement).setInt(4, 0);
  }

  @Test
  @DisplayName("getNullableResult(ResultSet, columnName)：1→READ，0→UNREAD，NULL→UNREAD")
  void should_read_from_result_set_by_name() throws SQLException {
    when(resultSet.getInt("read_status")).thenReturn(1);
    when(resultSet.wasNull()).thenReturn(false);
    assertThat(handler.getNullableResult(resultSet, "read_status")).isEqualTo(ReadStatusEnum.READ);

    when(resultSet.getInt("read_status")).thenReturn(0);
    assertThat(handler.getNullableResult(resultSet, "read_status")).isEqualTo(ReadStatusEnum.UNREAD);

    when(resultSet.getInt("read_status")).thenReturn(0);
    when(resultSet.wasNull()).thenReturn(true);
    assertThat(handler.getNullableResult(resultSet, "read_status")).isEqualTo(ReadStatusEnum.UNREAD);
  }

  @Test
  @DisplayName("getNullableResult(ResultSet, columnIndex)：1→READ，0→UNREAD")
  void should_read_from_result_set_by_index() throws SQLException {
    when(resultSet.getInt(1)).thenReturn(1);
    when(resultSet.wasNull()).thenReturn(false);
    assertThat(handler.getNullableResult(resultSet, 1)).isEqualTo(ReadStatusEnum.READ);

    when(resultSet.getInt(1)).thenReturn(7);
    assertThat(handler.getNullableResult(resultSet, 1)).isEqualTo(ReadStatusEnum.UNREAD);
  }

  @Test
  @DisplayName("getNullableResult(CallableStatement, columnIndex)：1→READ，NULL→UNREAD")
  void should_read_from_callable_statement() throws SQLException {
    when(callableStatement.getInt(2)).thenReturn(1);
    when(callableStatement.wasNull()).thenReturn(false);
    assertThat(handler.getNullableResult(callableStatement, 2)).isEqualTo(ReadStatusEnum.READ);

    when(callableStatement.getInt(2)).thenReturn(0);
    when(callableStatement.wasNull()).thenReturn(true);
    assertThat(handler.getNullableResult(callableStatement, 2)).isEqualTo(ReadStatusEnum.UNREAD);
  }
}
