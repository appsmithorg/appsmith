package com.external.plugins;

import com.appsmith.external.dtos.ExecuteActionDTO;
import com.appsmith.external.exceptions.pluginExceptions.AppsmithPluginError;
import com.appsmith.external.exceptions.pluginExceptions.AppsmithPluginException;
import com.appsmith.external.models.ActionConfiguration;
import com.appsmith.external.models.ActionExecutionResult;
import com.appsmith.external.models.Connection;
import com.appsmith.external.models.DBAuth;
import com.appsmith.external.models.DatasourceConfiguration;
import com.appsmith.external.models.DatasourceTestResult;
import com.appsmith.external.models.Endpoint;
import com.appsmith.external.models.ParsedDataType;
import com.appsmith.external.models.Property;
import com.appsmith.external.models.SSLDetails;
import com.appsmith.util.RestrictedHostFilter;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.mongodb.ConnectionString;
import com.mongodb.MongoClientSettings;
import com.mongodb.MongoCommandException;
import com.mongodb.MongoException;
import com.mongodb.reactivestreams.client.MongoClient;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.testcontainers.containers.MongoDBContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static com.appsmith.external.constants.DisplayDataType.JSON;
import static com.appsmith.external.constants.DisplayDataType.RAW;
import static com.appsmith.external.helpers.PluginUtils.setDataValueSafelyInFormData;
import static com.external.plugins.constants.FieldName.BODY;
import static com.external.plugins.constants.FieldName.COMMAND;
import static com.external.plugins.constants.FieldName.SMART_SUBSTITUTION;
import static com.external.plugins.utils.DatasourceUtils.KEY_HOST_PORT;
import static com.external.plugins.utils.DatasourceUtils.KEY_PASSWORD;
import static com.external.plugins.utils.DatasourceUtils.KEY_URI_DEFAULT_DBNAME;
import static com.external.plugins.utils.DatasourceUtils.KEY_URI_HEAD;
import static com.external.plugins.utils.DatasourceUtils.KEY_URI_TAIL;
import static com.external.plugins.utils.DatasourceUtils.KEY_USERNAME;
import static com.external.plugins.utils.DatasourceUtils.MONGO_URI_REGEX;
import static com.external.plugins.utils.DatasourceUtils.extractInfoFromConnectionStringURI;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/**
 * Unit tests for MongoPlugin
 */
@Testcontainers
public class MongoPluginDatasourceTest {
    MongoPlugin.MongoPluginExecutor pluginExecutor = new MongoPlugin.MongoPluginExecutor(ObservationRegistry.NOOP);

    private static String address;
    private static Integer port;

    @SuppressWarnings("rawtypes")
    @Container
    public static MongoDBContainer mongoContainer = MongoTestDBContainerManager.getMongoDBForTest();

    @BeforeAll
    public static void setUp() {
        address = mongoContainer.getHost();
        port = mongoContainer.getFirstMappedPort();
    }

    @BeforeEach
    void enforceMongoPolicyUnlessATestTurnsItOff() {
        MongoHostPolicy.setDisabledForTesting(false);
    }

    @AfterEach
    void restoreMongoSwitch() {
        MongoHostPolicy.resetDisabledForTesting();
    }

    private DatasourceConfiguration createDatasourceConfiguration() {
        Endpoint endpoint = new Endpoint();
        endpoint.setHost(address);
        endpoint.setPort(port.longValue());

        Connection connection = new Connection();
        connection.setMode(Connection.Mode.READ_WRITE);
        connection.setType(Connection.Type.DIRECT);
        connection.setDefaultDatabaseName("test");
        connection.setSsl(new SSLDetails());
        connection.getSsl().setAuthType(SSLDetails.AuthType.DEFAULT);

        DatasourceConfiguration dsConfig = new DatasourceConfiguration();
        dsConfig.setConnection(connection);
        dsConfig.setEndpoints(List.of(endpoint));

        return dsConfig;
    }

    @Test
    public void testConnectToMongo() {
        DatasourceConfiguration dsConfig = createDatasourceConfiguration();

        Mono<MongoClient> dsConnectionMono = pluginExecutor.datasourceCreate(dsConfig);
        StepVerifier.create(dsConnectionMono)
                .assertNext(Assertions::assertNotNull)
                .verifyComplete();
    }

    @Test
    public void testConnectToMongoWithoutUsername() {
        DatasourceConfiguration dsConfig = createDatasourceConfiguration();
        dsConfig.setAuthentication(new DBAuth(DBAuth.Type.SCRAM_SHA_1, "", "", "admin"));
        Mono<MongoClient> dsConnectionMono = pluginExecutor.datasourceCreate(dsConfig);
        StepVerifier.create(dsConnectionMono)
                .assertNext(Assertions::assertNotNull)
                .verifyComplete();
    }

    /**
     * 1. Test "testDatasource" method in MongoPluginExecutor class.
     */
    @Test
    public void testDatasourceFail() {
        DatasourceConfiguration dsConfig = createDatasourceConfiguration();
        dsConfig.getEndpoints().get(0).setHost("badHost");

        StepVerifier.create(pluginExecutor.testDatasource(dsConfig))
                .assertNext(datasourceTestResult -> {
                    assertNotNull(datasourceTestResult);
                    assertFalse(datasourceTestResult.isSuccess());
                })
                .verifyComplete();
    }

