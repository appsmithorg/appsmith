package com.appsmith.external.helpers;

import com.appsmith.external.datatypes.ClientDataType;
import com.appsmith.external.dtos.ExecuteActionDTO;
import com.appsmith.external.exceptions.pluginExceptions.AppsmithPluginException;
import com.appsmith.external.models.ActionConfiguration;
import com.appsmith.external.models.Param;
import com.appsmith.external.models.Property;
import com.appsmith.external.models.RequestParamDTO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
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
