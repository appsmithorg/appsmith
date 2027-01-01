package com.external.plugins;

import com.appsmith.external.configurations.connectionpool.ConnectionPoolConfig;
import com.appsmith.external.datatypes.ClientDataType;
import com.appsmith.external.dtos.ExecuteActionDTO;
import com.appsmith.external.models.ActionConfiguration;
import com.appsmith.external.models.DatasourceConfiguration;
import com.appsmith.external.models.Param;
import com.appsmith.external.models.Property;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;
import reactor.test.StepVerifier;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RedshiftPreparedStatementTest {
    @Mock
    Connection connection;

    @Mock
    PreparedStatement prepared;

    @Mock
    ResultSet rows;

    @Mock
    ResultSetMetaData metadata;

    @Mock
    Statement statement;

    @Mock
    HikariDataSource pool;

    @Mock
    HikariPoolMXBean stats;

    @Mock
    ConnectionPoolConfig config;

    @InjectMocks
    RedshiftPlugin.RedshiftPluginExecutor executor;

    private final ExecuteActionDTO execution = new ExecuteActionDTO();
    private final ActionConfiguration action = new ActionConfiguration();
    private final DatasourceConfiguration datasource = new DatasourceConfiguration();

    @BeforeEach
    void connect() throws SQLException {
        when(pool.isRunning()).thenReturn(true);
        when(pool.getHikariPoolMXBean()).thenReturn(stats);
        when(pool.getConnection()).thenReturn(connection);
    }

    @Test
    void should_bindRepeatedValuesInOrder_when_queryIncludesQuotedAndUnquotedBindings() throws SQLException {
        // Given
        String template = "SELECT '{{ name }}', {{amount}}, {{name}}";
        action.setBody(template);
        execution.setParams(List.of(
                new Param("amount", "12", ClientDataType.NUMBER, null, null),
                new Param("name", "O'Brien", ClientDataType.STRING, null, null)));
        when(connection.prepareStatement("SELECT ?, ?, ?")).thenReturn(prepared);
        when(prepared.execute()).thenReturn(true);
        when(prepared.getResultSet()).thenReturn(rows);
        when(rows.getMetaData()).thenReturn(metadata);

        // When
        var result = executor.executeParameterized(pool, execution, datasource, action);

        // Then
        StepVerifier.create(result)
                .assertNext(response -> {
                    assertThat(response.getIsExecutionSuccess()).isTrue();
                    assertThat(response.getRequest().getQuery()).isEqualTo("SELECT ?, ?, ?");
                })
                .verifyComplete();
        assertThat(action.getBody()).isEqualTo(template);
        verify(prepared).setString(1, "O'Brien");
        verify(prepared).setInt(2, 12);
        verify(prepared).setString(3, "O'Brien");
        verify(prepared).execute();
        verify(connection, never()).createStatement();
        verify(prepared).close();
    }

    @Test
    void should_bindEachCompleteLiteralOnce_when_queryCombinesTextWithValues() throws SQLException {
        // Given
        action.setBody("SELECT 'By {{name}} ({{id}})', 'ref {{notes}}' WHERE title LIKE '%{{name}}%' AND id = {{id}}");
        execution.setParams(List.of(
                new Param("name", "O'Brien", ClientDataType.STRING, null, null),
                new Param("notes", "null", ClientDataType.NULL, null, null),
                new Param("id", "17", ClientDataType.NUMBER, null, null)));
        when(connection.prepareStatement("SELECT ?, ? WHERE title LIKE ? AND id = ?"))
                .thenReturn(prepared);
        when(prepared.execute()).thenReturn(true);
        when(prepared.getResultSet()).thenReturn(rows);
        when(rows.getMetaData()).thenReturn(metadata);

        // When
        var result = executor.executeParameterized(pool, execution, datasource, action);

        // Then
        StepVerifier.create(result)
                .assertNext(
                        response -> assertThat(response.getIsExecutionSuccess()).isTrue())
                .verifyComplete();
        verify(prepared).setString(1, "By O'Brien (17)");
        verify(prepared).setNull(2, Types.NULL);
        verify(prepared).setString(3, "%O'Brien%");
        verify(prepared).setInt(4, 17);
        verify(prepared).execute();
    }

    @Test
    void should_useTemplateSubstitution_when_preparedStatementsAreExplicitlyDisabled() throws SQLException {
        // Given
        action.setPluginSpecifiedTemplates(List.of(new Property("prepared", false)));
        action.setBody("SELECT * FROM {{table}}");
        execution.setParams(List.of(new Param("table", "products")));
        when(connection.createStatement()).thenReturn(statement);

        // When
        var result = executor.executeParameterized(pool, execution, datasource, action);

        // Then
        StepVerifier.create(result)
                .assertNext(
                        response -> assertThat(response.getIsExecutionSuccess()).isTrue())
                .verifyComplete();
        verify(statement).execute("SELECT * FROM products");
        verify(statement).close();
    }

    @Test
    void should_reportAffectedRows_when_writingTypedParameters() throws SQLException {
        // Given
        action.setBody("INSERT INTO products VALUES ({{price}}, {{active}}, {{notes}})");
        execution.setParams(List.of(
                new Param("price", "42.10", ClientDataType.NUMBER, null, null),
                new Param("active", "true", ClientDataType.BOOLEAN, null, null),
                new Param("notes", "null", ClientDataType.NULL, null, null)));
        when(connection.prepareStatement("INSERT INTO products VALUES (?, ?, ?)"))
                .thenReturn(prepared);
        when(prepared.getUpdateCount()).thenReturn(1);

        // When
        var result = executor.executeParameterized(pool, execution, datasource, action);

        // Then
        StepVerifier.create(result)
                .assertNext(
                        response -> assertThat(response.getBody().toString()).isEqualTo("[{\"affectedRows\":1}]"))
                .verifyComplete();
        verify(prepared).setBigDecimal(1, new BigDecimal("42.10"));
        verify(prepared).setBoolean(2, true);
        verify(prepared).setNull(3, Types.NULL);
        verify(prepared).close();
        verify(connection).close();
    }

    @Test
    void should_closeResourcesWithoutExecuting_when_driverRejectsBinding() throws SQLException {
        // Given
        action.setBody("SELECT {{value}}");
        execution.setParams(List.of(new Param("value", "text")));
        when(connection.prepareStatement("SELECT ?")).thenReturn(prepared);
        Mockito.doThrow(new SQLException("Invalid parameter")).when(prepared).setString(1, "text");

        // When
        var result = executor.executeParameterized(pool, execution, datasource, action);

        // Then
        StepVerifier.create(result)
                .assertNext(
                        response -> assertThat(response.getIsExecutionSuccess()).isFalse())
                .verifyComplete();
        verify(prepared, never()).execute();
        verify(connection, never()).createStatement();
        verify(prepared).close();
        verify(connection).close();
    }
}
