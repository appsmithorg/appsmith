package com.external.plugins;

import com.appsmith.external.exceptions.pluginExceptions.AppsmithPluginException;
import com.appsmith.external.models.AuthenticationDTO;
import com.appsmith.external.models.DBAuth;
import com.appsmith.external.models.DatasourceConfiguration;
import com.appsmith.external.models.KeyPairAuth;
import com.appsmith.external.models.Property;
import com.appsmith.external.models.UploadedFile;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import net.snowflake.client.jdbc.SnowflakeBasicDataSource;
import net.snowflake.client.jdbc.SnowflakeConnectString;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedConstruction;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.stream.Stream;

import static com.appsmith.external.constants.Authentication.DB_AUTH;
import static com.appsmith.external.constants.Authentication.SNOWFLAKE_KEY_PAIR_AUTH;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * Connection options that the Snowflake plugin passes to the JDBC driver.
 *
 * <p>The tests build the connection the way {@code PluginExecutor.datasourceCreate} does: the authentication hook,
 * then the plugin hook, then {@code createConnectionClient}. They call these on the test thread, because Mockito
 * construction mocks apply only to the thread that opens them. No test opens a network connection. With a mocked
 * {@code HikariConfig} or {@code SnowflakeBasicDataSource}, the pool fails to start after Hikari's fail-fast wait, so
 * these tests expect an error from connection creation.
 */
class SnowflakePluginConnectionOptionsTest {

    private static final String ADVISORY = "GHSA-32hm-fxwx-hjhr";

    private static final String INVALID_ACCOUNT_NAME_MESSAGE =
            "Account name can contain only letters, numbers, periods, hyphens, and underscores.";

    private static final String VALID_ACCOUNT_NAME = "myorg-myaccount";

    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    private final SnowflakePlugin.SnowflakePluginExecutor pluginExecutor =
            new SnowflakePlugin.SnowflakePluginExecutor();

    @Test
    @DisplayName(ADVISORY + ": database-user connections turn off driver file transfer")
    void should_disableDriverFileTransfer_when_databaseUserConnectionIsCreated() {
        // Given
        DatasourceConfiguration datasourceConfiguration = databaseUserConfiguration(VALID_ACCOUNT_NAME);

        try (MockedConstruction<HikariConfig> hikariConfigs = mockConstruction(HikariConfig.class)) {
            // When
            StepVerifier.create(createConnection(datasourceConfiguration))
                    .expectError()
                    .verify(TIMEOUT);

            // Then
            Properties driverProperties = capturedDriverProperties(onlyConstructed(hikariConfigs));
            assertThat(driverProperties.getProperty("enablePutGet")).isEqualTo("false");
        }
    }

    @Test
    @DisplayName(ADVISORY + ": the driver resolves file transfer as off even when the URL turns it on")
    void should_keepDriverFileTransferDisabled_when_connectionUrlAlsoSetsIt() {
        // Given
        DatasourceConfiguration datasourceConfiguration = databaseUserConfiguration(VALID_ACCOUNT_NAME);

        try (MockedConstruction<HikariConfig> hikariConfigs = mockConstruction(HikariConfig.class)) {
            StepVerifier.create(createConnection(datasourceConfiguration))
                    .expectError()
                    .verify(TIMEOUT);
            HikariConfig hikariConfig = onlyConstructed(hikariConfigs);
            String jdbcUrl = capturedJdbcUrl(hikariConfig);
            Properties driverProperties = capturedDriverProperties(hikariConfig);

            // When
            SnowflakeConnectString resolved =
                    SnowflakeConnectString.parse(jdbcUrl + "enablePutGet=true", driverProperties);

            // Then
            assertThat(String.valueOf(resolved.getParameters().get("ENABLEPUTGET")))
                    .isEqualToIgnoringCase("false");
        }
    }

    @Test
    @DisplayName(ADVISORY + ": key-pair connections turn off driver file transfer")
    void should_disableDriverFileTransfer_when_keyPairConnectionIsCreated() throws Exception {
        // Given
        DatasourceConfiguration datasourceConfiguration = keyPairConfiguration(VALID_ACCOUNT_NAME);

        try (MockedConstruction<SnowflakeBasicDataSource> dataSources =
                mockConstruction(SnowflakeBasicDataSource.class)) {
            // When
            StepVerifier.create(createConnection(datasourceConfiguration))
                    .expectError()
                    .verify(TIMEOUT);

            // Then
            verify(onlyConstructed(dataSources)).setEnablePutGet(false);
        }
    }

    @ParameterizedTest
    @MethodSource("unsupportedAccountNames")
    @DisplayName(ADVISORY + ": validation reports an account name with unsupported characters")
    void should_reportInvalidAccountName_when_itContainsUnsupportedCharacters(String accountName) {
        // Given
        DatasourceConfiguration datasourceConfiguration = databaseUserConfiguration(accountName);

        // When
        Set<String> invalids = pluginExecutor.validateDatasource(datasourceConfiguration);

        // Then
        assertThat(invalids).contains(INVALID_ACCOUNT_NAME_MESSAGE);
    }

