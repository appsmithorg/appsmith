package com.external.plugins;

import com.amazon.redshift.Driver;
import com.amazon.redshift.RedshiftProperty;
import com.amazon.redshift.jdbc.SslMode;
import com.amazon.redshift.util.RedshiftProperties;
import com.appsmith.external.configurations.connectionpool.ConnectionPoolConfig;
import com.appsmith.external.exceptions.pluginExceptions.AppsmithPluginException;
import com.appsmith.external.exceptions.pluginExceptions.StaleConnectionException;
import com.appsmith.external.models.ActionConfiguration;
import com.appsmith.external.models.ActionExecutionResult;
import com.appsmith.external.models.DBAuth;
import com.appsmith.external.models.DatasourceConfiguration;
import com.appsmith.external.models.DatasourceStructure;
import com.appsmith.external.models.Endpoint;
import com.appsmith.external.models.Property;
import com.appsmith.external.models.RequestParamDTO;
import com.external.utils.RedshiftDatasourceUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import lombok.extern.slf4j.Slf4j;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.sql.Connection;
import java.sql.Date;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Time;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static com.appsmith.external.constants.ActionConstants.ACTION_CONFIGURATION_BODY;
import static com.external.utils.RedshiftDatasourceUtils.createConnectionPool;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/**
 * Unit tests for the RedshiftPlugin
 */
@Slf4j
public class RedshiftPluginTest {

    private static class MockConnectionPoolConfig implements ConnectionPoolConfig {
        @Override
        public Mono<Integer> getMaxConnectionPoolSize() {
            return Mono.just(5);
        }

        @Override
        public Mono<Integer> getSocketTimeoutSeconds() {
            return Mono.just(600);
        }
    }

    RedshiftPlugin.RedshiftPluginExecutor pluginExecutor =
            new RedshiftPlugin.RedshiftPluginExecutor(new MockConnectionPoolConfig());

    private static String address;
    private static Integer port;
    private static String username;
    private static String password;
    private static String dbName;

    @BeforeAll
    public static void setUp() {
        address = "address";
        port = 5439;
        username = "username";
        password = "password";
        dbName = "dbName";
    }

    private DatasourceConfiguration createDatasourceConfiguration() {
        DBAuth authDTO = new DBAuth();
        authDTO.setAuthType(DBAuth.Type.USERNAME_PASSWORD);
        authDTO.setUsername(username);
        authDTO.setPassword(password);
        authDTO.setDatabaseName(dbName);

        Endpoint endpoint = new Endpoint();
        endpoint.setHost(address);
        endpoint.setPort(port.longValue());

        DatasourceConfiguration dsConfig = new DatasourceConfiguration();
        dsConfig.setAuthentication(authDTO);
        dsConfig.setEndpoints(List.of(endpoint));
        dsConfig.setConnection(new com.appsmith.external.models.Connection());
        dsConfig.getConnection().setMode(com.appsmith.external.models.Connection.Mode.READ_WRITE);
        return dsConfig;
    }

    @ParameterizedTest
    @ValueSource(strings = {"primary?", "a,b", "host name", "[::1]", "host:5439", "jdbc://host"})
    void should_rejectHost_when_itHasCharactersOutsideTheHostRule(String host) {
        // Given
        DatasourceConfiguration config = createDatasourceConfiguration();
        config.setEndpoints(List.of(new Endpoint("first.example", null), new Endpoint(host, 5439L)));

        try (var pools = Mockito.mockConstruction(HikariDataSource.class)) {
            // When
            Set<String> invalids = pluginExecutor.validateDatasource(config);

            // Then
            assertThat(invalids).containsExactly(RedshiftDatasourceUtils.INVALID_HOST_MESSAGE);
            assertThatThrownBy(() -> createConnectionPool(config, 60))
                    .isInstanceOf(AppsmithPluginException.class)
                    .hasMessage(RedshiftDatasourceUtils.INVALID_HOST_MESSAGE);
            assertThat(pools.constructed()).isEmpty();
        }
    }

    @ParameterizedTest
    @CsvSource({"my_cluster.example,1", "10.0.0.12,65535", "cluster-1.abc.redshift.amazonaws.com.,5439"})
    void should_acceptHostAndPort_when_theyAreWithinTheRules(String host, long port) {
        // Given
        DatasourceConfiguration config = createDatasourceConfiguration();
        config.setEndpoints(List.of(new Endpoint(host, port)));

        // When
        Set<String> invalids = pluginExecutor.validateDatasource(config);

        // Then
        assertThat(invalids).isEmpty();
        assertThat(capturePoolConfig(config).getJdbcUrl())
                .isEqualTo("jdbc:redshift://" + host + ":" + port + "/dbName");
    }