    @Test
    public void testDatasourceFailWithInvalidDefaultDatabaseName() {
        DatasourceConfiguration dsConfig = createDatasourceConfiguration();
        dsConfig.getConnection().setDefaultDatabaseName("abcd");
        StepVerifier.create(pluginExecutor.testDatasource(dsConfig))
                .assertNext(datasourceTestResult -> {
                    assertNotNull(datasourceTestResult);
                    assertFalse(datasourceTestResult.isSuccess());
                })
                .verifyComplete();
    }

    @Test
    public void testDatasourceFailWithEmptyDefaultDatabaseNameAndInvalidAuthDBName() {
        DatasourceConfiguration dsConfig = createDatasourceConfiguration();
        dsConfig.getConnection().setDefaultDatabaseName("");
        DBAuth dbAuth = new DBAuth();
        dbAuth.setDatabaseName("abcd");
        dsConfig.setAuthentication(dbAuth);
        StepVerifier.create(pluginExecutor.testDatasource(dsConfig))
                .assertNext(datasourceTestResult -> {
                    assertNotNull(datasourceTestResult);
                    assertTrue(datasourceTestResult.getInvalids().stream()
                            .anyMatch(error -> error.contains("Authentication database name is invalid, "
                                    + "no database found with this name.")));
                    assertFalse(datasourceTestResult.isSuccess());
                })
                .verifyComplete();
    }

    @Test
    public void testDatasourceSuccessWithEmptyDefaultDatabaseNameAndValidAuthDBName() {
        DatasourceConfiguration dsConfig = createDatasourceConfiguration();
        dsConfig.getConnection().setDefaultDatabaseName("");
        DBAuth dbAuth = new DBAuth();
        dbAuth.setDatabaseName("test");
        dsConfig.setAuthentication(dbAuth);
        StepVerifier.create(pluginExecutor.testDatasource(dsConfig))
                .assertNext(datasourceTestResult -> {
                    assertNotNull(datasourceTestResult);
                    assertTrue(datasourceTestResult.isSuccess());
                })
                .verifyComplete();
    }

    /*
     * 1. Test that when a query is attempted to run on mongodb but refused because of lack of authorization.
     */
    @Test
    public void testDatasourceWithUnauthorizedException() {
        /*
         * 1. Create mock exception of type: MongoCommandException.
         *      - mock method getErrorCodeName() to return String "Unauthorized".
         */
        MongoCommandException mockMongoCommandException = mock(MongoCommandException.class);
        when(mockMongoCommandException.getErrorCodeName()).thenReturn("Unauthorized");
        when(mockMongoCommandException.getMessage()).thenReturn("Mock Unauthorized Exception");
        when(mockMongoCommandException.getErrorMessage())
                .thenReturn("Mock error  : Expected 'something' , but got something else.\n"
                        + "Doc = [{find mockAction} {filter mockFilter} {limit 10} {$db mockDB} ...]");

        /*
         * 1. Spy MongoPluginExecutor class.
         *      - On calling testDatasource(...) -> call the real method.
         *      - On calling datasourceCreate(...) -> throw the mock exception defined above.
         */
        MongoPlugin.MongoPluginExecutor mongoPluginExecutor =
                new MongoPlugin.MongoPluginExecutor(ObservationRegistry.NOOP);
        MongoPlugin.MongoPluginExecutor spyMongoPluginExecutor = spy(mongoPluginExecutor);
        /* Please check this out before modifying this line: https://stackoverflow
         * .com/questions/11620103/mockito-trying-to-spy-on-method-is-calling-the-original-method
         */
        doReturn(Mono.error(mockMongoCommandException))
                .when(spyMongoPluginExecutor)
                .datasourceCreate(any());

        /*
         * 1. Test that MongoCommandException with error code "Unauthorized" is not successful because of invalid credentials.
         */
        DatasourceConfiguration dsConfig = createDatasourceConfiguration();
        StepVerifier.create(spyMongoPluginExecutor.testDatasource(dsConfig))
                .assertNext(datasourceTestResult -> {
                    assertFalse(datasourceTestResult.isSuccess());
                })
                .verifyComplete();
    }

    @Test
    public void testTestDatasource_withCorrectCredentials_returnsWithoutInvalids() {
        DatasourceConfiguration dsConfig = createDatasourceConfiguration();
        DBAuth dbAuth = new DBAuth();
        dbAuth.setDatabaseName("test");
        dsConfig.setAuthentication(dbAuth);

        final Mono<DatasourceTestResult> testDatasourceMono = pluginExecutor.testDatasource(dsConfig);

        StepVerifier.create(testDatasourceMono)
                .assertNext(datasourceTestResult -> {
                    assertNotNull(datasourceTestResult);
                    assertTrue(datasourceTestResult.isSuccess());
                    assertTrue(datasourceTestResult.getInvalids().isEmpty());
                })
                .verifyComplete();
    }

    @Test
    public void testTestDatasourceTimeoutError() {
        String badHost = "mongo-bad-url.mongodb.net";
        DatasourceConfiguration dsConfig = createDatasourceConfiguration();
        dsConfig.getEndpoints().get(0).setHost(badHost);

        Mono<DatasourceTestResult> datasourceTestResult = pluginExecutor.testDatasource(dsConfig);

        StepVerifier.create(datasourceTestResult)
                .assertNext(result -> {
                    assertFalse(result.isSuccess());
                    assertTrue(result.getInvalids().size() == 1);
                    assertTrue(result.getInvalids().stream()
                            .anyMatch(error -> error.contains(
                                    "Connection timed out. Please check if the datasource configuration fields have "
                                            + "been filled correctly.")));
                })
                .verifyComplete();
    }

