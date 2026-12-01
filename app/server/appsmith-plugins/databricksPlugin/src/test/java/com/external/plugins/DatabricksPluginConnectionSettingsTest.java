package com.external.plugins;

import com.appsmith.external.exceptions.pluginExceptions.AppsmithPluginException;
import com.appsmith.external.models.BearerTokenAuth;
import com.appsmith.external.models.DatasourceConfiguration;
import com.appsmith.external.models.Endpoint;
import com.appsmith.external.models.Property;
import com.databricks.client.hivecommon.core.CoreUtils;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.sql.Connection;
import java.sql.Driver;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Connection settings that the Databricks plugin passes to the JDBC driver.
 *
 * <p>The tests inject a mocked {@link Driver}, so no test opens a network connection. They read URLs with the
 * driver's own parser, {@code CoreUtils.parseSubName}, to check that the plugin reads setting names the way the
 * driver does.
 */
class DatabricksPluginConnectionSettingsTest {

    private static final String ADVISORY = "GHSA-32hm-fxwx-hjhr";

    private static final String LOCAL_STAGING_SETTING = "StagingAllowedLocalPaths";

    private static final String LOCAL_STAGING_SETTING_MESSAGE =
            "The JDBC URL cannot set StagingAllowedLocalPaths. Remove it from the URL.";

    private static final String UNREADABLE_JDBC_URL_MESSAGE =
            "The JDBC URL could not be read. Check that it follows the Databricks JDBC URL format.";

    private static final String UNREADABLE_JDBC_URL = "jdbc:databricks://";

    private static final String INVALID_HOST_MESSAGE =
            "Host cannot contain semicolons, equals signs, or control characters.";

    private static final String JDBC_URL_SCHEME = "jdbc:databricks:";

    private static final String BASE_URL = "jdbc:databricks://example.cloud.databricks.com:443/default";

    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    private final Driver driver = mock(Driver.class);

    private final DatabricksPlugin.DatabricksPluginExecutor pluginExecutor =
            new DatabricksPlugin.DatabricksPluginExecutor(driver);

    @ParameterizedTest
    @MethodSource("jdbcUrlsThatSetLocalStagingPaths")
    @DisplayName(ADVISORY + ": a JDBC URL that sets local staging paths never reaches the driver")
    void should_refuseConnection_when_jdbcUrlSetsLocalStagingPaths(String jdbcUrl) throws SQLException {
        // Given
        assertThat(driverSettingNames(jdbcUrl)).anyMatch(LOCAL_STAGING_SETTING::equalsIgnoreCase);
        DatasourceConfiguration datasourceConfiguration = jdbcUrlConfiguration(jdbcUrl);

        // When
        Mono<Connection> connection = pluginExecutor.datasourceCreate(datasourceConfiguration);

        // Then
        StepVerifier.create(connection)
                .expectErrorSatisfies(error -> assertThat(error)
                        .isInstanceOf(AppsmithPluginException.class)
                        .hasMessage(LOCAL_STAGING_SETTING_MESSAGE))
                .verify(TIMEOUT);
        verify(driver, never()).connect(anyString(), any(Properties.class));
    }

    @ParameterizedTest
    @MethodSource("jdbcUrlsThatSetLocalStagingPaths")
    @DisplayName(ADVISORY + ": validation reports a JDBC URL that sets local staging paths")
    void should_reportLocalStagingSetting_when_validatingJdbcUrlDatasource(String jdbcUrl) {
        // Given
        DatasourceConfiguration datasourceConfiguration = jdbcUrlConfiguration(jdbcUrl);

        // When
        Set<String> invalids = pluginExecutor.validateDatasource(datasourceConfiguration);

        // Then
        assertThat(invalids).contains(LOCAL_STAGING_SETTING_MESSAGE);
    }

    @ParameterizedTest
    @MethodSource("hostsWithConnectionStringCharacters")
    @DisplayName(ADVISORY + ": a form host with connection-string characters never reaches the driver")
    void should_refuseConnection_when_formHostContainsConnectionStringCharacters(String host) throws SQLException {
        // Given
        DatasourceConfiguration datasourceConfiguration = formConfiguration(host);

        // When
        Mono<Connection> connection = pluginExecutor.datasourceCreate(datasourceConfiguration);

        // Then
        StepVerifier.create(connection)
                .expectErrorSatisfies(error -> assertThat(error)
                        .isInstanceOf(AppsmithPluginException.class)
                        .hasMessage(INVALID_HOST_MESSAGE))
                .verify(TIMEOUT);
        verify(driver, never()).connect(anyString(), any(Properties.class));
    }

