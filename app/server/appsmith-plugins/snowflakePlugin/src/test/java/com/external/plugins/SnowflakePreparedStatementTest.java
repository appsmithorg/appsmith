package com.external.plugins;

import com.appsmith.external.datatypes.ClientDataType;
import com.appsmith.external.dtos.ExecuteActionDTO;
import com.appsmith.external.exceptions.pluginExceptions.StaleConnectionException;
import com.appsmith.external.models.ActionConfiguration;
import com.appsmith.external.models.DatasourceConfiguration;
import com.appsmith.external.models.Param;
import com.appsmith.external.models.Property;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import net.snowflake.client.jdbc.SnowflakeReauthenticationRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import reactor.test.StepVerifier;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SnowflakePreparedStatementTest {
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

    @InjectMocks
    SnowflakePlugin.SnowflakePluginExecutor executor;

    private final ExecuteActionDTO execution = new ExecuteActionDTO();
    private final ActionConfiguration action = new ActionConfiguration();
    private final DatasourceConfiguration datasource = new DatasourceConfiguration();

    @BeforeEach
    void connect() throws SQLException {
        when(pool.isRunning()).thenReturn(true);
        when(pool.getHikariPoolMXBean()).thenReturn(stats);
        when(pool.getConnection()).thenReturn(connection);
        when(connection.isValid(30)).thenReturn(true);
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
        when(prepared.executeQuery()).thenReturn(rows);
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
        verify(prepared).executeQuery();
        verify(rows).close();
        verify(connection).close();
        verify(connection, never()).createStatement();
        verify(prepared).close();
    }

    @Test
    void should_useTemplateSubstitution_when_preparedStatementsAreExplicitlyDisabled() throws SQLException {
        // Given
        action.setPluginSpecifiedTemplates(List.of(new Property("prepared", false)));
        action.setBody("SELECT * FROM {{table}}");
        execution.setParams(List.of(new Param("table", "products")));
        when(connection.createStatement()).thenReturn(statement);
        when(statement.executeQuery("SELECT * FROM products")).thenReturn(rows);
        when(rows.getMetaData()).thenReturn(metadata);

        // When
        var result = executor.executeParameterized(pool, execution, datasource, action);

        // Then
        StepVerifier.create(result)
                .assertNext(
                        response -> assertThat(response.getIsExecutionSuccess()).isTrue())
                .verifyComplete();
        verify(statement).executeQuery("SELECT * FROM products");
        verify(statement).close();
    }

    @Test
    void should_returnStaleConnectionAndReleaseResources_when_preparedQueryRequiresReauthentication()
            throws SQLException {
        // Given
        action.setBody("SELECT {{item}}");
        execution.setParams(List.of(new Param("item", "first")));
        when(connection.prepareStatement("SELECT ?")).thenReturn(prepared);
        var expired = new SnowflakeReauthenticationRequest("1", "Authentication token expired", "", 0);
        when(prepared.executeQuery()).thenThrow(expired);

        // When
        var result = executor.executeParameterized(pool, execution, datasource, action);

        // Then
        StepVerifier.create(result)
                .expectErrorSatisfies(error -> assertThat(error)
                        .isInstanceOf(StaleConnectionException.class)
                        .hasMessage(expired.getMessage()))
                .verify();
        verify(prepared).close();
        verify(connection).close();
        verify(connection, never()).createStatement();
    }
}