    @Test
    public void testSslToggleMissingError() {
        DatasourceConfiguration datasourceConfiguration = createDatasourceConfiguration();
        datasourceConfiguration.getConnection().getSsl().setAuthType(null);

        Mono<Set<String>> invalidsMono =
                Mono.just(pluginExecutor).map(executor -> executor.validateDatasource(datasourceConfiguration));

        StepVerifier.create(invalidsMono)
                .assertNext(invalids -> {
                    String expectedError = "Appsmith server has failed to fetch SSL configuration from datasource "
                            + "configuration form. Please reach out to Appsmith customer support to resolve this.";
                    assertTrue(invalids.stream().anyMatch(expectedError::equals));
                })
                .verifyComplete();
    }

    @Test
    public void testSslDefault() {
        DatasourceConfiguration datasourceConfiguration = createDatasourceConfiguration();
        datasourceConfiguration.getConnection().getSsl().setAuthType(SSLDetails.AuthType.DEFAULT);

        ActionConfiguration actionConfiguration = new ActionConfiguration();

        Map<String, Object> configMap = new HashMap<>();
        setDataValueSafelyInFormData(configMap, SMART_SUBSTITUTION, Boolean.TRUE);
        setDataValueSafelyInFormData(configMap, COMMAND, "RAW");
        setDataValueSafelyInFormData(
                configMap,
                BODY,
                "{\n" + "      find: \"users\",\n"
                        + "      filter: { age: { $gte: 30 } },\n"
                        + "      sort: { id: 1 },\n"
                        + "      limit: 10,\n"
                        + "    }");
        actionConfiguration.setFormData(configMap);

        Mono<MongoClient> dsConnectionMono = pluginExecutor.datasourceCreate(datasourceConfiguration);
        Mono<Object> executeMono = dsConnectionMono.flatMap(conn -> pluginExecutor.executeParameterized(
                conn, new ExecuteActionDTO(), datasourceConfiguration, actionConfiguration));

        StepVerifier.create(executeMono)
                .assertNext(obj -> {
                    ActionExecutionResult result = (ActionExecutionResult) obj;
                    assertNotNull(result);
                    assertTrue(result.getIsExecutionSuccess());
                    assertNotNull(result.getBody());
                    assertEquals(2, ((ArrayNode) result.getBody()).size());
                    assertEquals(
                            List.of(new ParsedDataType(JSON), new ParsedDataType(RAW))
                                    .toString(),
                            result.getDataTypes().toString());
                })
                .verifyComplete();
    }

    @Test
    public void testSslDisabled() {
        DatasourceConfiguration datasourceConfiguration = createDatasourceConfiguration();
        datasourceConfiguration.getConnection().getSsl().setAuthType(SSLDetails.AuthType.DISABLED);

        ActionConfiguration actionConfiguration = new ActionConfiguration();

        Map<String, Object> configMap = new HashMap<>();
        setDataValueSafelyInFormData(configMap, SMART_SUBSTITUTION, Boolean.TRUE);
        setDataValueSafelyInFormData(configMap, COMMAND, "RAW");
        setDataValueSafelyInFormData(
                configMap,
                BODY,
                "{\n" + "      find: \"users\",\n"
                        + "      filter: { age: { $gte: 30 } },\n"
                        + "      sort: { id: 1 },\n"
                        + "      limit: 10,\n"
                        + "    }");
        actionConfiguration.setFormData(configMap);

        Mono<MongoClient> dsConnectionMono = pluginExecutor.datasourceCreate(datasourceConfiguration);
        Mono<Object> executeMono = dsConnectionMono.flatMap(conn -> pluginExecutor.executeParameterized(
                conn, new ExecuteActionDTO(), datasourceConfiguration, actionConfiguration));

        StepVerifier.create(executeMono)
                .assertNext(obj -> {
                    ActionExecutionResult result = (ActionExecutionResult) obj;
                    assertNotNull(result);
                    assertTrue(result.getIsExecutionSuccess());
                    assertNotNull(result.getBody());
                    assertEquals(2, ((ArrayNode) result.getBody()).size());
                    assertEquals(
                            List.of(new ParsedDataType(JSON), new ParsedDataType(RAW))
                                    .toString(),
                            result.getDataTypes().toString());
                })
                .verifyComplete();
    }

    @Test
    public void testSslEnabled() {
        DatasourceConfiguration datasourceConfiguration = createDatasourceConfiguration();
        datasourceConfiguration.getConnection().getSsl().setAuthType(SSLDetails.AuthType.ENABLED);

        ActionConfiguration actionConfiguration = new ActionConfiguration();

        Map<String, Object> configMap = new HashMap<>();
        setDataValueSafelyInFormData(configMap, SMART_SUBSTITUTION, Boolean.TRUE);
        setDataValueSafelyInFormData(configMap, COMMAND, "RAW");
        setDataValueSafelyInFormData(
                configMap,
                BODY,
                "{\n" + "      find: \"users\",\n"
                        + "      filter: { age: { $gte: 30 } },\n"
                        + "      sort: { id: 1 },\n"
                        + "      limit: 10,\n"
                        + "    }");
        actionConfiguration.setFormData(configMap);

        Mono<MongoClient> dsConnectionMono = pluginExecutor.datasourceCreate(datasourceConfiguration);
        Mono<ActionExecutionResult> executeMono = dsConnectionMono.flatMap(conn -> pluginExecutor.executeParameterized(
                conn, new ExecuteActionDTO(), datasourceConfiguration, actionConfiguration));

        /*
         * - This test case is exactly same as the one's used in DEFAULT and DISABLED tests.
         * - Expect error here because testcontainer does not support SSL connection.
         */
        StepVerifier.create(executeMono)
                .assertNext(result -> {
                    assertFalse(result.getIsExecutionSuccess());
                    assertEquals(AppsmithPluginError.PLUGIN_QUERY_TIMEOUT_ERROR.getTitle(), result.getTitle());
                })
                .verifyComplete();
    }