    @ParameterizedTest
    @MethodSource("unsupportedAccountNamesForEachAuthenticationType")
    @DisplayName(ADVISORY + ": a saved account name with unsupported characters never reaches the driver")
    void should_refuseConnection_when_savedAccountNameHasUnsupportedCharacters(
            String authenticationType, String accountName) throws Exception {
        // Given
        DatasourceConfiguration datasourceConfiguration = configuration(authenticationType, accountName);

        try (MockedConstruction<HikariConfig> hikariConfigs = mockConstruction(HikariConfig.class);
                MockedConstruction<SnowflakeBasicDataSource> dataSources =
                        mockConstruction(SnowflakeBasicDataSource.class)) {
            // When
            Mono<HikariDataSource> connection = createConnection(datasourceConfiguration);

            // Then
            StepVerifier.create(connection)
                    .expectErrorSatisfies(error -> assertThat(error)
                            .isInstanceOf(AppsmithPluginException.class)
                            .hasMessage(INVALID_ACCOUNT_NAME_MESSAGE))
                    .verify(TIMEOUT);
            verify(onlyConstructed(hikariConfigs), never()).setJdbcUrl(anyString());
            assertThat(dataSources.constructed()).isEmpty();
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "myorg-myaccount",
                "myorg-my_account",
                "xy12345",
                "xy12345.ap-south-1.aws",
                "xy12345.us-east-2.aws",
                "xy12345.us-east-1.privatelink"
            })
    @DisplayName(ADVISORY + ": a Snowflake account identifier is accepted and becomes the connection host")
    void should_buildSnowflakeUrl_when_accountNameIsAValidIdentifier(String accountName) {
        // Given
        DatasourceConfiguration datasourceConfiguration = databaseUserConfiguration(accountName);

        try (MockedConstruction<HikariConfig> hikariConfigs = mockConstruction(HikariConfig.class)) {
            // When
            Set<String> invalids = pluginExecutor.validateDatasource(datasourceConfiguration);
            StepVerifier.create(createConnection(datasourceConfiguration))
                    .expectError()
                    .verify(TIMEOUT);

            // Then
            assertThat(invalids).isEmpty();
            assertThat(capturedJdbcUrl(onlyConstructed(hikariConfigs)))
                    .isEqualTo("jdbc:snowflake://" + accountName + ".snowflakecomputing.com?");
        }
    }

    static Stream<String> unsupportedAccountNames() {
        return Stream.of(
                "acct/x", "acct?x", "acct&x", "acct#x", "acct:1", "acct@x", "acct=x", "acct x", "acct\tx", "acct\nx");
    }

    static Stream<Arguments> unsupportedAccountNamesForEachAuthenticationType() {
        return unsupportedAccountNames()
                .flatMap(accountName -> Stream.of(
                        Arguments.of(DB_AUTH, accountName), Arguments.of(SNOWFLAKE_KEY_PAIR_AUTH, accountName)));
    }

    private Mono<HikariDataSource> createConnection(DatasourceConfiguration datasourceConfiguration) {
        Properties properties =
                pluginExecutor.addAuthParamsToConnectionConfig(datasourceConfiguration, new Properties());
        properties = pluginExecutor.addPluginSpecificProperties(datasourceConfiguration, properties);
        return pluginExecutor.createConnectionClient(datasourceConfiguration, properties);
    }

    private static <T> T onlyConstructed(MockedConstruction<T> construction) {
        List<T> constructed = construction.constructed();
        assertThat(constructed).hasSize(1);
        return constructed.get(0);
    }

    private static String capturedJdbcUrl(HikariConfig hikariConfig) {
        ArgumentCaptor<String> jdbcUrl = ArgumentCaptor.forClass(String.class);
        verify(hikariConfig).setJdbcUrl(jdbcUrl.capture());
        return jdbcUrl.getValue();
    }

    private static Properties capturedDriverProperties(HikariConfig hikariConfig) {
        ArgumentCaptor<Properties> driverProperties = ArgumentCaptor.forClass(Properties.class);
        verify(hikariConfig).setDataSourceProperties(driverProperties.capture());
        return driverProperties.getValue();
    }

    private static DatasourceConfiguration configuration(String authenticationType, String accountName)
            throws Exception {
        return DB_AUTH.equals(authenticationType)
                ? databaseUserConfiguration(accountName)
                : keyPairConfiguration(accountName);
    }

    private static DatasourceConfiguration databaseUserConfiguration(String accountName) {
        DBAuth authentication = new DBAuth();
        authentication.setUsername("user");
        authentication.setPassword("password");
        authentication.setAuthenticationType(DB_AUTH);
        return baseConfiguration(accountName, authentication);
    }

    private static DatasourceConfiguration keyPairConfiguration(String accountName) throws Exception {
        KeyPairAuth authentication = new KeyPairAuth();
        authentication.setUsername("user");
        authentication.setPrivateKey(new UploadedFile("privateKeyFile", unencryptedPrivateKey()));
        authentication.setPassphrase("passphrase");
        authentication.setAuthenticationType(SNOWFLAKE_KEY_PAIR_AUTH);
        return baseConfiguration(accountName, authentication);
    }

    private static DatasourceConfiguration baseConfiguration(String accountName, AuthenticationDTO authentication) {
        DatasourceConfiguration datasourceConfiguration = new DatasourceConfiguration();
        datasourceConfiguration.setUrl(accountName);
        datasourceConfiguration.setAuthentication(authentication);
        datasourceConfiguration.setProperties(List.of(
                new Property("warehouse", "warehouse"),
                new Property("db", "database"),
                new Property("schema", "schema"),
                new Property("role", "role")));
        return datasourceConfiguration;
    }

    private static String unencryptedPrivateKey() throws Exception {
        KeyPairGenerator keyPairGenerator = KeyPairGenerator.getInstance("RSA");
        keyPairGenerator.initialize(2048);
        String encodedKey = Base64.getEncoder()
                .encodeToString(keyPairGenerator.generateKeyPair().getPrivate().getEncoded());
        String pem = "-----BEGIN PRIVATE KEY-----\n" + encodedKey + "\n-----END PRIVATE KEY-----\n";
        return Base64.getEncoder().encodeToString(pem.getBytes(StandardCharsets.UTF_8));
    }
}
