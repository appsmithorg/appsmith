package com.external.plugins;

import com.appsmith.external.configurations.connectionpool.ConnectionPoolConfig;
import com.appsmith.external.datatypes.ClientDataType;
import com.appsmith.external.dtos.ExecuteActionDTO;
import com.appsmith.external.exceptions.pluginExceptions.AppsmithPluginException;
import com.appsmith.external.models.ActionConfiguration;
import com.appsmith.external.models.ActionExecutionResult;
import com.appsmith.external.models.Connection;
import com.appsmith.external.models.ConnectionContext;
import com.appsmith.external.models.DBAuth;
import com.appsmith.external.models.DatasourceConfiguration;
import com.appsmith.external.models.Endpoint;
import com.appsmith.external.models.Param;
import com.appsmith.external.models.Property;
import com.appsmith.external.models.SSLDetails;
import com.appsmith.external.models.UploadedFile;
import com.appsmith.external.services.SharedConfig;
import com.fasterxml.jackson.databind.JsonNode;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.images.builder.Transferable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

/**
 * Runs the plugin against a PostgreSQL server with TLS enabled, to cover what the plugin relies on the JDBC driver for:
 * TLS negotiation, certificate checks, password authentication over TLS, and typed parameter binding.
 *
 * <p>The server certificate is valid for {@code localhost} only. The {@code tls_client} role must present a client
 * certificate.
 */
@ExtendWith(MockitoExtension.class)
class PostgresPluginDriverTest {

    private static final String PASSWORD = "password";
    private static final String STORE_PASSWORD = "changeit";
    private static final String CLIENT_CERT_ROLE = "tls_client";

    private static final String ENABLE_TLS_SCRIPT =
            """
            set -e
            cp /tls/server.crt /tls/server.key /tls/ca.crt "$PGDATA"
            chmod 600 "$PGDATA/server.key"
            printf "ssl = on\\nssl_ca_file = 'ca.crt'\\n" >> "$PGDATA/postgresql.conf"
            sed -i '1i hostssl all tls_client all scram-sha-256 clientcert=verify-ca' "$PGDATA/pg_hba.conf"
            sed -i '2i hostnossl all tls_client all reject' "$PGDATA/pg_hba.conf"
            psql -v ON_ERROR_STOP=1 -U postgres -c "CREATE ROLE tls_client LOGIN PASSWORD 'password'"
            """;

    @TempDir
    private static Path tlsDirectory;

    private static PostgreSQLContainer<?> postgres;
    private static KeyStore keyStore;

    @Mock
    private SharedConfig sharedConfig;

    @Mock
    private ConnectionPoolConfig connectionPoolConfig;

    private PostgresPlugin.PostgresPluginExecutor pluginExecutor;

    @BeforeAll
    static void startServer() throws Exception {
        keyStore = createCertificates();

        postgres = new PostgreSQLContainer<>("postgres:alpine")
                .withUsername("postgres")
                .withPassword(PASSWORD)
                .withCopyToContainer(Transferable.of(certificatePem("server")), "/tls/server.crt")
                .withCopyToContainer(Transferable.of(privateKeyPem("server")), "/tls/server.key")
                .withCopyToContainer(Transferable.of(certificatePem("ca")), "/tls/ca.crt")
                .withCopyToContainer(Transferable.of(ENABLE_TLS_SCRIPT), "/docker-entrypoint-initdb.d/tls.sh");
        // The Testcontainers reaper removes the container when the JVM exits.
        postgres.start();
    }

    @BeforeEach
    void createExecutor() {
        when(sharedConfig.getMaxResponseSize()).thenReturn(10000);
        when(connectionPoolConfig.getMaxConnectionPoolSize()).thenReturn(Mono.just(5));
        when(connectionPoolConfig.getSocketTimeoutSeconds()).thenReturn(Mono.just(600));
        // Not @InjectMocks: the constructor reads the response size, so the stubs must exist first.
        pluginExecutor =
                new PostgresPlugin.PostgresPluginExecutor(sharedConfig, connectionPoolConfig, ObservationRegistry.NOOP);
    }