    @Test
    void should_reportEveryError_when_severalFieldsAreInvalid() {
        // Given
        DatasourceConfiguration config = createDatasourceConfiguration();
        config.setEndpoints(List.of(new Endpoint("primary", 0L)));
        ((DBAuth) config.getAuthentication()).setDatabaseName(null);

        // When
        Set<String> invalids = pluginExecutor.validateDatasource(config);

        // Then
        assertThat(invalids).containsExactly("Port must be between 1 and 65535.", "Missing database name.");
        assertThatThrownBy(() -> createConnectionPool(config, 60))
                .isInstanceOf(AppsmithPluginException.class)
                .hasMessage("Port must be between 1 and 65535. Missing database name.");
    }

    @ParameterizedTest
    @CsvSource({
        "primary,65536,warehouse,Port must be between 1 and 65535.",
        "primary,0,warehouse,Port must be between 1 and 65535.",
        "primary,5439,,Missing database name."
    })
    void should_rejectInvalidConnectionFields_when_validatingOrOpeningPool(
            String host, long port, String database, String expectedMessage) {
        // Given
        DatasourceConfiguration config = createDatasourceConfiguration();
        config.setEndpoints(List.of(new Endpoint("first.example", null), new Endpoint(host, port)));
        ((DBAuth) config.getAuthentication()).setDatabaseName(database);
        config.getConnection().setMode(com.appsmith.external.models.Connection.Mode.READ_ONLY);

        try (var pools = Mockito.mockConstruction(HikariDataSource.class)) {
            // When
            Set<String> invalids = pluginExecutor.validateDatasource(config);

            // Then
            assertThat(invalids).containsExactly(expectedMessage);
            assertThatThrownBy(() -> createConnectionPool(config, 60))
                    .isInstanceOf(AppsmithPluginException.class)
                    .hasMessage(expectedMessage);
            assertThat(pools.constructed()).isEmpty();
        }
    }

    @Test
    void should_preserveSupportedSettings_when_openingMultiHostPool() throws SQLException {
        // Given
        DatasourceConfiguration config = createDatasourceConfiguration();
        config.setEndpoints(List.of(new Endpoint("first.example", null), new Endpoint("second.example", 5440L)));
        config.getConnection().setMode(com.appsmith.external.models.Connection.Mode.READ_ONLY);
        // When
        HikariConfig pool = capturePoolConfig(config);

        // Then
        assertThat(pool.getJdbcUrl()).isEqualTo("jdbc:redshift://first.example:5439,second.example:5440/dbName");
        RedshiftProperties parsed = parseDriverSettings(pool);
        assertThat(parsed.getProperty("host")).isEqualTo("first.example,second.example");
        assertThat(parsed.getProperty("port")).isEqualTo("5439,5440");
        assertThat(parsed.getProperty("dbname")).isEqualTo("dbName");
        assertThat(pool.getDriverClassName()).isEqualTo(RedshiftPlugin.JDBC_DRIVER);
        assertThat(pool.getUsername()).isEqualTo(username);
        assertThat(pool.getPassword()).isEqualTo(password);
        assertThat(pool.isReadOnly()).isTrue();
        assertThat(parsed.getProperty("socketTimeout")).isEqualTo("60");
        assertThat(parsed.getProperty("readOnlyMode")).isEqualTo("always");
    }

