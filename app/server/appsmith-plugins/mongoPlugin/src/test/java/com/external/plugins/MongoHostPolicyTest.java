package com.external.plugins;

import com.appsmith.util.RestrictedHostFilter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

class MongoHostPolicyTest {

    @AfterEach
    void restoreSwitches() {
        MongoHostPolicy.resetDisabledForTesting();
        RestrictedHostFilter.resetSsrfFilterDisabledForTesting();
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_useDocumentedVariableName_when_readingMongoSwitch() {
        // When / Then
        assertThat(MongoHostPolicy.DISABLE_ENV_VAR).isEqualTo("APPSMITH_DISABLE_MONGODB_SSRF_FILTER");
    }

    @ParameterizedTest
    @ValueSource(strings = {"true", "TRUE", "True"})
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_turnSwitchOn_when_valueIsTrueInAnyCase(String value) {
        // When / Then
        assertThat(MongoHostPolicy.isSwitchOn(value)).isTrue();
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"false", "1", "yes", " true"})
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_leaveSwitchOff_when_valueIsNotTrue(String value) {
        // When / Then
        assertThat(MongoHostPolicy.isSwitchOn(value)).isFalse();
    }

    @ParameterizedTest(name = "all plugins off={0}, Mongo off={1} -> enforced={2}")
    @CsvSource({"false, false, true", "true, false, false", "false, true, false", "true, true, false"})
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_enforcePolicy_when_neitherSwitchIsOn(boolean allPluginsOff, boolean mongoOff, boolean expected) {
        // Given
        RestrictedHostFilter.setSsrfFilterDisabledForTesting(allPluginsOff);
        MongoHostPolicy.setDisabledForTesting(mongoOff);

        // When / Then
        assertThat(MongoHostPolicy.isEnforced()).isEqualTo(expected);
    }
}
