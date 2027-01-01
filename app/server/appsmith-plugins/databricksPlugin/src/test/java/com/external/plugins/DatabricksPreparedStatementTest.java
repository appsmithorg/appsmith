package com.external.plugins;

import com.appsmith.external.datatypes.ClientDataType;
import com.appsmith.external.dtos.ExecuteActionDTO;
import com.appsmith.external.models.ActionConfiguration;
import com.appsmith.external.models.DatasourceConfiguration;
import com.appsmith.external.models.Param;
import com.appsmith.external.models.Property;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import reactor.test.StepVerifier;

import java.sql.Connection;
import java.sql.Driver;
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
class DatabricksPreparedStatementTest {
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
    Driver driver;

    @InjectMocks
    DatabricksPlugin.DatabricksPluginExecutor executor;

    private final ExecuteActionDTO execution = new ExecuteActionDTO();
    private final ActionConfiguration action = new ActionConfiguration();
    private final DatasourceConfiguration datasource = new DatasourceConfiguration();

    @BeforeEach
    void connect() throws SQLException {
        when(connection.isValid(5)).thenReturn(true);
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
        var result = executor.executeParameterized(connection, execution, datasource, action);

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
    void should_useTemplateSubstitution_when_preparedStatementsAreExplicitlyDisabled() throws SQLException {
        // Given
        action.setPluginSpecifiedTemplates(List.of(new Property("prepared", false)));
        action.setBody("SELECT * FROM {{table}}");
        execution.setParams(List.of(new Param("table", "products")));
        when(connection.createStatement()).thenReturn(statement);

        // When
        var result = executor.executeParameterized(connection, execution, datasource, action);

        // Then
        StepVerifier.create(result)
                .assertNext(
                        response -> assertThat(response.getIsExecutionSuccess()).isTrue())
                .verifyComplete();
        verify(statement).execute("SELECT * FROM products");
        verify(statement).close();
    }

    @Test
    void should_keepSuccessResponse_when_statementUpdatesRows() throws SQLException {
        // Given
        action.setBody("UPDATE products SET title = {{title}}");
        execution.setParams(List.of(new Param("title", "New")));
        when(connection.prepareStatement("UPDATE products SET title = ?")).thenReturn(prepared);

        // When
        var result = executor.executeParameterized(connection, execution, datasource, action);

        // Then
        StepVerifier.create(result)
                .assertNext(
                        response -> assertThat(response.getBody().toString()).isEqualTo("{\"success\":true}"))
                .verifyComplete();
        verify(prepared).setString(1, "New");
        verify(prepared).execute();
        verify(prepared).close();
        verify(connection, never()).close();
    }

    @Test
    void should_keepPlainStatements_when_runningStaticSql() throws SQLException {
        // Given
        action.setBody("SELECT 1");
        when(connection.createStatement()).thenReturn(statement);

        // When
        var result = executor.executeParameterized(connection, execution, datasource, action);

        // Then
        StepVerifier.create(result)
                .assertNext(
                        response -> assertThat(response.getIsExecutionSuccess()).isTrue())
                .verifyComplete();
        verify(statement).execute("SELECT 1");
        verify(statement).close();
    }
}