    @Test
    public void testValidateDatasource_withoutDefaultDBInURIString_returnsInvalid() {
        final DatasourceConfiguration datasourceConfiguration = new DatasourceConfiguration();
        List<Property> properties = new ArrayList<>();
        properties.add(new Property("isUriString", "Yes"));
        properties.add(new Property("uriString", "mongodb://user:pass@url.net/"));
        datasourceConfiguration.setProperties(properties);

        final Set<String> strings = pluginExecutor.validateDatasource(datasourceConfiguration);

        assertEquals(1, strings.size());
        assertTrue(strings.contains("Missing default database name."));
    }

    @Test
    public void testURIRegexPassWithValidURIWithUsernamePassword() {
        String uri = "mongodb://user:pass@localhost:28017/mongo_samples?w=majority&retrywrites=true&authsource=admin"
                + "&minpoolsize=0";
        Map extractedInfo = extractInfoFromConnectionStringURI(uri, MONGO_URI_REGEX);
        assertEquals("mongodb://", extractedInfo.get(KEY_URI_HEAD));
        assertEquals("user", extractedInfo.get(KEY_USERNAME));
        assertEquals("pass", extractedInfo.get(KEY_PASSWORD));
        assertEquals("localhost:28017", extractedInfo.get(KEY_HOST_PORT));
        assertEquals("mongo_samples", extractedInfo.get(KEY_URI_DEFAULT_DBNAME));
        assertEquals("w=majority&retrywrites=true&authsource=admin&minpoolsize=0", extractedInfo.get(KEY_URI_TAIL));
    }

    @Test
    public void testURIRegexPassWithValidURIWithoutUsernamePassword() {
        String uri = "mongodb://@localhost:28017/mongo_samples?w=majority&retrywrites=true&authsource=admin"
                + "&minpoolsize=0";
        Map extractedInfo = extractInfoFromConnectionStringURI(uri, MONGO_URI_REGEX);
        assertEquals("mongodb://", extractedInfo.get(KEY_URI_HEAD));
        assertNull(extractedInfo.get(KEY_USERNAME));
        assertNull(extractedInfo.get(KEY_PASSWORD));
        assertEquals("localhost:28017", extractedInfo.get(KEY_HOST_PORT));
        assertEquals("mongo_samples", extractedInfo.get(KEY_URI_DEFAULT_DBNAME));
        assertEquals("w=majority&retrywrites=true&authsource=admin&minpoolsize=0", extractedInfo.get(KEY_URI_TAIL));
    }

    @Test
    public void testURIRegexPassWithValidURIWithoutAtUsernamePassword() {
        String uri = "mongodb://localhost:28017/mongo_samples?w=majority&retrywrites=true&authsource=admin"
                + "&minpoolsize=0";
        Map extractedInfo = extractInfoFromConnectionStringURI(uri, MONGO_URI_REGEX);
        assertEquals("mongodb://", extractedInfo.get(KEY_URI_HEAD));
        assertNull(extractedInfo.get(KEY_USERNAME));
        assertNull(extractedInfo.get(KEY_PASSWORD));
        assertEquals("localhost:28017", extractedInfo.get(KEY_HOST_PORT));
        assertEquals("mongo_samples", extractedInfo.get(KEY_URI_DEFAULT_DBNAME));
        assertEquals("w=majority&retrywrites=true&authsource=admin&minpoolsize=0", extractedInfo.get(KEY_URI_TAIL));
    }

    private DatasourceConfiguration createUriDatasourceConfiguration(String uri) {
        DatasourceConfiguration dsConfig = new DatasourceConfiguration();
        List<Property> properties = new ArrayList<>();
        properties.add(new Property("isUriString", "Yes"));
        properties.add(new Property("uriString", uri));
        dsConfig.setProperties(properties);
        DBAuth auth = new DBAuth();
        auth.setDatabaseName("test");
        dsConfig.setAuthentication(auth);
        return dsConfig;
    }

