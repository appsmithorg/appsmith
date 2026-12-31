package com.external.plugins;

import com.appsmith.external.exceptions.pluginExceptions.AppsmithPluginError;
import com.appsmith.external.exceptions.pluginExceptions.AppsmithPluginException;
import com.appsmith.external.models.DBAuth;
import com.appsmith.external.models.DatasourceConfiguration;
import com.appsmith.external.models.Property;
import com.external.plugins.exceptions.FirestoreErrorMessages;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.auth.oauth2.ServiceAccountCredentials;
import com.google.cloud.firestore.Firestore;
import com.google.common.base.Ticker;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The Service account credentials field accepts only the JSON key of a Google service account. The plugin builds the
 * credentials from the key's email, private key and key ID, and from nothing else in the JSON.
 *
 * <p>The credential JSON never leaves the test: a rejected key never reaches a client, and an accepted key's client
 * sends no request.
 */
@DisplayName("GHSA-5vx7-2gw6-9wwp")
class FirestoreServiceAccountCredentialsTest {

    private static final String UNSUPPORTED_CREDENTIAL_TYPE_MESSAGE =
            FirestoreErrorMessages.DS_UNSUPPORTED_CREDENTIAL_TYPE_ERROR_MSG;

    private static final String NON_GOOGLE_ENDPOINT_MESSAGE = FirestoreErrorMessages.DS_NON_GOOGLE_ENDPOINT_ERROR_MSG;

    private static final String GOOGLE_TOKEN_URI = "https://oauth2.googleapis.com/token";

    private static final String PRIVATE_KEY_PEM = generatePrivateKeyPem();

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private final FirestoreClientCache clientCache =
            new FirestoreClientCache(10, Duration.ofMinutes(10), Ticker.systemTicker());

    private final FirestorePlugin.FirestorePluginExecutor pluginExecutor =
            new FirestorePlugin.FirestorePluginExecutor(clientCache);

    private final List<Firestore> createdClients = new ArrayList<>();

    @AfterEach
    void shutDownClients() {
        createdClients.forEach(FirestoreClientCache::shutDown);
    }

