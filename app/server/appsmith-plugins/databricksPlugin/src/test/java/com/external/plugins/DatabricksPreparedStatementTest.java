package com.external.plugins;

import com.appsmith.external.datatypes.ClientDataType;
import com.appsmith.external.dtos.ExecuteActionDTO;
import com.appsmith.external.models.ActionConfiguration;
import com.appsmith.external.models.DatasourceConfiguration;
import com.appsmith.external.models.Param;
import com.appsmith.external.models.Property;
import com.appsmith.external.models.RequestParamDTO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import reactor.test.StepVerifier;

import java.sql.Connection;
import java.sql.Date;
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
    void should_bindDoubleQuotedValues_when_queryUsesDatabricksStrings() throws SQLException {
        // Given
        action.setBody("SELECT \"{{name}}\", \"hello '{{name}}'\", `column`");
        execution.setParams(List.of(new Param("name", "O'Brien", ClientDataType.STRING, null, null)));
        when(connection.prepareStatement("SELECT ?, ?, `column`")).thenReturn(prepared);

        // When
        var result = executor.executeParameterized(connection, execution, datasource, action);

        // Then
        StepVerifier.create(result).expectNextCount(1).verifyComplete();
        verify(prepared).setString(1, "O'Brien");
        verify(prepared).setString(2, "hello 'O'Brien'");
    }

    @ParameterizedTest
    @ValueSource(strings = {"r", "R"})
    void should_preserveBackslashes_when_bindingRawStrings(String prefix) throws SQLException {
        // Given
        action.setBody("SELECT " + prefix + "'{{name}}', " + prefix + "\"\\n{{name}}\\\", r'fixed\\', {{name}}");
        execution.setParams(List.of(new Param("name", "alpha", ClientDataType.STRING, null, null)));
        when(connection.prepareStatement("SELECT ?, ?, r'fixed\\', ?")).thenReturn(prepared);

        // When
        var result = executor.executeParameterized(connection, execution, datasource, action);

        // Then
        StepVerifier.create(result).expectNextCount(1).verifyComplete();
        verify(prepared).setString(1, "alpha");
        verify(prepared).setString(2, "\\nalpha\\");
        verify(prepared).setString(3, "alpha");
    }

    @Test
    void should_castDateAndTimestampParameters_when_bindingTypedLiterals() throws SQLException {
        // Given
        action.setBody("SELECT DATE '{{day}}', timestamp\n'{{day}} 12:00:00', DATE '2000-01-01', {{day}}");
        execution.setParams(List.of(new Param("day", "2026-01-02", ClientDataType.STRING, null, null)));
        when(connection.prepareStatement("SELECT CAST(? AS DATE), CAST(? AS TIMESTAMP), DATE '2000-01-01', ?"))
                .thenReturn(prepared);

        // When
        var result = executor.executeParameterized(connection, execution, datasource, action);

        // Then
        StepVerifier.create(result)
                .assertNext(response -> {
                    RequestParamDTO body =
                            (RequestParamDTO) ((List<?>) response.getRequest().getRequestParams()).get(0);
                    assertThat(body.getValue())
                            .isEqualTo("SELECT CAST($1 AS DATE), CAST($2 AS TIMESTAMP), DATE '2000-01-01', $3");
                })
                .verifyComplete();
        verify(prepared).setDate(1, Date.valueOf("2026-01-02"));
        verify(prepared).setString(2, "2026-01-02 12:00:00");
        verify(prepared).setDate(3, Date.valueOf("2026-01-02"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"'a''{{x}}'", "'{{a}}''{{x}}'", "r'a''{{x}}'", "\"a\"\"{{x}}\"", "'{{a}}''{{x}}'''"})
    void should_bindOneConcatenatedValue_when_databricksLiteralsAreAdjacent(String literal) throws SQLException {
        // Given
        action.setBody("SELECT " + literal + ", 'fixed''text', {{x}}");
        execution.setParams(List.of(new Param("a", "a"), new Param("x", "X")));
        when(connection.prepareStatement("SELECT ?, 'fixed''text', ?")).thenReturn(prepared);

        // When
        var result = executor.executeParameterized(connection, execution, datasource, action);

        // Then
        StepVerifier.create(result).expectNextCount(1).verifyComplete();
        verify(prepared).setString(1, "aX");
        verify(prepared).setString(2, "X");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "'pre{{x}}' 'post'",
                "'pre' '{{x}}' 'post'",
                "'{{prefix}}' '{{x}}post'",
                "'pre' \n\t\"{{x}}\"    r'post'",
                "R'pre' '{{x}}'\"post\"",
                "'pre' /* gap */ '{{x}}' -- gap\n'post'",
                "'pre' '' '{{x}}post'"
            })
    void should_bindOneValue_when_stringSegmentsAreSeparatedByWhitespace(String literal) throws SQLException {
        // Given
        action.setBody("SELECT " + literal + " AS title, 'fixed' 'text', {{x}}");
        execution.setParams(List.of(new Param("x", "X"), new Param("prefix", "pre")));
        when(connection.prepareStatement("SELECT ? AS title, 'fixed' 'text', ?"))
                .thenReturn(prepared);

        // When
        var result = executor.executeParameterized(connection, execution, datasource, action);

        // Then
        StepVerifier.create(result)
                .assertNext(response -> {
                    RequestParamDTO body =
                            (RequestParamDTO) ((List<?>) response.getRequest().getRequestParams()).get(0);
                    assertThat(body.getValue()).isEqualTo("SELECT $1 AS title, 'fixed' 'text', $2");
                })
                .verifyComplete();
        verify(prepared).setString(1, "preXpost");
        verify(prepared).setString(2, "X");
    }

    @Test
    void should_ignoreNestedComments_when_lookingForMoreDatabricksStrings() throws SQLException {
        // Given
        String comment = "/* outer /* inner */ 'ignored' */";
        action.setBody("SELECT '{{x}}' " + comment + ", 'pre' " + comment + " '{{x}}', {{x}}");
        execution.setParams(List.of(new Param("x", "X")));
        when(connection.prepareStatement("SELECT ? " + comment + ", ?, ?")).thenReturn(prepared);

        // When
        var result = executor.executeParameterized(connection, execution, datasource, action);

        // Then
        StepVerifier.create(result).expectNextCount(1).verifyComplete();
        verify(prepared).setString(1, "X");
        verify(prepared).setString(2, "preX");
        verify(prepared).setString(3, "X");
    }

    @Test
    void should_skipQuotedTextAndBindings_when_insideNestedDatabricksComments() throws SQLException {
        // Given
        String comment = "/* one /* two /* three */ */ don't bind {{missing}} */";
        action.setBody("SELECT " + comment + " {{x}}");
        execution.setParams(List.of(new Param("x", "X")));
        when(connection.prepareStatement("SELECT " + comment + " ?")).thenReturn(prepared);

        // When
        var result = executor.executeParameterized(connection, execution, datasource, action);

        // Then
        StepVerifier.create(result).expectNextCount(1).verifyComplete();
        verify(prepared).setString(1, "X");
    }

    @Test
    void should_keepRawText_when_valueLooksLikeADate() throws SQLException {
        // Given
        action.setBody("SELECT r'{{day}}', -- DATE\n'{{day}}'");
        execution.setParams(List.of(new Param("day", "2026-01-02", ClientDataType.STRING, null, null)));
        when(connection.prepareStatement("SELECT ?, -- DATE\n?")).thenReturn(prepared);

        // When
        var result = executor.executeParameterized(connection, execution, datasource, action);

        // Then
        StepVerifier.create(result).expectNextCount(1).verifyComplete();
        verify(prepared).setString(1, "2026-01-02");
        verify(prepared).setDate(2, Date.valueOf("2026-01-02"));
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