    @Test
    void should_leaveTlsModeToDriver_when_configuringPool() throws SQLException {
        // Given
        HikariConfig pool = capturePoolConfig(createDatasourceConfiguration());

        // When
        RedshiftProperties settings = parseDriverSettings(pool);

        // Then
        assertThat(RedshiftProperty.SSL_MODE.get(settings)).isNull();
        assertThat(RedshiftProperty.AUTH_MECH.get(settings)).isNull();
        assertThat(SslMode.of(settings)).isEqualTo(SslMode.VERIFY_FULL);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "sales?quarter=1",
                "sales;quarter=1",
                "sales%3Bquarter=1",
                "ware+house",
                "Q4/#&@'–é",
                "East Coast"
            })
    void should_preserveLiteralDatabaseName_when_driverParsesSettings(String database) throws SQLException {
        // Given
        DatasourceConfiguration config = createDatasourceConfiguration();
        RedshiftProperties baseline = parseDriverSettings(capturePoolConfig(config));
        ((DBAuth) config.getAuthentication()).setDatabaseName(database);

        // When
        RedshiftProperties settings = parseDriverSettings(capturePoolConfig(config));

        // Then
        assertThat(settings.getProperty("dbname")).isEqualTo(database);
        baseline.setProperty("dbname", database);
        assertThat(settings.stringPropertyNames()).isEqualTo(baseline.stringPropertyNames());
        for (String key : baseline.stringPropertyNames()) {
            assertThat(settings.getProperty(key)).isEqualTo(baseline.getProperty(key));
        }
    }

    @Test
    void should_ignoreBlankPropertyRows_when_buildingDriverSettings() throws SQLException {
        // Given
        DatasourceConfiguration config = createDatasourceConfiguration();
        RedshiftProperties expected = parseDriverSettings(capturePoolConfig(config));
        config.setProperties(Arrays.asList(null, new Property(), new Property("  ", "unused")));

        // When
        RedshiftProperties settings = parseDriverSettings(capturePoolConfig(config));

        // Then
        assertThat(settings.stringPropertyNames()).isEqualTo(expected.stringPropertyNames());
        assertThat(pluginExecutor.validateDatasource(config)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing mode", "control character"})
    void should_returnConfigurationError_when_creatingInvalidDatasource(String scenario) {
        // Given
        DatasourceConfiguration config = createDatasourceConfiguration();
        String message;
        if (scenario.equals("missing mode")) {
            config.setConnection(null);
            message = "Missing connection mode.";
        } else {
            ((DBAuth) config.getAuthentication()).setDatabaseName("warehouse\narchive");
            message = "Invalid Redshift database name.";
        }

        // When
        Mono<HikariDataSource> result = pluginExecutor.datasourceCreate(config);

        // Then
        StepVerifier.create(result)
                .expectErrorSatisfies(error -> assertThat(error)
                        .isInstanceOf(AppsmithPluginException.class)
                        .hasMessage(message))
                .verify();
    }

    private HikariConfig capturePoolConfig(DatasourceConfiguration config) {
        List<HikariConfig> captured = new ArrayList<>();
        try (var pools = Mockito.mockConstruction(
                HikariDataSource.class,
                (pool, context) ->
                        captured.add((HikariConfig) context.arguments().get(0)))) {
            createConnectionPool(config, 60);
        }
        return captured.getFirst();
    }

    private RedshiftProperties parseDriverSettings(HikariConfig pool) throws SQLException {
        return Driver.parseURL(pool.getJdbcUrl(), new RedshiftProperties(pool.getDataSourceProperties(), null));
    }

    @ParameterizedTest
    @ValueSource(strings = {"url", "properties"})
    void should_returnConfigurationError_when_testingCustomDriverSettings(String field) {
        // Given
        DatasourceConfiguration config = createDatasourceConfiguration();
        if (field.equals("url")) {
            config.setUrl("custom");
        } else {
            config.setProperties(List.of(new Property(), new Property("custom", "value")));
        }

        // When
        var result = pluginExecutor.testDatasource(config);

        // Then
        StepVerifier.create(result)
                .assertNext(response -> assertThat(response.getInvalids())
                        .containsExactly(RedshiftDatasourceUtils.UNSUPPORTED_SETTINGS_MESSAGE))
                .verifyComplete();
    }

    @Test
    public void testDatasourceCreateConnectionFailure() {
        DatasourceConfiguration dsConfig = createDatasourceConfiguration();
        DBAuth authentication = (DBAuth) dsConfig.getAuthentication();
        authentication.setUsername("user");
        authentication.setPassword("pass");
        authentication.setDatabaseName("dbName");
        dsConfig.setEndpoints(List.of(new Endpoint("host", 1234L)));
        dsConfig.setConnection(new com.appsmith.external.models.Connection());
        dsConfig.getConnection().setMode(com.appsmith.external.models.Connection.Mode.READ_ONLY);
        Mono<HikariDataSource> dsConnectionMono = pluginExecutor.datasourceCreate(dsConfig);

        StepVerifier.create(dsConnectionMono)
                .expectErrorMatches(throwable -> throwable instanceof AppsmithPluginException
                        && ((AppsmithPluginException) throwable)
                                .getDownstreamErrorMessage()
                                .equals("Failed to initialize pool: The connection attempt failed."))
                .verify();
    }

    @Test
    public void testStaleConnectionCheck() throws SQLException {
        DatasourceConfiguration dsConfig = createDatasourceConfiguration();
        ActionConfiguration actionConfiguration = new ActionConfiguration();
        actionConfiguration.setBody("show databases");

        /* Mock java.sql.Connection:
         *      a. isClosed(): return true
         *      b. isValid() : return false
         */
        HikariDataSource mockConnection = mock(HikariDataSource.class);
        when(mockConnection.isClosed()).thenReturn(true);
        when(mockConnection.isRunning()).thenReturn(false);

        Mono<ActionExecutionResult> resultMono = pluginExecutor.execute(mockConnection, dsConfig, actionConfiguration);

        StepVerifier.create(resultMono)
                .expectErrorMatches(throwable -> throwable instanceof StaleConnectionException)
                .verify();
    }

    @Test
    public void itShouldValidateDatasourceWithEmptyEndpoints() {
        DatasourceConfiguration dsConfig = createDatasourceConfiguration();
        dsConfig.setEndpoints(new ArrayList<>());

        assertEquals(Set.of("Missing endpoint."), pluginExecutor.validateDatasource(dsConfig));
    }

    @Test
    public void itShouldValidateDatasourceWithEmptyHost() {
        DatasourceConfiguration dsConfig = createDatasourceConfiguration();
        dsConfig.getEndpoints().get(0).setHost("");

        assertEquals(Set.of("Missing hostname."), pluginExecutor.validateDatasource(dsConfig));
    }

    @Test
    public void itShouldValidateDatasourceWithInvalidHostname() {
        DatasourceConfiguration dsConfig = createDatasourceConfiguration();
        dsConfig.getEndpoints().get(0).setHost("jdbc://localhost");

        assertEquals(Set.of(RedshiftDatasourceUtils.INVALID_HOST_MESSAGE), pluginExecutor.validateDatasource(dsConfig));
    }

    /* 1. CREATE TABLE users (
     *      id INTEGER PRIMARY KEY IDENTITY(1,1),
     *      username VARCHAR (50) UNIQUE NOT NULL,
     *      password VARCHAR (50) NOT NULL,
     *      email VARCHAR (355) UNIQUE NOT NULL,
     *      spouse_dob DATE,
     *      dob DATE NOT NULL,
     *      time1 TIME NOT NULL,
     *      time_tz TIME WITH TIME ZONE NOT NULL,
     *      created_on TIMESTAMP NOT NULL,
     *      created_on_tz TIMESTAMP WITH TIME ZONE NOT NULL
     *    );
     * 2. INSERT INTO users VALUES (
     *      1,
     *      'Jack',
     *      'jill',
     *      'jack@exemplars.com',
     *      NULL,
     *      '2018-12-31',
     *      '18:32:45',
     *      '04:05:06 PST',
     *      TIMESTAMP '2018-11-30 20:45:15',
     *      TIMESTAMP WITH TIME ZONE '2018-11-30 20:45:15 CET'
     *    );
     * 3. SELECT * FROM users WHERE id = 1;
     */
    @Test
    public void testExecute() throws SQLException {
        /* Mock Hikari connection pool object:
         *      a. isClosed()
         *      b. isRunning()
         */
        HikariDataSource mockConnectionPool = mock(HikariDataSource.class);
        when(mockConnectionPool.isClosed()).thenReturn(false);
        when(mockConnectionPool.isRunning()).thenReturn(true);

        Connection mockConnection = mock(Connection.class);
        when(mockConnection.isClosed()).thenReturn(false);
        when(mockConnection.isValid(Mockito.anyInt())).thenReturn(true);
        when(mockConnectionPool.getConnection()).thenReturn(mockConnection);

        /* Mock java.sql.Statement:
         *      a. execute(...)
         *      b. close()
         */
        Statement mockStatement = mock(Statement.class);
        when(mockConnection.createStatement()).thenReturn(mockStatement);
        when(mockStatement.execute(any())).thenReturn(true);
        doNothing().when(mockStatement).close();

        /* Mock java.sql.ResultSet:
         *      a. getObject(...)
         *      b. getDate(...)
         *      c. getTime(...)
         *      d. getString(...)
         *      e. getObject(..., ...)
         *      d. next()
         *      e. close()
         */
        ResultSet mockResultSet = mock(ResultSet.class);
        when(mockStatement.getResultSet()).thenReturn(mockResultSet);
        when(mockResultSet.getObject(Mockito.anyInt()))
                .thenReturn("", 1, "", "Jack", "", "jill", "", "jack@exemplars.com", null, "", "", "", "", "");
        when(mockResultSet.getDate(Mockito.anyInt()))
                .thenReturn(Date.valueOf("2018-12-31"), Date.valueOf("2018-11-30"));
        when(mockResultSet.getString(Mockito.anyInt())).thenReturn("18:32:45", "12:05:06+00");
        when(mockResultSet.getTime(Mockito.anyInt())).thenReturn(Time.valueOf("20:45:15"));
        when(mockResultSet.getObject(Mockito.anyInt(), any(Class.class)))
                .thenReturn(OffsetDateTime.parse("2018-11-30T19:45:15+00"));
        when(mockResultSet.next()).thenReturn(true).thenReturn(false);
        doNothing().when(mockResultSet).close();

        /* Mock java.sql.ResultSetMetaData:
         *      a. getColumnCount()
         *      b. getColumnTypeName(...)
         *      c. getColumnName(...)
         */
        ResultSetMetaData mockResultSetMetaData = mock(ResultSetMetaData.class);
        when(mockResultSet.getMetaData()).thenReturn(mockResultSetMetaData);
        when(mockResultSetMetaData.getColumnCount()).thenReturn(0).thenReturn(10);
        when(mockResultSetMetaData.getColumnTypeName(Mockito.anyInt()))
                .thenReturn(
                        "int4",
                        "varchar",
                        "varchar",
                        "varchar",
                        "date",
                        "date",
                        "time",
                        "timetz",
                        "timestamp",
                        "timestamptz");
        when(mockResultSetMetaData.getColumnName(Mockito.anyInt()))
                .thenReturn(
                        "id",
                        "username",
                        "password",
                        "email",
                        "spouse_dob",
                        "dob",
                        "time1",
                        "time_tz",
                        "created_on",
                        "created_on_tz");

        ActionConfiguration actionConfiguration = new ActionConfiguration();
        actionConfiguration.setBody("SELECT * FROM users WHERE id = 1");
        DatasourceConfiguration dsConfig = createDatasourceConfiguration();
        Mono<HikariDataSource> dsConnectionMono = Mono.just(mockConnectionPool);

        RedshiftPlugin.RedshiftPluginExecutor spyPluginExecutor =
                spy(new RedshiftPlugin.RedshiftPluginExecutor(new MockConnectionPoolConfig()));
        doNothing().when(spyPluginExecutor).printConnectionPoolStatus(mockConnectionPool, false);

        Mono<ActionExecutionResult> executeMono = dsConnectionMono.flatMap(
                connPool -> spyPluginExecutor.execute(connPool, dsConfig, actionConfiguration));

        StepVerifier.create(executeMono)
                .assertNext(result -> {
                    assertNotNull(result);
                    assertTrue(result.getIsExecutionSuccess());
                    assertNotNull(result.getBody());

                    final JsonNode node = ((ArrayNode) result.getBody()).get(0);
                    assertEquals("2018-12-31", node.get("dob").asText());
                    assertEquals("18:32:45", node.get("time1").asText());
                    assertEquals("12:05:06+00", node.get("time_tz").asText());
                    assertEquals("2018-11-30T20:45:15Z", node.get("created_on").asText());
                    assertEquals(
                            "2018-11-30T19:45:15Z", node.get("created_on_tz").asText());
                    assertTrue(node.get("spouse_dob").isNull());
                    assertArrayEquals(
                            new String[] {
                                "id",
                                "username",
                                "password",
                                "email",
                                "spouse_dob",
                                "dob",
                                "time1",
                                "time_tz",
                                "created_on",
                                "created_on_tz",
                            },
                            new ObjectMapper()
                                    .convertValue(node, LinkedHashMap.class)
                                    .keySet()
                                    .toArray());

                    /*
                     * - RequestParamDTO object only have attributes configProperty and value at this point.
                     * - The other two RequestParamDTO attributes - label and type are null at this point.
                     */
                    List<RequestParamDTO> expectedRequestParams = new ArrayList<>();
                    expectedRequestParams.add(new RequestParamDTO(
                            ACTION_CONFIGURATION_BODY, actionConfiguration.getBody(), null, null, null));
                    assertEquals(result.getRequest().getRequestParams().toString(), expectedRequestParams.toString());
                })
                .verifyComplete();
    }

    /* 1. CREATE TABLE users (
     *      id INTEGER PRIMARY KEY IDENTITY(1,1),
     *      username VARCHAR (50) UNIQUE NOT NULL,
     *      password VARCHAR (50) NOT NULL,
     *    );
     * 2. CREATE TABLE possessions(
     *      id serial PRIMARY KEY,
     *      title VARCHAR (50) NOT NULL,
     *      user_id int NOT NULL,
     *      constraint user_fk foreign key (user_id) references users(id)
     *    );
     * 3. CREATE TABLE campus(
     *      id timestamptz default now(),
     *      name timestamptz default now()
     *    );
     * 4. Run TABLES_QUERY
     * 5. Run KEYS_QUERY_PRIMARY_KEY
     * 6. Run KEYS_QUERY_FOREIGN_KEY
     */
    @Test
    public void testStructure() throws SQLException {

        /* Mock Hikari connection pool object:
         *      a. isClosed()
         *      b. isRunning()
         */
        HikariDataSource mockConnectionPool = mock(HikariDataSource.class);
        when(mockConnectionPool.isClosed()).thenReturn(false);
        when(mockConnectionPool.isRunning()).thenReturn(true);

        /* Mock java.sql.Connection:
         *      a. isClosed()
         *      b. isValid()
         * Also, return mock connection object from mock connection pool
         */
        Connection mockConnection = mock(Connection.class);
        when(mockConnection.isClosed()).thenReturn(false);
        when(mockConnection.isValid(Mockito.anyInt())).thenReturn(true);
        when(mockConnectionPool.getConnection()).thenReturn(mockConnection);

        /* Mock java.sql.Statement:
         *      a. execute(...)
         *      b. close()
         */
        Statement mockStatement = mock(Statement.class);
        when(mockConnection.createStatement()).thenReturn(mockStatement);
        when(mockStatement.execute(any())).thenReturn(true);
        doNothing().when(mockStatement).close();

        /* Mock java.sql.ResultSet:
         *      d. getString(...)
         *      d. next()
         *      e. close()
         */
        ResultSet mockResultSet = mock(ResultSet.class);
        when(mockStatement.executeQuery(Mockito.anyString())).thenReturn(mockResultSet, mockResultSet, mockResultSet);
        when(mockResultSet.next())
                .thenReturn(true, true, true, true, true, true, true, true, false) // TABLES_QUERY
                .thenReturn(true, true, false) // KEYS_QUERY_PRIMARY_KEY
                .thenReturn(true, false); // KEYS_QUERY_FOREIGN_KEY
        when(mockResultSet.getString("kind")).thenReturn("r", "r", "r", "r", "r", "r", "r", "r"); // TABLES_QUERY
        when(mockResultSet.getString("schema_name"))
                .thenReturn(
                        "public", "public", "public", "public", "public", "public", "public", "public"); // TABLES_QUERY
        when(mockResultSet.getString("table_name"))
                .thenReturn(
                        "campus",
                        "campus",
                        "possessions",
                        "possessions",
                        "possessions",
                        "users",
                        "users",
                        "users"); // TABLES_QUERY
        when(mockResultSet.getString("name"))
                .thenReturn("id", "name", "id", "title", "user_id", "id", "username", "password"); // TABLES_QUERY
        when(mockResultSet.getString("column_type"))
                .thenReturn(
                        "timestamptz",
                        "timestamptz",
                        "int4",
                        "varchar",
                        "int4",
                        "int4",
                        "varchar",
                        "varchar"); // TABLES_QUERY
        when(mockResultSet.getString("default_expr"))
                .thenReturn(
                        "now()",
                        "now()",
                        null,
                        null,
                        null,
                        "\"identity\"" + "(101507, 0, '1,1'::text)",
                        null,
                        null); // TABLES_QUERY
        when(mockResultSet.getString("constraint_name"))
                .thenReturn("possessions_pkey", "users_pkey") // KEYS_QUERY_PRIMARY_KEY
                .thenReturn("user_fk"); // KEYS_QUERY_FOREIGN_KEY
        when(mockResultSet.getString("constraint_type"))
                .thenReturn("p", "p") // KEYS_QUERY_PRIMARY_KEY
                .thenReturn("f"); // KEYS_QUERY_FOREIGN_KEY
        when(mockResultSet.getString("self_schema"))
                .thenReturn("public", "public") // KEYS_QUERY_PRIMARY_KEY
                .thenReturn("public"); // KEYS_QUERY_FOREIGN_KEY
        when(mockResultSet.getString("self_table"))
                .thenReturn("possessions", "users") // KEYS_QUERY_PRIMARY_KEY
                .thenReturn("possessions"); // KEYS_QUERY_FOREIGN_KEY
        when(mockResultSet.getString("self_column"))
                .thenReturn("id", "id") // KEYS_QUERY_PRIMARY_KEY
                .thenReturn("user_id"); // KEYS_QUERY_FOREIGN_KEY
        when(mockResultSet.getString("foreign_schema")).thenReturn("public"); // KEYS_QUERY_FOREIGN_KEY
        when(mockResultSet.getString("foreign_table")).thenReturn("users"); // KEYS_QUERY_FOREIGN_KEY
        when(mockResultSet.getString("foreign_column")).thenReturn("id"); // KEYS_QUERY_FOREIGN_KEY
        doNothing().when(mockResultSet).close();

        RedshiftPlugin.RedshiftPluginExecutor spyPluginExecutor =
                spy(new RedshiftPlugin.RedshiftPluginExecutor(new MockConnectionPoolConfig()));
        doNothing().when(spyPluginExecutor).printConnectionPoolStatus(mockConnectionPool, true);

        DatasourceConfiguration dsConfig = createDatasourceConfiguration();
        Mono<HikariDataSource> dsConnectionMono = Mono.just(mockConnectionPool);
        Mono<DatasourceStructure> structureMono =
                dsConnectionMono.flatMap(connectionPool -> spyPluginExecutor.getStructure(connectionPool, dsConfig));

        StepVerifier.create(structureMono)
                .assertNext(structure -> {
                    assertNotNull(structure);
                    assertEquals(3, structure.getTables().size());

                    final DatasourceStructure.Table campusTable =
                            structure.getTables().get(0);
                    assertEquals("public.campus", campusTable.getName());
                    assertEquals(DatasourceStructure.TableType.TABLE, campusTable.getType());
                    assertArrayEquals(
                            new DatasourceStructure.Column[] {
                                new DatasourceStructure.Column("id", "timestamptz", "now()", false),
                                new DatasourceStructure.Column("name", "timestamptz", "now()", false)
                            },
                            campusTable.getColumns().toArray());
                    assertEquals(campusTable.getKeys().size(), 0);

                    final DatasourceStructure.Table possessionsTable =
                            structure.getTables().get(1);
                    assertEquals("public.possessions", possessionsTable.getName());
                    assertEquals(DatasourceStructure.TableType.TABLE, possessionsTable.getType());
                    assertArrayEquals(
                            new DatasourceStructure.Column[] {
                                new DatasourceStructure.Column("id", "int4", null, false),
                                new DatasourceStructure.Column("title", "varchar", null, false),
                                new DatasourceStructure.Column("user_id", "int4", null, false)
                            },
                            possessionsTable.getColumns().toArray());

                    final DatasourceStructure.PrimaryKey possessionsPrimaryKey =
                            new DatasourceStructure.PrimaryKey("possessions_pkey", new ArrayList<>());
                    possessionsPrimaryKey.getColumnNames().add("id");
                    final DatasourceStructure.ForeignKey possessionsUserForeignKey =
                            new DatasourceStructure.ForeignKey("user_fk", List.of("user_id"), List.of("users.id"));
                    assertArrayEquals(
                            new DatasourceStructure.Key[] {possessionsPrimaryKey, possessionsUserForeignKey},
                            possessionsTable.getKeys().toArray());

                    assertArrayEquals(
                            new DatasourceStructure.Template[] {
                                new DatasourceStructure.Template(
                                        "SELECT", "SELECT * FROM public.\"possessions\" LIMIT 10;", true),
                                new DatasourceStructure.Template(
                                        "INSERT",
                                        "INSERT INTO public.\"possessions\" "
                                                + "(\"id\", \"title\", \"user_id\")\n  VALUES (1, '', 1);",
                                        false),
                                new DatasourceStructure.Template(
                                        "UPDATE",
                                        "UPDATE public.\"possessions\" SET\n" + "    \"id\" = 1\n"
                                                + "    \"title\" = ''\n"
                                                + "    \"user_id\" = 1\n"
                                                + "  WHERE 1 = 0; -- Specify a valid condition here. Removing the condition may update every row in the table!",
                                        false),
                                new DatasourceStructure.Template(
                                        "DELETE",
                                        "DELETE FROM public.\"possessions\"\n"
                                                + "  WHERE 1 = 0; -- Specify a valid condition here. Removing the condition may delete everything in the table!",
                                        false),
                            },
                            possessionsTable.getTemplates().toArray());

                    final DatasourceStructure.Table usersTable =
                            structure.getTables().get(2);
                    assertEquals("public.users", usersTable.getName());
                    assertEquals(DatasourceStructure.TableType.TABLE, usersTable.getType());
                    assertArrayEquals(
                            new DatasourceStructure.Column[] {
                                new DatasourceStructure.Column(
                                        "id", "int4", "\"identity\"(101507, " + "0, '1,1'::text)", true),
                                new DatasourceStructure.Column("username", "varchar", null, false),
                                new DatasourceStructure.Column("password", "varchar", null, false)
                            },
                            usersTable.getColumns().toArray());

                    final DatasourceStructure.PrimaryKey usersPrimaryKey =
                            new DatasourceStructure.PrimaryKey("users_pkey", new ArrayList<>());
                    usersPrimaryKey.getColumnNames().add("id");
                    assertArrayEquals(
                            new DatasourceStructure.Key[] {usersPrimaryKey},
                            usersTable.getKeys().toArray());

                    assertArrayEquals(
                            new DatasourceStructure.Template[] {
                                new DatasourceStructure.Template(
                                        "SELECT", "SELECT * FROM public.\"users\" LIMIT 10;", true),
                                new DatasourceStructure.Template(
                                        "INSERT",
                                        "INSERT INTO public.\"users\" (\"username\", \"password\")\n"
                                                + "  VALUES ('', '');",
                                        false),
                                new DatasourceStructure.Template(
                                        "UPDATE",
                                        "UPDATE public.\"users\" SET\n" + "    \"username\" = ''\n"
                                                + "    \"password\" = ''\n"
                                                + "  WHERE 1 = 0; -- Specify a valid condition here. Removing the condition may update every row in the table!",
                                        false),
                                new DatasourceStructure.Template(
                                        "DELETE",
                                        "DELETE FROM public.\"users\"\n"
                                                + "  WHERE 1 = 0; -- Specify a valid condition here. Removing the condition may delete everything in the table!",
                                        false),
                            },
                            usersTable.getTemplates().toArray());
                })
                .verifyComplete();
    }

    @Test
    public void testDuplicateColumnNames() throws SQLException {
        /* Mock Hikari connection pool object:
         *      a. isClosed()
         *      b. isRunning()
         */
        HikariDataSource mockConnectionPool = mock(HikariDataSource.class);
        when(mockConnectionPool.isClosed()).thenReturn(false);
        when(mockConnectionPool.isRunning()).thenReturn(true);

        /* Mock java.sql.Connection:
         *      a. isClosed()
         *      b. isValid()
         */
        Connection mockConnection = mock(Connection.class);
        when(mockConnection.isClosed()).thenReturn(false);
        when(mockConnection.isValid(Mockito.anyInt())).thenReturn(true);
        when(mockConnectionPool.getConnection()).thenReturn(mockConnection);

        Statement mockStatement = mock(Statement.class);
        when(mockConnection.createStatement()).thenReturn(mockStatement);
        when(mockStatement.execute(any())).thenReturn(true);
        doNothing().when(mockStatement).close();

        /* Mock java.sql.ResultSet:
         *      a. getObject(...)
         *      d. next()
         *      e. close()
         */
        ResultSet mockResultSet = mock(ResultSet.class);
        when(mockStatement.getResultSet()).thenReturn(mockResultSet);
        when(mockResultSet.getObject(Mockito.anyInt())).thenReturn("", 1, "", 1, "", "jill", "", "jill");
        when(mockResultSet.next()).thenReturn(true).thenReturn(false);
        doNothing().when(mockResultSet).close();

        /* Mock java.sql.ResultSetMetaData:
         *      a. getColumnCount()
         *      b. getColumnTypeName(...)
         *      c. getColumnName(...)
         */
        ResultSetMetaData mockResultSetMetaData = mock(ResultSetMetaData.class);
        when(mockResultSet.getMetaData()).thenReturn(mockResultSetMetaData);
        when(mockResultSetMetaData.getColumnCount()).thenReturn(4);
        when(mockResultSetMetaData.getColumnTypeName(Mockito.anyInt()))
                .thenReturn("int4", "int4", "varchar", "varchar");
        when(mockResultSetMetaData.getColumnName(Mockito.anyInt())).thenReturn("id", "id", "username", "username");

        ActionConfiguration actionConfiguration = new ActionConfiguration();
        actionConfiguration.setBody("SELECT id, id, username, username FROM users WHERE id = 1");
        DatasourceConfiguration dsConfig = createDatasourceConfiguration();
        Mono<HikariDataSource> dsConnectionMono = Mono.just(mockConnectionPool);

        RedshiftPlugin.RedshiftPluginExecutor spyPluginExecutor =
                spy(new RedshiftPlugin.RedshiftPluginExecutor(new MockConnectionPoolConfig()));
        doNothing().when(spyPluginExecutor).printConnectionPoolStatus(mockConnectionPool, false);

        Mono<ActionExecutionResult> executeMono = dsConnectionMono.flatMap(
                connPool -> spyPluginExecutor.execute(connPool, dsConfig, actionConfiguration));

        StepVerifier.create(executeMono)
                .assertNext(result -> {
                    assertNotNull(result);
                    assertTrue(result.getIsExecutionSuccess());
                    assertNotEquals(0, result.getMessages().size());

                    String expectedMessage = "Your Redshift query result may not have all the columns because "
                            + "duplicate column names were found for the column(s)";
                    assertTrue(result.getMessages().stream().anyMatch(message -> message.contains(expectedMessage)));

                    /*
                     * - Check if all of the duplicate column names are reported.
                     */
                    Set<String> expectedColumnNames =
                            Stream.of("id", "username").collect(Collectors.toCollection(HashSet::new));
                    Set<String> foundColumnNames = new HashSet<>();
                    result.getMessages().stream()
                            .filter(message -> message.contains(expectedMessage))
                            .forEach(message -> {
                                Arrays.stream(message.split(":")[1].split("\\.")[0].split(","))
                                        .forEach(columnName -> foundColumnNames.add(columnName.trim()));
                            });
                    assertEquals(expectedColumnNames, foundColumnNames);
                })
                .verifyComplete();
    }

    @Test
    public void testGetEndpointIdentifierForRateLimit_endpointNotPresent_ReturnsEmptyString() {
        DatasourceConfiguration dsConfig = createDatasourceConfiguration();
        // setting endpoints to empty list
        dsConfig.setEndpoints(new ArrayList());

        final Mono<String> rateLimitIdentifierMono = pluginExecutor.getEndpointIdentifierForRateLimit(dsConfig);

        StepVerifier.create(rateLimitIdentifierMono)
                .assertNext(endpointIdentifier -> {
                    assertEquals("", endpointIdentifier);
                })
                .verifyComplete();
    }

    @Test
    public void testGetEndpointIdentifierForRateLimit_HostAbsent_ReturnsEmptyString() {
        DatasourceConfiguration dsConfig = createDatasourceConfiguration();

        // Setting hostname and port
        dsConfig.getEndpoints().get(0).setHost("");
        dsConfig.getEndpoints().get(0).setPort(5439L);

        final Mono<String> endPointIdentifierMono = pluginExecutor.getEndpointIdentifierForRateLimit(dsConfig);

        StepVerifier.create(endPointIdentifierMono)
                .assertNext(endpointIdentifier -> {
                    assertEquals("", endpointIdentifier);
                })
                .verifyComplete();
    }

    @Test
    public void testGetEndpointIdentifierForRateLimit_HostAndPortPresent_ReturnsCorrectString() {
        DatasourceConfiguration dsConfig = createDatasourceConfiguration();

        // Setting hostname and port
        dsConfig.getEndpoints().get(0).setHost("localhost");
        dsConfig.getEndpoints().get(0).setPort(590L);

        final Mono<String> endPointIdentifierMono = pluginExecutor.getEndpointIdentifierForRateLimit(dsConfig);

        StepVerifier.create(endPointIdentifierMono)
                .assertNext(endpointIdentifier -> {
                    assertEquals("localhost_590", endpointIdentifier);
                })
                .verifyComplete();
    }

    @Test
    public void testGetEndpointIdentifierForRateLimit_HostPresentPortAbsent_ReturnsCorrectString() {
        DatasourceConfiguration dsConfig = createDatasourceConfiguration();

        // Setting hostname and port
        dsConfig.getEndpoints().get(0).setHost("localhost");
        dsConfig.getEndpoints().get(0).setPort(null);

        final Mono<String> endPointIdentifierMono = pluginExecutor.getEndpointIdentifierForRateLimit(dsConfig);

        StepVerifier.create(endPointIdentifierMono)
                .assertNext(endpointIdentifier -> {
                    assertEquals("localhost_5439", endpointIdentifier);
                })
                .verifyComplete();
    }
}