    static Stream<Arguments> otherCredentialTypes() {
        return Stream.of(
                Arguments.of(
                        "authorized_user",
                        json(Map.of(
                                "type", "authorized_user",
                                "client_id", "client-id",
                                "client_secret", "client-secret",
                                "refresh_token", "refresh-token"))),
                Arguments.of(
                        "external_account",
                        json(Map.of(
                                "type", "external_account",
                                "audience", "//iam.googleapis.com/projects/1/locations/global/workloadIdentityPools/p",
                                "subject_token_type", "urn:ietf:params:oauth:token-type:jwt",
                                "token_url", "https://sts.googleapis.com/v1/token",
                                "credential_source", Map.of("file", "/nonexistent/appsmith-test-source")))),
                Arguments.of(
                        "external_account_authorized_user",
                        json(Map.of(
                                "type", "external_account_authorized_user",
                                "audience", "//iam.googleapis.com/locations/global/workforcePools/p/providers/q",
                                "client_id", "client-id",
                                "client_secret", "client-secret",
                                "refresh_token", "refresh-token",
                                "token_url", "https://sts.googleapis.com/v1/oauthtoken"))),
                Arguments.of(
                        "gdch_service_account",
                        json(Map.of(
                                "type", "gdch_service_account",
                                "format_version", "1",
                                "project", "example-project",
                                "private_key_id", "key-id",
                                "private_key", PRIVATE_KEY_PEM,
                                "name", "service-identity",
                                "ca_cert_path", "/nonexistent/appsmith-test-ca-cert",
                                "token_uri", "https://service-identity.example.invalid/authenticate"))),
                Arguments.of(
                        "impersonated_service_account",
                        json(Map.of(
                                "type",
                                "impersonated_service_account",
                                "service_account_impersonation_url",
                                "https://iamcredentials.googleapis.com/v1/projects/-/serviceAccounts/"
                                        + "sa@example-project.iam.gserviceaccount.com:generateAccessToken",
                                "source_credentials",
                                Map.of(
                                        "type", "authorized_user",
                                        "client_id", "client-id",
                                        "client_secret", "client-secret",
                                        "refresh_token", "refresh-token")))),
                Arguments.of(
                        "service account key with another type",
                        json(serviceAccountKey(key -> key.put("type", "Service_Account")))),
                Arguments.of("service account key without a type", json(serviceAccountKey(key -> key.remove("type")))),
                Arguments.of("an empty JSON object", "{}"));
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @MethodSource("otherCredentialTypes")
    void should_reportUnsupportedCredentials_when_credentialTypeIsNotServiceAccount(String name, String credentials) {
        // Given
        DatasourceConfiguration datasourceConfiguration = datasourceConfiguration(credentials);

        // When
        var invalids = pluginExecutor.validateDatasource(datasourceConfiguration);

        // Then
        assertThat(invalids).containsExactly(UNSUPPORTED_CREDENTIAL_TYPE_MESSAGE);
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @MethodSource("otherCredentialTypes")
    void should_rejectDatasourceCreation_when_credentialTypeIsNotServiceAccount(String name, String credentials) {
        // Given
        DatasourceConfiguration datasourceConfiguration = datasourceConfiguration(credentials);

        // When
        var result = pluginExecutor.datasourceCreate(datasourceConfiguration).doOnNext(createdClients::add);

        // Then
        expectArgumentError(result, UNSUPPORTED_CREDENTIAL_TYPE_MESSAGE);
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @MethodSource("otherCredentialTypes")
    void should_rejectDatasourceTest_when_credentialTypeIsNotServiceAccount(String name, String credentials) {
        // Given
        DatasourceConfiguration datasourceConfiguration = datasourceConfiguration(credentials);

        // When
        var result = pluginExecutor.testDatasource(datasourceConfiguration);

        // Then
        expectArgumentError(result, UNSUPPORTED_CREDENTIAL_TYPE_MESSAGE);
    }

    @Test
    void should_sendNoRequest_when_testedCredentialTypeIsNotServiceAccount() throws IOException {
        // Given
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
        server.createContext("/", exchange -> {
            requests.incrementAndGet();
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });
        server.start();
        String serverUrl = "http://127.0.0.1:" + server.getAddress().getPort();

        try {
            // When
            var result = pluginExecutor.testDatasource(datasourceConfiguration(externalAccountKey(serverUrl)));

            // Then
            StepVerifier.create(result)
                    .expectErrorSatisfies(error -> assertThat(error)
                            .isInstanceOf(AppsmithPluginException.class)
                            .hasMessage(UNSUPPORTED_CREDENTIAL_TYPE_MESSAGE))
                    .verify(Duration.ofSeconds(30));
            assertThat(requests).hasValue(0);
        } finally {
            server.stop(0);
        }
    }

    static Stream<Arguments> keysWithNonGoogleEndpoints() {
        return Stream.of(
                Arguments.of(
                        "token URI on another host",
                        json(serviceAccountKey(key -> key.put("token_uri", "https://example.invalid/token")))),
                Arguments.of(
                        "token URI on a host that ends like Google's",
                        json(serviceAccountKey(
                                key -> key.put("token_uri", "https://oauth2.googleapis.com.example.invalid/token")))),
                Arguments.of(
                        "token URI over plain HTTP",
                        json(serviceAccountKey(key -> key.put("token_uri", "http://oauth2.googleapis.com/token")))),
                Arguments.of(
                        "another universe domain",
                        json(serviceAccountKey(key -> key.put("universe_domain", "example.invalid")))));
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @MethodSource("keysWithNonGoogleEndpoints")
    void should_reportNonGoogleEndpoint_when_serviceAccountKeyNamesNonGoogleEndpoint(String name, String credentials) {
        // Given
        DatasourceConfiguration datasourceConfiguration = datasourceConfiguration(credentials);

        // When
        var invalids = pluginExecutor.validateDatasource(datasourceConfiguration);

        // Then
        assertThat(invalids).containsExactly(NON_GOOGLE_ENDPOINT_MESSAGE);
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @MethodSource("keysWithNonGoogleEndpoints")
    void should_rejectDatasourceCreation_when_serviceAccountKeyNamesNonGoogleEndpoint(String name, String credentials) {
        // Given
        DatasourceConfiguration datasourceConfiguration = datasourceConfiguration(credentials);

        // When
        var result = pluginExecutor.datasourceCreate(datasourceConfiguration).doOnNext(createdClients::add);

        // Then
        expectArgumentError(result, NON_GOOGLE_ENDPOINT_MESSAGE);
    }

    static Stream<Arguments> unreadableCredentials() {
        return Stream.of(
                Arguments.of("text that is not JSON", "not a key"),
                Arguments.of("a JSON array", "[]"),
                Arguments.of("a key without client_email", json(serviceAccountKey(key -> key.remove("client_email")))),
                Arguments.of("a key without private_key", json(serviceAccountKey(key -> key.remove("private_key")))),
                Arguments.of(
                        "a key without private_key_id", json(serviceAccountKey(key -> key.remove("private_key_id")))),
                Arguments.of(
                        "a key whose private_key is not a key",
                        json(serviceAccountKey(key -> key.put("private_key", "not a key")))));
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @MethodSource("unreadableCredentials")
    void should_reportInvalidCredentials_when_serviceAccountKeyCannotBeRead(String name, String credentials) {
        // Given
        DatasourceConfiguration datasourceConfiguration = datasourceConfiguration(credentials);

        // When
        var invalids = pluginExecutor.validateDatasource(datasourceConfiguration);

        // Then
        assertThat(invalids)
                .containsExactly(FirestoreErrorMessages.DS_VALIDATION_FAILED_FOR_SERVICE_ACC_CREDENTIALS_ERROR_MSG);
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @MethodSource("unreadableCredentials")
    void should_rejectDatasourceCreation_when_serviceAccountKeyCannotBeRead(String name, String credentials) {
        // Given
        DatasourceConfiguration datasourceConfiguration = datasourceConfiguration(credentials);

        // When
        var result = pluginExecutor.datasourceCreate(datasourceConfiguration).doOnNext(createdClients::add);

        // Then: the error carries the fixed message and no text from the key or the loader.
        expectArgumentError(result, FirestoreErrorMessages.DS_VALIDATION_FAILED_FOR_SERVICE_ACC_CREDENTIALS_ERROR_MSG);
    }

    static Stream<Arguments> validServiceAccountKeys() {
        return Stream.of(
                Arguments.of("key as Google Cloud provides it", json(serviceAccountKey(key -> {}))),
                Arguments.of("key without token_uri", json(serviceAccountKey(key -> key.remove("token_uri")))),
                Arguments.of(
                        "key with the older Google token URI",
                        json(serviceAccountKey(
                                key -> key.put("token_uri", "https://accounts.google.com/o/oauth2/token")))),
                Arguments.of(
                        "key with the Google universe domain",
                        json(serviceAccountKey(key -> key.put("universe_domain", "googleapis.com")))),
                Arguments.of(
                        "key from another project",
                        json(serviceAccountKey(key -> key.put("project_id", "another-project")))),
                Arguments.of(
                        "key pasted with line breaks inside the private key",
                        json(serviceAccountKey(key -> {})).replace("\\n", "\n")),
                Arguments.of(
                        "key with Windows line breaks inside the private key",
                        json(serviceAccountKey(key -> {})).replace("\\n", "\\r\\n")),
                Arguments.of(
                        "key with a repeated type field",
                        json(serviceAccountKey(key -> {})).replaceFirst("\\{", "{\"type\": \"external_account\", ")),
                Arguments.of(
                        "key with a repeated token_uri field",
                        json(serviceAccountKey(key -> {}))
                                .replaceFirst("\\{", "{\"token_uri\": \"https://example.invalid/token\", ")),
                Arguments.of("key with fields of other credential types", json(serviceAccountKey(key -> {
                    key.put("credential_source", Map.of("file", "/nonexistent/appsmith-test-source"));
                    key.put("quota_project_id", "another-project");
                }))));
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @MethodSource("validServiceAccountKeys")
    void should_buildServiceAccountCredentialsFromKey_when_keyIsValid(String name, String credentials) {
        // Given
        DatasourceConfiguration datasourceConfiguration = datasourceConfiguration(credentials);

        // When
        var invalids = pluginExecutor.validateDatasource(datasourceConfiguration);
        var result = pluginExecutor.datasourceCreate(datasourceConfiguration);

        // Then
        assertThat(invalids).isEmpty();
        StepVerifier.create(result)
                .assertNext(firestore -> {
                    createdClients.add(firestore);
                    assertThat(firestore.getOptions().getProjectId()).isEqualTo("example-project");
                    assertThat(firestore.getOptions().getCredentials())
                            .isInstanceOfSatisfying(ServiceAccountCredentials.class, serviceAccount -> {
                                assertThat(serviceAccount.getClientEmail())
                                        .isEqualTo("sa@example-project.iam.gserviceaccount.com");
                                assertThat(serviceAccount.getPrivateKeyId()).isEqualTo("key-id");
                                assertThat(serviceAccount.getTokenServerUri()).isEqualTo(URI.create(GOOGLE_TOKEN_URI));
                                assertThat(universeDomainOf(serviceAccount)).isEqualTo("googleapis.com");
                                assertThat(serviceAccount.getQuotaProjectId()).isNull();
                            });
                })
                .verifyComplete();
    }

    @Test
    void should_useNamedDatabase_when_keyIsValidAndDatabaseIdIsSet() {
        // Given
        String databaseId = "my-db";
        DatasourceConfiguration datasourceConfiguration = datasourceConfiguration(json(serviceAccountKey(key -> {})));
        datasourceConfiguration.setProperties(List.of(new Property("Database ID", databaseId)));

        // When
        var result = pluginExecutor.datasourceCreate(datasourceConfiguration);

        // Then
        StepVerifier.create(result)
                .assertNext(firestore -> {
                    createdClients.add(firestore);
                    assertThat(firestore.getOptions().getDatabaseId()).isEqualTo(databaseId);
                    assertThat(firestore.getOptions().getCredentials()).isInstanceOf(ServiceAccountCredentials.class);
                })
                .verifyComplete();
    }

    // A caller that creates a client keeps it in createdClients, so that a client created by mistake is shut down.
    private static void expectArgumentError(Mono<?> result, String expectedMessage) {
        StepVerifier.create(result)
                .expectErrorSatisfies(error -> {
                    assertThat(error).isInstanceOf(AppsmithPluginException.class);
                    AppsmithPluginException pluginException = (AppsmithPluginException) error;
                    assertThat(pluginException.getError())
                            .isEqualTo(AppsmithPluginError.PLUGIN_DATASOURCE_ARGUMENT_ERROR);
                    assertThat(pluginException.getMessage()).isEqualTo(expectedMessage);
                    assertThat(pluginException.getDownstreamErrorMessage()).isNull();
                })
                .verify(Duration.ofSeconds(10));
    }

    private static String universeDomainOf(ServiceAccountCredentials credentials) {
        try {
            return credentials.getUniverseDomain();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static DatasourceConfiguration datasourceConfiguration(String credentials) {
        DBAuth authentication = new DBAuth();
        authentication.setUsername("example-project");
        authentication.setPassword(credentials);
        DatasourceConfiguration datasourceConfiguration = new DatasourceConfiguration();
        datasourceConfiguration.setAuthentication(authentication);
        return datasourceConfiguration;
    }

    /** A synthetic service account key in the shape that Google Cloud provides. */
    private static Map<String, Object> serviceAccountKey(Consumer<Map<String, Object>> change) {
        Map<String, Object> key = new LinkedHashMap<>();
        key.put("type", "service_account");
        key.put("project_id", "example-project");
        key.put("private_key_id", "key-id");
        key.put("private_key", PRIVATE_KEY_PEM);
        key.put("client_email", "sa@example-project.iam.gserviceaccount.com");
        key.put("client_id", "1234567890");
        key.put("auth_uri", "https://accounts.google.com/o/oauth2/auth");
        key.put("token_uri", GOOGLE_TOKEN_URI);
        key.put("auth_provider_x509_cert_url", "https://www.googleapis.com/oauth2/v1/certs");
        key.put(
                "client_x509_cert_url",
                "https://www.googleapis.com/robot/v1/metadata/x509/sa%40example-project.iam.gserviceaccount.com");
        key.put("universe_domain", "googleapis.com");
        change.accept(key);
        return key;
    }

    /** An external_account key. */
    private static String externalAccountKey(String sourceUrl) {
        return json(Map.of(
                "type", "external_account",
                "audience", "//iam.googleapis.com/projects/1/locations/global/workloadIdentityPools/p",
                "subject_token_type", "urn:ietf:params:oauth:token-type:jwt",
                "token_url", "https://sts.googleapis.com/v1/token",
                "credential_source", Map.of("url", sourceUrl + "/subject-token")));
    }

    private static String json(Map<String, ?> value) {
        try {
            return OBJECT_MAPPER.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String generatePrivateKeyPem() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            return "-----BEGIN PRIVATE KEY-----\n"
                    + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.UTF_8))
                            .encodeToString(
                                    generator.generateKeyPair().getPrivate().getEncoded())
                    + "\n-----END PRIVATE KEY-----\n";
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