    private static void expectHostNotAllowed(Mono<MongoClient> dsConnectionMono) {
        StepVerifier.create(dsConnectionMono)
                .expectErrorSatisfies(error -> assertThat(error)
                        .isInstanceOf(AppsmithPluginException.class)
                        .hasMessage(RestrictedHostFilter.HOST_NOT_ALLOWED))
                .verify();
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_rejectDatasourceCreate_when_endpointHostIsBlocked() {
        // Given: the restricted-host policy is on and the only endpoint is a blocked literal
        RestrictedHostFilter.setSsrfFilterDisabledForTesting(false);
        try {
            DatasourceConfiguration dsConfig = createDatasourceConfiguration();
            Endpoint blocked = new Endpoint();
            blocked.setHost("169.254.169.254");
            blocked.setPort(27017L);
            dsConfig.setEndpoints(List.of(blocked));

            // When / Then
            expectHostNotAllowed(pluginExecutor.datasourceCreate(dsConfig));
        } finally {
            RestrictedHostFilter.resetSsrfFilterDisabledForTesting();
        }
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_rejectDatasourceCreate_when_anyEndpointHostIsBlocked() {
        // Given: the policy is on, the first endpoint is the allowed test container, the second is blocked
        RestrictedHostFilter.setSsrfFilterDisabledForTesting(false);
        RestrictedHostFilter.setAlwaysAllowedHostsForTesting(address);
        try {
            DatasourceConfiguration dsConfig = createDatasourceConfiguration();
            Endpoint allowed = dsConfig.getEndpoints().get(0);
            Endpoint blocked = new Endpoint();
            blocked.setHost("169.254.169.254");
            blocked.setPort(27017L);
            dsConfig.setEndpoints(List.of(allowed, blocked));

            // When / Then
            expectHostNotAllowed(pluginExecutor.datasourceCreate(dsConfig));
        } finally {
            RestrictedHostFilter.clearAlwaysAllowedHostsForTesting();
            RestrictedHostFilter.resetSsrfFilterDisabledForTesting();
        }
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_rejectDatasourceCreate_when_srvSeedHostIsBlocked() {
        // Given: a replica-set endpoint without a port, which the plugin turns into an SRV seed, naming a blocked host
        RestrictedHostFilter.setSsrfFilterDisabledForTesting(false);
        try {
            DatasourceConfiguration dsConfig = createDatasourceConfiguration();
            dsConfig.getConnection().setType(Connection.Type.REPLICA_SET);
            Endpoint seed = new Endpoint();
            seed.setHost("169.254.169.254");
            seed.setPort(null);
            dsConfig.setEndpoints(List.of(seed));

            // When / Then
            expectHostNotAllowed(pluginExecutor.datasourceCreate(dsConfig));
        } finally {
            RestrictedHostFilter.resetSsrfFilterDisabledForTesting();
        }
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_rejectDatasourceCreate_when_connectionUriHostIsBlocked() {
        // Given: the policy is on and the datasource is configured with a connection string naming a blocked host
        RestrictedHostFilter.setSsrfFilterDisabledForTesting(false);
        try {
            DatasourceConfiguration dsConfig =
                    createUriDatasourceConfiguration("mongodb://user:pass@169.254.169.254:27017/test");

            // When / Then
            expectHostNotAllowed(pluginExecutor.datasourceCreate(dsConfig));
        } finally {
            RestrictedHostFilter.resetSsrfFilterDisabledForTesting();
        }
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_createClient_when_connectionUriCarriesUsernameWithoutPassword() {
        // Given: a connection string with a username and no password, pointing at the allowed container
        RestrictedHostFilter.setSsrfFilterDisabledForTesting(false);
        RestrictedHostFilter.setAlwaysAllowedHostsForTesting(address);
        try {
            DatasourceConfiguration dsConfig = createUriDatasourceConfiguration("mongodb://cert-user@" + address + ":"
                    + port + "/test?authMechanism=MONGODB-X509&authSource=$external");

            // When / Then: the host passes the policy and a client is created
            StepVerifier.create(pluginExecutor.datasourceCreate(dsConfig))
                    .assertNext(MongoClient::close)
                    .verifyComplete();
        } finally {
            RestrictedHostFilter.clearAlwaysAllowedHostsForTesting();
            RestrictedHostFilter.resetSsrfFilterDisabledForTesting();
        }
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_rejectDatasourceCreate_when_anyConnectionUriHostIsBlocked() {
        // Given: a connection string listing the allowed container first and a blocked host second
        RestrictedHostFilter.setSsrfFilterDisabledForTesting(false);
        RestrictedHostFilter.setAlwaysAllowedHostsForTesting(address);
        try {
            DatasourceConfiguration dsConfig = createUriDatasourceConfiguration(
                    "mongodb://" + address + ":" + port + ",169.254.169.254:27017/test");

            // When / Then
            expectHostNotAllowed(pluginExecutor.datasourceCreate(dsConfig));
        } finally {
            RestrictedHostFilter.clearAlwaysAllowedHostsForTesting();
            RestrictedHostFilter.resetSsrfFilterDisabledForTesting();
        }
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_reportHostNotAllowed_when_testDatasourceTargetsBlockedHost() {
        // Given: the Test button path for a blocked endpoint
        RestrictedHostFilter.setSsrfFilterDisabledForTesting(false);
        try {
            DatasourceConfiguration dsConfig = createDatasourceConfiguration();
            Endpoint blocked = new Endpoint();
            blocked.setHost("169.254.169.254");
            blocked.setPort(27017L);
            dsConfig.setEndpoints(List.of(blocked));

            // When
            Mono<DatasourceTestResult> testResultMono = pluginExecutor.testDatasource(dsConfig);

            // Then
            StepVerifier.create(testResultMono)
                    .assertNext(result -> assertThat(result.getInvalids())
                            .anySatisfy(invalid -> assertThat(invalid).contains(RestrictedHostFilter.HOST_NOT_ALLOWED)))
                    .verifyComplete();
        } finally {
            RestrictedHostFilter.resetSsrfFilterDisabledForTesting();
        }
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_connect_when_endpointHostIsAllowed() {
        // Given: the policy is on and the test container host is allowed
        RestrictedHostFilter.setSsrfFilterDisabledForTesting(false);
        RestrictedHostFilter.setAlwaysAllowedHostsForTesting(address);
        try {
            DatasourceConfiguration dsConfig = createDatasourceConfiguration();
            DBAuth auth = new DBAuth();
            auth.setDatabaseName("test");
            dsConfig.setAuthentication(auth);

            // When: a real connection is made through the policy-enforcing resolver
            Mono<DatasourceTestResult> testResultMono = pluginExecutor.testDatasource(dsConfig);

            // Then
            StepVerifier.create(testResultMono)
                    .assertNext(result -> assertThat(result.getInvalids()).isEmpty())
                    .verifyComplete();
        } finally {
            RestrictedHostFilter.clearAlwaysAllowedHostsForTesting();
            RestrictedHostFilter.resetSsrfFilterDisabledForTesting();
        }
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_configureRestrictedHostResolver_when_buildingClientSettings() {
        // When
        MongoClientSettings settings = MongoPlugin.MongoPluginExecutor.buildClientSettings(
                new ConnectionString("mongodb://db.internal:27017/test"));

        // Then: the driver resolves every server address through the policy-enforcing resolver
        assertThat(settings.getInetAddressResolver()).isInstanceOf(RestrictedHostInetAddressResolver.class);
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_rejectDatasourceCreate_when_srvConnectionUriSeedHostIsBlocked() {
        // Given: a mongodb+srv connection string whose seed host is blocked
        RestrictedHostFilter.setSsrfFilterDisabledForTesting(false);
        try {
            DatasourceConfiguration dsConfig = createUriDatasourceConfiguration("mongodb+srv://169.254.169.254/test");

            // When / Then
            expectHostNotAllowed(pluginExecutor.datasourceCreate(dsConfig));
        } finally {
            RestrictedHostFilter.resetSsrfFilterDisabledForTesting();
        }
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_rejectDatasourceCreate_when_connectionUriHostIsBlockedIpv6Literal() {
        // Given: a connection string naming a bracketed IPv6 loopback literal
        RestrictedHostFilter.setSsrfFilterDisabledForTesting(false);
        try {
            DatasourceConfiguration dsConfig = createUriDatasourceConfiguration("mongodb://[::1]:27017/test");

            // When / Then
            expectHostNotAllowed(pluginExecutor.datasourceCreate(dsConfig));
        } finally {
            RestrictedHostFilter.resetSsrfFilterDisabledForTesting();
        }
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_leaveExistingErrorInPlace_when_noHostIsConfigured() {
        // Given: the policy is on and the form has no host at all; there is no destination for the policy to judge,
        // so the datasource must fail the way it always has, not with the policy's message
        RestrictedHostFilter.setSsrfFilterDisabledForTesting(false);
        try {
            DatasourceConfiguration dsConfig = createDatasourceConfiguration();
            Endpoint empty = new Endpoint();
            empty.setHost("");
            empty.setPort(27017L);
            dsConfig.setEndpoints(List.of(empty));

            // When
            Mono<DatasourceTestResult> testResultMono = pluginExecutor.testDatasource(dsConfig);

            // Then
            StepVerifier.create(testResultMono)
                    .assertNext(result -> assertThat(result.getInvalids())
                            .isNotEmpty()
                            .noneSatisfy(
                                    invalid -> assertThat(invalid).contains(RestrictedHostFilter.HOST_NOT_ALLOWED)))
                    .verifyComplete();
        } finally {
            RestrictedHostFilter.resetSsrfFilterDisabledForTesting();
        }
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_rejectDatasourceCreate_when_connectionUriWithPasswordlessUsernameNamesBlockedHost() {
        // Given: the policy is on and the connection string carries a username without a password and a blocked host
        RestrictedHostFilter.setSsrfFilterDisabledForTesting(false);
        try {
            DatasourceConfiguration dsConfig = createUriDatasourceConfiguration(
                    "mongodb://cert-user@169.254.169.254:27017/test?authMechanism=MONGODB-X509&authSource=$external");

            // When / Then
            expectHostNotAllowed(pluginExecutor.datasourceCreate(dsConfig));
        } finally {
            RestrictedHostFilter.resetSsrfFilterDisabledForTesting();
        }
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_refuseToConnect_when_hostIsBlockedAtConnectTime() {
        // Given: the policy is on and the container host is allowed while the client is created
        RestrictedHostFilter.setSsrfFilterDisabledForTesting(false);
        RestrictedHostFilter.setAlwaysAllowedHostsForTesting(address);
        MongoClient client = null;
        try {
            DatasourceConfiguration dsConfig = createUriDatasourceConfiguration(
                    "mongodb://" + address + ":" + port + "/test?serverSelectionTimeoutMS=3000");
            client = pluginExecutor.datasourceCreate(dsConfig).block(Duration.ofSeconds(30));
            // The container host then becomes the instance's own host, which the policy blocks on any network
            RestrictedHostFilter.clearAlwaysAllowedHostsForTesting();
            RestrictedHostFilter.setOwnHostsForTesting(address);
            assertThat(RestrictedHostFilter.isHostBlocked(address))
                    .as("the policy blocks the container host once it is the instance's own host")
                    .isTrue();

            // When: the driver opens a connection for a command
            Mono<String> firstDatabaseName = Mono.from(client.listDatabaseNames());

            // Then: the connection is refused by the policy
            StepVerifier.create(firstDatabaseName)
                    .expectErrorSatisfies(error -> assertThat(error)
                            .isInstanceOf(MongoException.class)
                            .hasStackTraceContaining(RestrictedHostFilter.HOST_NOT_ALLOWED))
                    .verify(Duration.ofSeconds(30));
        } finally {
            try {
                if (client != null) {
                    client.close();
                }
            } finally {
                RestrictedHostFilter.setOwnHostsForTesting();
                RestrictedHostFilter.clearAlwaysAllowedHostsForTesting();
                RestrictedHostFilter.resetSsrfFilterDisabledForTesting();
            }
        }
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_refuseToConnect_when_hostIsBlockedAtConnectTimeOverTls() {
        // Given: the policy is on, the container host is allowed while the client is created, and the connection
        // string turns on TLS, as mongodb+srv connection strings do by default
        RestrictedHostFilter.setSsrfFilterDisabledForTesting(false);
        RestrictedHostFilter.setAlwaysAllowedHostsForTesting(address);
        MongoClient client = null;
        try {
            DatasourceConfiguration dsConfig = createUriDatasourceConfiguration(
                    "mongodb://" + address + ":" + port + "/test?serverSelectionTimeoutMS=3000&tls=true");
            client = pluginExecutor.datasourceCreate(dsConfig).block(Duration.ofSeconds(30));
            // The container host then becomes the instance's own host, which the policy blocks on any network
            RestrictedHostFilter.clearAlwaysAllowedHostsForTesting();
            RestrictedHostFilter.setOwnHostsForTesting(address);

            // When: the driver opens a TLS connection for a command
            Mono<String> firstDatabaseName = Mono.from(client.listDatabaseNames());

            // Then: the policy refuses the address before any TLS handshake starts
            StepVerifier.create(firstDatabaseName)
                    .expectErrorSatisfies(error -> assertThat(error)
                            .isInstanceOf(MongoException.class)
                            .hasStackTraceContaining(RestrictedHostFilter.HOST_NOT_ALLOWED))
                    .verify(Duration.ofSeconds(30));
        } finally {
            try {
                if (client != null) {
                    client.close();
                }
            } finally {
                RestrictedHostFilter.setOwnHostsForTesting();
                RestrictedHostFilter.clearAlwaysAllowedHostsForTesting();
                RestrictedHostFilter.resetSsrfFilterDisabledForTesting();
            }
        }
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_createClient_when_endpointHostIsPrivateNetworkAddress() {
        // Given: the policy is on, no host is allowed for the test, and the only endpoint is a private IPv4 address
        RestrictedHostFilter.setSsrfFilterDisabledForTesting(false);
        RestrictedHostFilter.setOwnHostsForTesting();
        try {
            DatasourceConfiguration dsConfig = createDatasourceConfiguration();
            Endpoint privateHost = new Endpoint();
            privateHost.setHost("10.20.30.40");
            privateHost.setPort(27017L);
            dsConfig.setEndpoints(List.of(privateHost));

            // When / Then: the client is created, because the policy allows private network addresses
            StepVerifier.create(pluginExecutor.datasourceCreate(dsConfig))
                    .assertNext(client -> {
                        assertThat(client).isNotNull();
                        client.close();
                    })
                    .verifyComplete();
        } finally {
            RestrictedHostFilter.resetSsrfFilterDisabledForTesting();
        }
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_rejectDatasourceCreate_when_endpointHostFieldCarriesConnectionUriWithBlockedHost() {
        // Given: the policy is on and a whole connection string naming a blocked host was pasted into the host field
        RestrictedHostFilter.setSsrfFilterDisabledForTesting(false);
        try {
            DatasourceConfiguration dsConfig = createDatasourceConfiguration();
            Endpoint pasted = new Endpoint();
            pasted.setHost("mongodb://169.254.169.254:27017/test");
            dsConfig.setEndpoints(List.of(pasted));

            // When / Then
            expectHostNotAllowed(pluginExecutor.datasourceCreate(dsConfig));
        } finally {
            RestrictedHostFilter.resetSsrfFilterDisabledForTesting();
        }
    }

    /** One datasource configuration per way of naming a host of the platform database, see APPSMITH_DB_URL in pom.xml. */
    private static Stream<DatasourceConfiguration> platformDatabaseDatasources() {
        return Stream.of(
                endpointDatasource("10.255.255.1"),
                endpointDatasource("platform-db.appsmith.test"),
                uriDatasource("mongodb://10.255.255.1:27017/test"),
                uriDatasource("mongodb://Platform-DB.appsmith.test.:27017/test"),
                uriDatasource("mongodb://db.example.org:27017,platform-db.appsmith.test:27017/test"));
    }

    private static DatasourceConfiguration endpointDatasource(String host) {
        DatasourceConfiguration dsConfig = new DatasourceConfiguration();
        Connection connection = new Connection();
        connection.setMode(Connection.Mode.READ_WRITE);
        connection.setType(Connection.Type.DIRECT);
        connection.setDefaultDatabaseName("test");
        connection.setSsl(new SSLDetails());
        connection.getSsl().setAuthType(SSLDetails.AuthType.DEFAULT);
        dsConfig.setConnection(connection);
        Endpoint endpoint = new Endpoint();
        endpoint.setHost(host);
        endpoint.setPort(27017L);
        dsConfig.setEndpoints(List.of(endpoint));
        return dsConfig;
    }

    private static DatasourceConfiguration uriDatasource(String uri) {
        DatasourceConfiguration dsConfig = new DatasourceConfiguration();
        List<Property> properties = new ArrayList<>();
        properties.add(new Property("isUriString", "Yes"));
        properties.add(new Property("uriString", uri));
        dsConfig.setProperties(properties);
        DBAuth auth = new DBAuth();
        auth.setDatabaseName("test");
        dsConfig.setAuthentication(auth);
        return dsConfig;
    }

    @ParameterizedTest
    @MethodSource("platformDatabaseDatasources")
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_rejectDatasourceCreate_when_hostBelongsToPlatformDatabase(DatasourceConfiguration dsConfig) {
        // Given: the policy is on and the datasource names a host of the platform database
        RestrictedHostFilter.setSsrfFilterDisabledForTesting(false);
        try {
            // When / Then
            expectHostNotAllowed(pluginExecutor.datasourceCreate(dsConfig));
        } finally {
            RestrictedHostFilter.resetSsrfFilterDisabledForTesting();
        }
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_reportHostNotAllowed_when_testDatasourceTargetsPlatformDatabase() {
        // Given: the Test button path for a datasource that names the platform database
        RestrictedHostFilter.setSsrfFilterDisabledForTesting(false);
        try {
            DatasourceConfiguration dsConfig =
                    uriDatasource("mongodb://platform-db.appsmith.test:27017/test?serverSelectionTimeoutMS=2000");

            // When
            Mono<DatasourceTestResult> testResultMono = pluginExecutor.testDatasource(dsConfig);

            // Then
            StepVerifier.create(testResultMono)
                    .assertNext(result -> assertThat(result.getInvalids())
                            .anySatisfy(invalid -> assertThat(invalid).contains(RestrictedHostFilter.HOST_NOT_ALLOWED)))
                    .verifyComplete();
        } finally {
            RestrictedHostFilter.resetSsrfFilterDisabledForTesting();
        }
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_createClient_when_mongoSwitchIsOnAndHostBelongsToPlatformDatabase() {
        // Given: the policy is on, and the operator turned it off for Mongo to query the platform's own MongoDB
        RestrictedHostFilter.setSsrfFilterDisabledForTesting(false);
        MongoHostPolicy.setDisabledForTesting(true);
        try {
            // When / Then
            StepVerifier.create(pluginExecutor.datasourceCreate(endpointDatasource("10.255.255.1")))
                    .assertNext(client -> {
                        assertThat(client).isNotNull();
                        client.close();
                    })
                    .verifyComplete();
        } finally {
            MongoHostPolicy.resetDisabledForTesting();
            RestrictedHostFilter.resetSsrfFilterDisabledForTesting();
        }
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_rejectDatasourceCreate_when_driverReadsBlockedHostFromConnectionUri() {
        // Given: a connection string whose host list the driver reads as an allowed address and its default host
        RestrictedHostFilter.setSsrfFilterDisabledForTesting(false);
        try {
            DatasourceConfiguration dsConfig = createUriDatasourceConfiguration("mongodb://192.0.2.10:27017, /test");

            // When / Then
            expectHostNotAllowed(pluginExecutor.datasourceCreate(dsConfig));
        } finally {
            RestrictedHostFilter.resetSsrfFilterDisabledForTesting();
        }
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_rejectDatasourceCreate_when_driverReadsHostWithoutName() {
        // Given: a connection string whose host list the driver reads as an allowed address and a host with no name
        RestrictedHostFilter.setSsrfFilterDisabledForTesting(false);
        try {
            DatasourceConfiguration dsConfig =
                    createUriDatasourceConfiguration("mongodb://192.0.2.10:27017,[]:27017/test");

            // When / Then
            expectHostNotAllowed(pluginExecutor.datasourceCreate(dsConfig));
        } finally {
            RestrictedHostFilter.resetSsrfFilterDisabledForTesting();
        }
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_notRefuseWithPolicyMessage_when_policyIsTurnedOffAndNoHostIsReadable() {
        // Given: the operator turned the restricted-host policy off, and the host field holds a connection string the
        // plugin cannot read a host from
        RestrictedHostFilter.setSsrfFilterDisabledForTesting(true);
        try {
            DatasourceConfiguration dsConfig = createDatasourceConfiguration();
            dsConfig.getEndpoints().get(0).setHost("mongodb://");

            // When
            Mono<String> outcome = pluginExecutor
                    .datasourceCreate(dsConfig)
                    .map(client -> {
                        client.close();
                        return "client created";
                    })
                    .onErrorResume(error -> Mono.just(String.valueOf(error.getMessage())));

            // Then: the request goes on to the driver instead of being refused by the policy
            StepVerifier.create(outcome)
                    .assertNext(result -> assertThat(result).doesNotContain(RestrictedHostFilter.HOST_NOT_ALLOWED))
                    .verifyComplete();
        } finally {
            RestrictedHostFilter.resetSsrfFilterDisabledForTesting();
        }
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_connect_when_mongoSwitchIsOnAndHostIsBlocked() {
        // Given: the policy is on, the container host is blocked as the instance's own host, and the operator turned
        // the policy off for Mongo, as when datasources query the instance's own MongoDB
        RestrictedHostFilter.setSsrfFilterDisabledForTesting(false);
        RestrictedHostFilter.setOwnHostsForTesting(address);
        MongoHostPolicy.setDisabledForTesting(true);
        try {
            assertThat(RestrictedHostFilter.isHostBlocked(address))
                    .as("the container host is blocked by the policy")
                    .isTrue();
            DatasourceConfiguration dsConfig = createDatasourceConfiguration();
            DBAuth auth = new DBAuth();
            auth.setDatabaseName("test");
            dsConfig.setAuthentication(auth);

            // When: a real connection is made
            Mono<DatasourceTestResult> testResultMono = pluginExecutor.testDatasource(dsConfig);

            // Then
            StepVerifier.create(testResultMono)
                    .assertNext(result -> assertThat(result.getInvalids()).isEmpty())
                    .verifyComplete();
        } finally {
            MongoHostPolicy.resetDisabledForTesting();
            RestrictedHostFilter.setOwnHostsForTesting();
            RestrictedHostFilter.resetSsrfFilterDisabledForTesting();
        }
    }
}