    @ParameterizedTest
    @MethodSource("hostsWithConnectionStringCharacters")
    @DisplayName(ADVISORY + ": validation reports a form host with connection-string characters")
    void should_reportInvalidHost_when_validatingFormDatasource(String host) {
        // Given
        DatasourceConfiguration datasourceConfiguration = formConfiguration(host);

        // When
        Set<String> invalids = pluginExecutor.validateDatasource(datasourceConfiguration);

        // Then
        assertThat(invalids).contains(INVALID_HOST_MESSAGE);
    }

    @Test
    @DisplayName(ADVISORY + ": a JDBC URL that the driver cannot read never reaches the driver")
    void should_refuseConnection_when_driverCannotReadJdbcUrl() throws SQLException {
        // Given
        Properties settings = new Properties();
        assertThat(CoreUtils.parseSubName(UNREADABLE_JDBC_URL.substring(JDBC_URL_SCHEME.length()), settings))
                .isFalse();
        DatasourceConfiguration datasourceConfiguration = jdbcUrlConfiguration(UNREADABLE_JDBC_URL);

        // When
        Mono<Connection> connection = pluginExecutor.datasourceCreate(datasourceConfiguration);

        // Then
        StepVerifier.create(connection)
                .expectErrorSatisfies(error -> assertThat(error)
                        .isInstanceOf(AppsmithPluginException.class)
                        .hasMessage(UNREADABLE_JDBC_URL_MESSAGE))
                .verify(TIMEOUT);
        verify(driver, never()).connect(anyString(), any(Properties.class));
    }

    @Test
    @DisplayName(ADVISORY + ": validation reports a JDBC URL that the driver cannot read")
    void should_reportUnreadableUrl_when_validatingJdbcUrl() {
        // Given
        DatasourceConfiguration datasourceConfiguration = jdbcUrlConfiguration(UNREADABLE_JDBC_URL);

        // When
        Set<String> invalids = pluginExecutor.validateDatasource(datasourceConfiguration);

        // Then
        assertThat(invalids).contains(UNREADABLE_JDBC_URL_MESSAGE);
    }

    @ParameterizedTest
    @MethodSource("partialConfigurations")
    @DisplayName(ADVISORY + ": validation of a partly filled datasource reports nothing and does not fail")
    void should_reportNoInvalids_when_configurationIsPartial(DatasourceConfiguration datasourceConfiguration) {
        // When
        Set<String> invalids = pluginExecutor.validateDatasource(datasourceConfiguration);

        // Then
        assertThat(invalids).isEmpty();
    }

    @Test
    @DisplayName(ADVISORY + ": a JDBC URL with supported settings reaches the driver unchanged")
    void should_connectWithUnchangedUrl_when_jdbcUrlUsesSupportedSettings() throws SQLException {
        // Given
        String jdbcUrl = BASE_URL + ";transportMode=http;ssl=1;httpPath=/sql/1.0/warehouses/abc123;AuthMech=3";
        assertThat(driverSettingNames(jdbcUrl)).noneMatch(LOCAL_STAGING_SETTING::equalsIgnoreCase);
        DatasourceConfiguration datasourceConfiguration = jdbcUrlConfiguration(jdbcUrl);
        Connection expectedConnection = mock(Connection.class);
        when(driver.connect(eq(jdbcUrl), any(Properties.class))).thenReturn(expectedConnection);

        // When
        Set<String> invalids = pluginExecutor.validateDatasource(datasourceConfiguration);
        Mono<Connection> connection = pluginExecutor.datasourceCreate(datasourceConfiguration);

        // Then
        assertThat(invalids).isEmpty();
        StepVerifier.create(connection).expectNext(expectedConnection).verifyComplete();
    }