    @ParameterizedTest
    @EnumSource(
            value = SSLDetails.AuthType.class,
            names = {"DEFAULT", "PREFER", "REQUIRE"})
    void should_encryptConnection_when_serverSupportsTls(SSLDetails.AuthType sslMode) {
        // Given
        DatasourceConfiguration datasource = datasource("localhost", "postgres", sslMode);

        // When
        Mono<JsonNode> rows = queryRows(datasource, "select ssl from pg_stat_ssl where pid = pg_backend_pid()");

        // Then
        StepVerifier.create(rows)
                .assertNext(
                        body -> assertThat(body.get(0).get("ssl").asBoolean()).isTrue())
                .verifyComplete();
    }

    @ParameterizedTest
    @CsvSource({"VERIFY_CA, localhost", "VERIFY_CA, 127.0.0.1", "VERIFY_FULL, localhost"})
    void should_presentClientCertificate_when_serverCertificateIsTrusted(SSLDetails.AuthType sslMode, String host)
            throws Exception {
        // Given
        DatasourceConfiguration datasource = datasourceWithCertificates(host, sslMode, "ca");

        // When
        Mono<JsonNode> rows =
                queryRows(datasource, "select ssl, client_dn from pg_stat_ssl where pid = pg_backend_pid()");

        // Then
        StepVerifier.create(rows)
                .assertNext(body -> {
                    assertThat(body.get(0).get("ssl").asBoolean()).isTrue();
                    assertThat(body.get(0).get("client_dn").asText()).isEqualTo("/CN=client");
                })
                .verifyComplete();
    }

    @ParameterizedTest
    @EnumSource(
            value = SSLDetails.AuthType.class,
            names = {"VERIFY_CA", "VERIFY_FULL"})
    void should_refuseConnection_when_serverCertificateIsNotTrusted(SSLDetails.AuthType sslMode) throws Exception {
        // Given
        DatasourceConfiguration datasource = datasourceWithCertificates("localhost", sslMode, "other-ca");

        // When
        Mono<ConnectionContext<HikariDataSource>> connection = pluginExecutor.datasourceCreate(datasource);

        // Then
        StepVerifier.create(connection).verifyErrorSatisfies(error -> assertThat(downstreamMessage(error))
                .contains("PKIX path"));
    }

    @Test
    void should_refuseConnection_when_verifyFullAndHostnameDoesNotMatch() throws Exception {
        // Given
        DatasourceConfiguration datasource =
                datasourceWithCertificates("127.0.0.1", SSLDetails.AuthType.VERIFY_FULL, "ca");

        // When
        Mono<ConnectionContext<HikariDataSource>> connection = pluginExecutor.datasourceCreate(datasource);

        // Then
        StepVerifier.create(connection).verifyErrorSatisfies(error -> assertThat(downstreamMessage(error))
                .contains("127.0.0.1")
                .contains("could not be verified"));
    }

