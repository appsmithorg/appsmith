package com.appsmith.external.helpers;

import com.appsmith.external.datatypes.ClientDataType;
import com.appsmith.external.dtos.ExecuteActionDTO;
import com.appsmith.external.exceptions.pluginExceptions.AppsmithPluginException;
import com.appsmith.external.models.ActionConfiguration;
import com.appsmith.external.models.Param;
import com.appsmith.external.models.Property;
import com.appsmith.external.models.PsParameterDTO;
import com.appsmith.external.models.RequestParamDTO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JdbcQueryTest {
    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"true", "unrecognized", "0"})
    void should_keepPreparedStatementsEnabled_when_settingIsNotExplicitlyFalse(String value) {
        // Given
        ActionConfiguration action = new ActionConfiguration();
        action.setPluginSpecifiedTemplates(List.of(new Property("prepared", value)));

        // When
        boolean disabled = JdbcQuery.isPreparedStatementDisabled(action);

        // Then
        assertThat(disabled).isFalse();
    }

    @Test
    void should_usePreparedStatements_when_settingsAreIncomplete() {
        // Given
        ActionConfiguration action = new ActionConfiguration();

        // When
        action.setPluginSpecifiedTemplates(Collections.singletonList(null));

        // Then
        assertThat(JdbcQuery.isPreparedStatementDisabled(action)).isFalse();
    }

    @Test
    void should_preserveLiteralQuestionMarks_when_numberingRepeatedParameters() {
        // Given
        ExecuteActionDTO execution = new ExecuteActionDTO();
        execution.setParams(List.of(new Param("name", "O'Brien")));

        // When
        JdbcQuery query = JdbcQuery.prepare("SELECT '?', '{{ name }}', {{name}}", execution);

        // Then
        assertThat(query.sql()).isEqualTo("SELECT '?', ?, ?");
        RequestParamDTO body = (RequestParamDTO) ((List<?>) query.request().getRequestParams()).get(0);
        assertThat(body.getValue()).isEqualTo("SELECT '?', $1, $2");
        assertThat(body.getSubstitutedParams()).containsOnlyKeys("$1", "$2");
    }

    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            quoteCharacter = '"',
            value = {
                "prefix {{name}} | prefix O'Brien",
                "%{{name}}% | %O'Brien%",
                "{{name}} suffix | O'Brien suffix",
                "{{name}} and {{name}} | O'Brien and O'Brien",
                "It''s {{name}}! | It's O'Brien!",
                "''{{name}}'' | 'O'Brien'"
            })
    void should_bindOneString_when_aLiteralContainsTextAndBindings(String literal, String expected) {
        // Given
        ExecuteActionDTO execution = new ExecuteActionDTO();
        execution.setParams(
                List.of(new Param("name", "O'Brien"), new Param("id", "5", ClientDataType.NUMBER, null, null)));

        // When
        JdbcQuery query =
                JdbcQuery.prepare("SELECT '?', {{id}} WHERE title LIKE '" + literal + "' AND id = {{id}}", execution);

        // Then
        assertThat(query.sql()).isEqualTo("SELECT '?', ? WHERE title LIKE ? AND id = ?");
        RequestParamDTO body = (RequestParamDTO) ((List<?>) query.request().getRequestParams()).get(0);
        assertThat(body.getValue()).isEqualTo("SELECT '?', $1 WHERE title LIKE $2 AND id = $3");
        assertThat(body.getSubstitutedParams()).containsOnlyKeys("$1", "$2", "$3");
        PsParameterDTO value = (PsParameterDTO) body.getSubstitutedParams().get("$2");
        assertThat(value.getType()).isEqualTo("STRING");
        assertThat(value.getValue()).isEqualTo(expected);
    }

    @ParameterizedTest
    @ValueSource(strings = {"\r", "\n", "\r\n"})
    void should_bindAfterLineComment_when_lineEndingVaries(String ending) {
        // Given
        ExecuteActionDTO execution = new ExecuteActionDTO();
        execution.setParams(List.of(new Param("id", "17")));
        String prefix = "-- comment" + ending + "SELECT ";

        // When
        JdbcQuery query = JdbcQuery.prepare(prefix + "{{id}}", execution);

        // Then
        assertThat(query.sql()).isEqualTo(prefix + "?");
    }

    @ParameterizedTest
    @ValueSource(strings = {"amount$$usd", "amount$tag$usd", "x2$$", "x_$$"})
    void should_preserveDollarSigns_when_theyArePartOfAnIdentifier(String alias) {
        // Given
        ExecuteActionDTO execution = new ExecuteActionDTO();
        execution.setParams(List.of(new Param("id", "17")));
        String prefix = "SELECT 1 AS " + alias + ", ";

        // When
        JdbcQuery query = JdbcQuery.prepare(prefix + "{{id}}", execution);

        // Then
        assertThat(query.sql()).isEqualTo(prefix + "?");
    }

    @ParameterizedTest
    @ValueSource(strings = {"$$", "$body$", "$tag_2$", "$_tag$"})
    void should_skipApostrophesUntilMatchingDelimiter_when_sqlIncludesADollarQuotedBody(String delimiter) {
        // Given
        ExecuteActionDTO execution = new ExecuteActionDTO();
        execution.setParams(List.of(new Param("id", "17")));
        String prefix = "SELECT " + delimiter + "$other$ O'Brien" + delimiter + ", ";

        // When
        JdbcQuery query = JdbcQuery.prepare(prefix + "{{id}}", execution);

        // Then
        assertThat(query.sql()).isEqualTo(prefix + "?");
    }

    @Test
    void should_rejectBindingsInsideTaggedDollarQuotes_when_preparingQuery() {
        // Given
        ExecuteActionDTO execution = new ExecuteActionDTO();
        execution.setParams(List.of(new Param("id", "17")));

        // When
        var error = org.assertj.core.api.Assertions.catchThrowable(
                () -> JdbcQuery.prepare("SELECT $tag$prefix {{id}}$tag$", execution));

        // Then
        assertThat(error)
                .isInstanceOf(AppsmithPluginException.class)
                .hasMessage("Use a value binding outside quoted identifiers and dollar-quoted text.");
    }

    @Test
    void should_keepSeparateLiterals_when_usingStandardDialect() {
        // Given
        ExecuteActionDTO execution = new ExecuteActionDTO();
        execution.setParams(List.of(new Param("name", "Alice")));

        // When
        JdbcQuery query = JdbcQuery.prepare("SELECT '{{name}}' 'post', 'pre' '{{name}}'", execution);

        // Then
        assertThat(query.sql()).isEqualTo("SELECT ? 'post', 'pre' ?");
    }

    @Test
    void should_ignoreQuotesInCommentsAndExpressions_when_findingLiteralBoundaries() {
        // Given
        ExecuteActionDTO execution = new ExecuteActionDTO();
        execution.setParams(List.of(new Param("item['name']", "pear")));
        String prefix = "SELECT /* it's */ \"it's\" -- don't count this quote\nFROM items WHERE name LIKE ";

        // When
        JdbcQuery query = JdbcQuery.prepare(prefix + "'%{{item['name']}}%'", execution);

        // Then
        assertThat(query.sql()).isEqualTo(prefix + "?");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "SELECT 'prefix {{name}}",
                "SELECT 'path\\to\\{{name}}'",
                "SELECT \"{{name}}\"",
                "SELECT $$prefix {{name}}$$"
            })
    void should_reportConfigurationError_when_literalCannotBeBound(String template) {
        // Given
        ExecuteActionDTO execution = new ExecuteActionDTO();
        execution.setParams(List.of(new Param("name", "sample")));

        // When
        var error = org.assertj.core.api.Assertions.catchThrowable(() -> JdbcQuery.prepare(template, execution));

        // Then
        assertThat(error)
                .isInstanceOf(AppsmithPluginException.class)
                .hasMessageMatching(
                        "Close the SQL string literal.*|Move backslash escapes.*|Use a value binding outside.*");
    }

    @Test
    void should_rejectMissingValues_when_executionHasNoParams() {
        // Given
        ExecuteActionDTO execution = new ExecuteActionDTO();

        // When
        // Then
        assertThatThrownBy(() -> JdbcQuery.prepare("SELECT {{name}}", execution))
                .isInstanceOf(AppsmithPluginException.class)
                .hasMessageContaining("Did not receive any information for the binding name");
    }

    @Test
    void should_rejectArrayValues_when_aSingleParameterIsExpected() {
        // Given
        ExecuteActionDTO execution = new ExecuteActionDTO();
        execution.setParams(List.of(new Param("ids", "[1,2]", ClientDataType.ARRAY, null, null)));

        // When
        // Then
        assertThatThrownBy(() -> JdbcQuery.prepare("SELECT {{ids}}", execution))
                .isInstanceOf(AppsmithPluginException.class)
                .hasMessageContaining("Array bindings are not supported");
    }
}