    @ParameterizedTest
    @ValueSource(strings = {"example.cloud.databricks.com", "10.0.0.5", "[2001:db8::1]"})
    @DisplayName(ADVISORY + ": a valid form host builds the expected connection URL")
    void should_buildFormUrl_when_hostIsValid(String host) throws SQLException {
        // Given
        DatasourceConfiguration datasourceConfiguration = formConfiguration(host);
        Connection expectedConnection = mock(Connection.class);
        when(expectedConnection.createStatement()).thenReturn(mock(Statement.class));
        String expectedUrl = "jdbc:databricks://" + host + ":443;";
        when(driver.connect(eq(expectedUrl), any(Properties.class))).thenReturn(expectedConnection);

        // When
        Set<String> invalids = pluginExecutor.validateDatasource(datasourceConfiguration);
        Mono<Connection> connection = pluginExecutor.datasourceCreate(datasourceConfiguration);

        // Then
        assertThat(invalids).isEmpty();
        StepVerifier.create(connection).expectNext(expectedConnection).verifyComplete();
    }

    static Stream<String> jdbcUrlsThatSetLocalStagingPaths() {
        return Stream.of(
                BASE_URL + ";StagingAllowedLocalPaths=/data",
                BASE_URL + ";stagingallowedlocalpaths=/data",
                BASE_URL + "; StagingAllowedLocalPaths =/data",
                BASE_URL + ";StagingAllowedLocalPaths=",
                BASE_URL + ";StagingAllowedLocalPaths=/data;transportMode=http",
                BASE_URL + ";transportMode=http;STAGINGALLOWEDLOCALPATHS=/data;ssl=1");
    }

    static Stream<String> hostsWithConnectionStringCharacters() {
        return Stream.of("example.com;x", "example.com=x", "example.com\nx", "example.com\u0007x");
    }

    static Stream<DatasourceConfiguration> partialConfigurations() {
        DatasourceConfiguration withoutProperties = new DatasourceConfiguration();

        DatasourceConfiguration withOnlyConfigurationType = new DatasourceConfiguration();
        withOnlyConfigurationType.setProperties(List.of(new Property("configurationType", "JDBC_URL_CONFIGURATION")));

        DatasourceConfiguration jdbcUrlModeWithoutUrl = jdbcUrlConfiguration(null);

        DatasourceConfiguration formModeWithoutEndpoints = formConfiguration("example.cloud.databricks.com");
        formModeWithoutEndpoints.setEndpoints(null);

        DatasourceConfiguration formModeWithoutHost = formConfiguration(null);

        return Stream.of(
                withoutProperties,
                withOnlyConfigurationType,
                jdbcUrlModeWithoutUrl,
                formModeWithoutEndpoints,
                formModeWithoutHost);
    }

    private static Set<String> driverSettingNames(String jdbcUrl) {
        Properties settings = new Properties();
        assertThat(CoreUtils.parseSubName(jdbcUrl.substring(JDBC_URL_SCHEME.length()), settings))
                .isTrue();
        return settings.stringPropertyNames();
    }

    private static DatasourceConfiguration jdbcUrlConfiguration(String jdbcUrl) {
        DatasourceConfiguration datasourceConfiguration = new DatasourceConfiguration();
        datasourceConfiguration.setAuthentication(new BearerTokenAuth("test-token"));
        datasourceConfiguration.setProperties(List.of(
                new Property("configurationType", "JDBC_URL_CONFIGURATION"),
                new Property("httpPath", null),
                new Property("catalog", null),
                new Property("schema", null),
                new Property("userAgent", null),
                new Property("jdbcUrl", jdbcUrl)));
        return datasourceConfiguration;
    }

    private static DatasourceConfiguration formConfiguration(String host) {
        DatasourceConfiguration datasourceConfiguration = new DatasourceConfiguration();
        datasourceConfiguration.setAuthentication(new BearerTokenAuth("test-token"));
        datasourceConfiguration.setEndpoints(List.of(new Endpoint(host, 443L)));
        datasourceConfiguration.setProperties(List.of(
                new Property("configurationType", "FORM_PROPERTIES_CONFIGURATION"),
                new Property("httpPath", "/sql/1.0/warehouses/abc123"),
                new Property("catalog", null),
                new Property("schema", null),
                new Property("userAgent", null),
                new Property("jdbcUrl", null)));
        return datasourceConfiguration;
    }
}