    @Test
    void should_refuseConnection_when_passwordIsWrong() {
        // Given
        DatasourceConfiguration datasource = datasource("localhost", "postgres", SSLDetails.AuthType.REQUIRE);
        ((DBAuth) datasource.getAuthentication()).setPassword("not-the-password");

        // When
        Mono<ConnectionContext<HikariDataSource>> connection = pluginExecutor.datasourceCreate(datasource);

        // Then
        StepVerifier.create(connection).verifyErrorSatisfies(error -> assertThat(downstreamMessage(error))
                .contains("password authentication failed for user"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.1", "-12345678901234567890.123456789", "1.50", "0.00000000000000000001"})
    void should_keepExactValue_when_numericParameterIsBound(String value) {
        // Given
        DatasourceConfiguration datasource = datasource("localhost", "postgres", SSLDetails.AuthType.DEFAULT);

        // When
        Mono<ActionExecutionResult> result = execute(
                        datasource, "select {{value}}::numeric::text as result", numberParam(value), 1)
                .single();

        // Then
        StepVerifier.create(result)
                .assertNext(execution -> {
                    assertThat(execution.getIsExecutionSuccess()).isTrue();
                    assertThat(((JsonNode) execution.getBody())
                                    .get(0)
                                    .get("result")
                                    .asText())
                            .isEqualTo(value);
                })
                .verifyComplete();
    }

    @ParameterizedTest
    @ValueSource(strings = {"1e-70000", "1e300000"})
    void should_reportOverflow_when_numericParameterIsOutOfRange(String value) {
        // Given
        DatasourceConfiguration datasource = datasource("localhost", "postgres", SSLDetails.AuthType.DEFAULT);

        // When
        Mono<ActionExecutionResult> result = execute(
                        datasource, "select {{value}}::numeric::text as result", numberParam(value), 1)
                .single();

        // Then
        StepVerifier.create(result)
                .assertNext(execution -> {
                    assertThat(execution.getIsExecutionSuccess()).isFalse();
                    assertThat(execution.getPluginErrorDetails().getDownstreamErrorMessage())
                            .startsWith("ERROR: value overflows numeric format");
                })
                .verifyComplete();
    }

    @Test
    void should_returnSameTypedValues_when_queryIsRepeatedPastThePrepareThreshold() {
        // Given
        DatasourceConfiguration datasource = datasource("localhost", "postgres", SSLDetails.AuthType.DEFAULT);
        String query =
                """
                select {{value}}::numeric as amount, 42::int8 as total, true as active, date '2026-01-31' as day,
                       timestamptz '2026-01-31 10:20:30+00' as moment, interval '1 day 2 hours' as duration,
                       array[1, 2, 3] as numbers, '{"a": 1}'::jsonb as document,
                       (select count(*) from pg_prepared_statements) as prepared""";

        // When
        Mono<List<JsonNode>> rows = execute(datasource, query, numberParam("12.5"), 8)
                .map(execution -> ((JsonNode) execution.getBody()).get(0))
                .collectList();

        // Then
        StepVerifier.create(rows)
                .assertNext(results -> {
                    assertThat(results.get(0).get("prepared").asInt()).isZero();
                    assertThat(results.get(7).get("prepared").asInt()).isEqualTo(1);
                    assertThat(results).allSatisfy(row -> {
                        assertThat(row.get("amount").decimalValue()).isEqualByComparingTo("12.5");
                        assertThat(row.get("total").asLong()).isEqualTo(42);
                        assertThat(row.get("active").asBoolean()).isTrue();
                        assertThat(row.get("day").asText()).isEqualTo("2026-01-31");
                        assertThat(row.get("moment").asText()).isEqualTo("2026-01-31T10:20:30Z");
                        assertThat(row.get("duration").asText()).isEqualTo("1 days 2 hours");
                        assertThat(row.get("numbers").toString()).isEqualTo("[1,2,3]");
                        assertThat(row.get("document").toString()).isEqualTo("{\"a\":1}");
                    });
                })
                .verifyComplete();
    }

    /** Runs the query {@code times} times, one after the other, on one connection pool. */
    private Flux<ActionExecutionResult> execute(
            DatasourceConfiguration datasource, String query, Param param, int times) {
        return Flux.usingWhen(
                pluginExecutor.datasourceCreate(datasource),
                pool -> Flux.range(0, times).concatMap(i -> {
                    // The executor rewrites the query in the action, so each run needs a new one.
                    ActionConfiguration action = new ActionConfiguration();
                    action.setBody(query);
                    action.setPluginSpecifiedTemplates(List.of(new Property("preparedStatement", "true")));
                    ExecuteActionDTO request = new ExecuteActionDTO();
                    request.setParams(new ArrayList<>(param == null ? List.of() : List.of(param)));
                    return pluginExecutor.executeParameterized(pool, request, datasource, action);
                }),
                pool -> Mono.fromRunnable(() -> pluginExecutor.datasourceDestroy(pool)));
    }

    private Mono<JsonNode> queryRows(DatasourceConfiguration datasource, String query) {
        return execute(datasource, query, null, 1).single().map(result -> {
            assertThat(result.getIsExecutionSuccess()).isTrue();
            return (JsonNode) result.getBody();
        });
    }

    private static Param numberParam(String value) {
        Param param = new Param("value", value);
        param.setClientDataType(ClientDataType.NUMBER);
        return param;
    }

    private static String downstreamMessage(Throwable error) {
        assertThat(error).isInstanceOf(AppsmithPluginException.class);
        return ((AppsmithPluginException) error).getDownstreamErrorMessage();
    }

    private static DatasourceConfiguration datasource(String host, String role, SSLDetails.AuthType sslMode) {
        DBAuth auth = new DBAuth();
        auth.setAuthType(DBAuth.Type.USERNAME_PASSWORD);
        auth.setUsername(role);
        auth.setPassword(PASSWORD);
        auth.setDatabaseName("postgres");

        Endpoint endpoint = new Endpoint();
        endpoint.setHost(host);
        endpoint.setPort(postgres.getMappedPort(5432).longValue());

        SSLDetails ssl = new SSLDetails();
        ssl.setAuthType(sslMode);
        Connection connection = new Connection();
        connection.setMode(Connection.Mode.READ_WRITE);
        connection.setSsl(ssl);

        DatasourceConfiguration datasource = new DatasourceConfiguration();
        datasource.setAuthentication(auth);
        datasource.setEndpoints(List.of(endpoint));
        datasource.setConnection(connection);
        return datasource;
    }

    private static DatasourceConfiguration datasourceWithCertificates(
            String host, SSLDetails.AuthType sslMode, String trustedCa) throws Exception {
        DatasourceConfiguration datasource = datasource(host, CLIENT_CERT_ROLE, sslMode);
        SSLDetails ssl = datasource.getConnection().getSsl();
        ssl.setClientCACertificateFile(uploadedFile(certificatePem("client")));
        ssl.setClientKeyCertificateFile(uploadedFile(privateKeyPem("client")));
        ssl.setServerCACertificateFile(uploadedFile(certificatePem(trustedCa)));
        return datasource;
    }

    private static UploadedFile uploadedFile(String content) {
        return new UploadedFile(
                "file.pem", Base64.getEncoder().encodeToString(content.getBytes(StandardCharsets.UTF_8)));
    }

    /** Creates two unrelated CAs, plus a server and a client certificate that {@code ca} signs. */
    private static KeyStore createCertificates() throws Exception {
        Path file = tlsDirectory.resolve("certificates.p12");
        keytool(file, "ca", "-ext", "bc:c=ca:true");
        keytool(file, "other-ca", "-ext", "bc:c=ca:true");
        keytool(file, "server", "-signer", "ca", "-ext", "san=dns:localhost");
        keytool(file, "client", "-signer", "ca");

        KeyStore store = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(file)) {
            store.load(in, STORE_PASSWORD.toCharArray());
        }
        return store;
    }

    private static void keytool(Path file, String alias, String... options) throws Exception {
        List<String> command = new ArrayList<>(List.of(
                Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                "-genkeypair",
                "-alias",
                alias,
                "-dname",
                "CN=" + alias,
                "-keyalg",
                "RSA",
                "-keysize",
                "2048",
                "-validity",
                "2",
                "-storetype",
                "PKCS12",
                "-storepass",
                STORE_PASSWORD,
                "-keystore",
                file.toString()));
        command.addAll(List.of(options));

        // Output goes to a file because reading it from the process would block past the timeout if keytool hangs.
        Path output = tlsDirectory.resolve("keytool.log");
        Process process = new ProcessBuilder(command)
                .redirectErrorStream(true)
                .redirectOutput(output.toFile())
                .start();
        boolean finished = process.waitFor(60, TimeUnit.SECONDS);
        if (!finished) {
            process.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
        }
        assertThat(finished)
                .as("keytool finished: %s", Files.readString(output))
                .isTrue();
        assertThat(process.exitValue()).as(Files.readString(output)).isZero();
    }

    private static String certificatePem(String alias) throws Exception {
        return pem("CERTIFICATE", keyStore.getCertificate(alias).getEncoded());
    }

    private static String privateKeyPem(String alias) throws Exception {
        return pem(
                "PRIVATE KEY",
                keyStore.getKey(alias, STORE_PASSWORD.toCharArray()).getEncoded());
    }

    private static String pem(String type, byte[] content) {
        return "-----BEGIN " + type + "-----\n"
                + Base64.getMimeEncoder(64, new byte[] {'\n'}).encodeToString(content)
                + "\n-----END " + type + "-----\n";
    }
}
