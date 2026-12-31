package com.external.plugins;

import com.appsmith.external.constants.Authentication;
import com.appsmith.external.exceptions.pluginExceptions.AppsmithPluginError;
import com.appsmith.external.exceptions.pluginExceptions.AppsmithPluginException;
import com.appsmith.external.models.AuthenticationDTO;
import com.appsmith.external.models.BasicAuth;
import com.appsmith.external.models.DBAuth;
import com.appsmith.external.models.DatasourceConfiguration;
import com.appsmith.external.models.DatasourceTestResult;
import com.appsmith.external.models.Property;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.identity.spi.AwsCredentialsIdentity;
import software.amazon.awssdk.services.lambda.LambdaClient;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;

import static com.external.plugins.AwsLambdaPlugin.AwsLambdaPluginExecutor.INSTANCE_ROLE_ON_CLOUD_HOSTING_MESSAGE;
import static com.external.plugins.AwsLambdaPlugin.AwsLambdaPluginExecutor.INVALID_AUTHENTICATION_TYPE_MESSAGE;
import static com.external.plugins.AwsLambdaPlugin.AwsLambdaPluginExecutor.INVALID_REGION_MESSAGE;
import static com.external.plugins.AwsLambdaPlugin.AwsLambdaPluginExecutor.MISSING_ACCESS_KEY_MESSAGE;
import static com.external.plugins.AwsLambdaPlugin.AwsLambdaPluginExecutor.MISSING_SECRET_KEY_MESSAGE;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * The AWS Lambda datasource builds a client only for a supported authentication setting: {@code accessKey} with both
 * keys, or {@code instanceRole} on an instance that is not cloud-hosted. Any other setting is refused before a client
 * exists, so it sends no request.
 *
 * <p>The request tests send ListFunctions to a local stand-in for Lambda, set through the SDK's {@code aws.endpointUrl}
 * system property. The server's own AWS identity is the one the SDK default chain finds in the {@code aws.accessKeyId}
 * and {@code aws.secretAccessKey} system properties. The tests expect no {@code AWS_ENDPOINT_URL_LAMBDA} or
 * {@code AWS_IGNORE_CONFIGURED_ENDPOINT_URLS} in the environment.
 */
@DisplayName("GHSA-27f3-gh3r-6jpf")
class AwsLambdaPluginAuthenticationTest {

    private static final String SERVER_ACCESS_KEY_ID = "server-identity-access-key";
    private static final String DATASOURCE_ACCESS_KEY_ID = "test-access-key";
    private static final String DATASOURCE_SECRET_KEY = "test-secret-key";
    private static final List<String> AWS_PROPERTIES = List.of(
            "aws.accessKeyId", "aws.secretAccessKey", "aws.sessionToken", "aws.endpointUrl", "aws.endpointUrlLambda");

    private final Map<String, String> savedProperties = new HashMap<>();

    @BeforeEach
    void isolateAwsProperties() {
        for (String key : AWS_PROPERTIES) {
            savedProperties.put(key, System.getProperty(key));
            System.clearProperty(key);
        }
    }

    @AfterEach
    void restoreAwsProperties() {
        savedProperties.forEach((key, value) -> {
            if (value == null) {
                System.clearProperty(key);
            } else {
                System.setProperty(key, value);
            }
        });
    }

    @ParameterizedTest(name = "[{index}] \"{0}\"")
    @MethodSource("unsupportedAuthenticationTypes")
    void should_rejectDatasourceCreation_when_authenticationTypeIsNotSupported(String authenticationType) {
        // Given
        DatasourceConfiguration configuration =
                datasourceConfiguration(authenticationType, DATASOURCE_ACCESS_KEY_ID, DATASOURCE_SECRET_KEY);

        // When
        Mono<LambdaClient> client = selfHosted().datasourceCreate(configuration);

        // Then
        expectArgumentError(client, INVALID_AUTHENTICATION_TYPE_MESSAGE);
    }

    @Test
    void should_rejectDatasourceCreation_when_instanceRoleIsUsedOnCloudHosting() {
        // Given
        DatasourceConfiguration configuration = datasourceConfiguration("instanceRole", null, null);

        // When
        Mono<LambdaClient> client = cloudHosted().datasourceCreate(configuration);

        // Then
        expectArgumentError(client, INSTANCE_ROLE_ON_CLOUD_HOSTING_MESSAGE);
    }

    @ParameterizedTest(name = "[{index}] {2}")
    @MethodSource("accessKeysWithMissingValue")
    void should_rejectDatasourceCreation_when_accessKeyCredentialsAreMissing(
            String accessKey, String secretKey, String expectedMessage) {
        // Given
        DatasourceConfiguration configuration = datasourceConfiguration("accessKey", accessKey, secretKey);

        // When
        Mono<LambdaClient> client = selfHosted().datasourceCreate(configuration);

        // Then
        expectArgumentError(client, expectedMessage);
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @MethodSource("missingOrNonDbAuthAuthentications")
    void should_rejectDatasourceCreation_when_authenticationIsMissingOrNotDbAuth(
            String description, AuthenticationDTO authentication) {
        // Given
        DatasourceConfiguration configuration = datasourceConfiguration(authentication);

        // When
        Mono<LambdaClient> client = selfHosted().datasourceCreate(configuration);

        // Then
        expectArgumentError(client, INVALID_AUTHENTICATION_TYPE_MESSAGE);
    }

    @Test
    void should_rejectDatasourceCreation_when_datasourceConfigurationIsMissing() {
        // Given
        DatasourceConfiguration configuration = null;

        // When
        Mono<LambdaClient> client = selfHosted().datasourceCreate(configuration);

        // Then
        expectArgumentError(client, INVALID_AUTHENTICATION_TYPE_MESSAGE);
    }

    @ParameterizedTest(name = "[{index}] \"{0}\", cloud hosting {1}")
    @MethodSource("unsupportedAuthenticationTypesOnEachHosting")
    void should_reportInvalidAuthenticationType_when_authenticationTypeIsNotSupported(
            String authenticationType, boolean cloudHosting) {
        // Given
        DatasourceConfiguration configuration =
                datasourceConfiguration(authenticationType, DATASOURCE_ACCESS_KEY_ID, DATASOURCE_SECRET_KEY);

        // When
        var invalids = executor(cloudHosting).validateDatasource(configuration);

        // Then
        assertThat(invalids).containsExactly(INVALID_AUTHENTICATION_TYPE_MESSAGE);
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @MethodSource("missingOrNonDbAuthAuthentications")
    void should_reportInvalidAuthenticationType_when_authenticationIsMissingOrNotDbAuth(
            String description, AuthenticationDTO authentication) {
        // Given
        DatasourceConfiguration configuration = datasourceConfiguration(authentication);

        // When
        var invalids = selfHosted().validateDatasource(configuration);

        // Then
        assertThat(invalids).containsExactly(INVALID_AUTHENTICATION_TYPE_MESSAGE);
    }

    @Test
    void should_reportRegionAndAuthenticationTypeProblems_when_bothAreInvalid() {
        // Given
        DBAuth authentication = new DBAuth();
        authentication.setAuthenticationType(null);
        DatasourceConfiguration configuration = datasourceConfiguration(authentication, "not a region");

        // When
        var invalids = selfHosted().validateDatasource(configuration);

        // Then
        assertThat(invalids).containsExactlyInAnyOrder(INVALID_AUTHENTICATION_TYPE_MESSAGE, INVALID_REGION_MESSAGE);
    }

    @Test
    void should_reportInstanceRoleNotSupported_when_cloudHostingIsEnabled() {
        // Given
        DatasourceConfiguration configuration = datasourceConfiguration("instanceRole", null, null);

        // When
        var invalids = cloudHosted().validateDatasource(configuration);

        // Then
        assertThat(invalids).containsExactly(INSTANCE_ROLE_ON_CLOUD_HOSTING_MESSAGE);
    }

    @Test
    void should_reportNoInvalids_when_instanceRoleIsUsedOnSelfHosted() {
        // Given
        DatasourceConfiguration configuration = datasourceConfiguration("instanceRole", null, null);

        // When
        var invalids = selfHosted().validateDatasource(configuration);

        // Then
        assertThat(invalids).isEmpty();
    }

    @Test
    void should_useStaticCredentials_when_accessKeyIsUsedOnCloudHosting() {
        // Given
        DatasourceConfiguration configuration =
                datasourceConfiguration("accessKey", DATASOURCE_ACCESS_KEY_ID, DATASOURCE_SECRET_KEY);

        // When
        Mono<LambdaClient> client = cloudHosted().datasourceCreate(configuration);

        // Then
        StepVerifier.create(client)
                .assertNext(created -> {
                    try (created) {
                        AwsCredentialsIdentity credentials = created.serviceClientConfiguration()
                                .credentialsProvider()
                                .resolveIdentity()
                                .join();
                        assertThat(credentials.accessKeyId()).isEqualTo(DATASOURCE_ACCESS_KEY_ID);
                        assertThat(credentials.secretAccessKey()).isEqualTo(DATASOURCE_SECRET_KEY);
                    }
                })
                .verifyComplete();
    }

    @Test
    void should_useDefaultCredentialChain_when_instanceRoleIsUsedOnSelfHosted() {
        // Given
        DatasourceConfiguration configuration = datasourceConfiguration("instanceRole", null, null);

        // When
        Mono<LambdaClient> client = selfHosted().datasourceCreate(configuration);

        // Then
        StepVerifier.create(client)
                .assertNext(created -> {
                    try (created) {
                        assertThat(created.serviceClientConfiguration().credentialsProvider())
                                .isInstanceOf(DefaultCredentialsProvider.class);
                    }
                })
                .verifyComplete();
    }

    @ParameterizedTest(name = "[{index}] \"{0}\"")
    @MethodSource("refusedSettingsOnCloudHosting")
    void should_sendNoRequest_when_testedAuthenticationIsRefusedOnCloudHosting(
            String authenticationType, String expectedMessage) throws IOException {
        // Given
        DatasourceConfiguration configuration = datasourceConfiguration(authenticationType, null, null);

        try (LambdaStub lambda = new LambdaStub()) {
            useServerIdentityAndEndpoint(lambda);

            // When
            Mono<DatasourceTestResult> result = cloudHosted().testDatasource(configuration);

            // Then
            StepVerifier.create(result)
                    .assertNext(tested -> assertThat(tested.getInvalids()).containsExactly(expectedMessage))
                    .expectComplete()
                    .verify(Duration.ofSeconds(30));
            assertThat(lambda.signingAccessKeyIds()).isEmpty();
        }
    }

    @Test
    void should_signRequestWithDatasourceKey_when_accessKeyIsTestedOnCloudHosting() throws IOException {
        // Given
        DatasourceConfiguration configuration =
                datasourceConfiguration("accessKey", DATASOURCE_ACCESS_KEY_ID, DATASOURCE_SECRET_KEY);

        try (LambdaStub lambda = new LambdaStub()) {
            useServerIdentityAndEndpoint(lambda);

            // When
            Mono<DatasourceTestResult> result = cloudHosted().testDatasource(configuration);

            // Then
            StepVerifier.create(result)
                    .assertNext(tested -> assertThat(tested.getInvalids()).isEmpty())
                    .expectComplete()
                    .verify(Duration.ofSeconds(30));
            assertThat(lambda.signingAccessKeyIds()).containsExactly(DATASOURCE_ACCESS_KEY_ID);
        }
    }

    @Test
    void should_signRequestWithServerIdentity_when_instanceRoleIsTestedOnSelfHosted() throws IOException {
        // Given
        DatasourceConfiguration configuration = datasourceConfiguration("instanceRole", null, null);

        try (LambdaStub lambda = new LambdaStub()) {
            useServerIdentityAndEndpoint(lambda);

            // When
            Mono<DatasourceTestResult> result = selfHosted().testDatasource(configuration);

            // Then
            StepVerifier.create(result)
                    .assertNext(tested -> assertThat(tested.getInvalids()).isEmpty())
                    .expectComplete()
                    .verify(Duration.ofSeconds(30));
            assertThat(lambda.signingAccessKeyIds()).containsExactly(SERVER_ACCESS_KEY_ID);
        }
    }

    static Stream<String> unsupportedAuthenticationTypes() {
        return Stream.of(
                null,
                "",
                "  ",
                "someUnknownType",
                "InstanceRole",
                "instancerole",
                " instanceRole",
                "AccessKey",
                "ACCESSKEY",
                "accessKey ",
                Authentication.BASIC);
    }

    static Stream<Arguments> unsupportedAuthenticationTypesOnEachHosting() {
        return unsupportedAuthenticationTypes()
                .flatMap(type -> Stream.of(Arguments.of(type, false), Arguments.of(type, true)));
    }

    static Stream<Arguments> missingOrNonDbAuthAuthentications() {
        return Stream.of(Arguments.of("no authentication", null), Arguments.of("basic authentication", basicAuth()));
    }

    static Stream<Arguments> accessKeysWithMissingValue() {
        return Stream.of(
                Arguments.of(null, DATASOURCE_SECRET_KEY, MISSING_ACCESS_KEY_MESSAGE),
                Arguments.of("  ", DATASOURCE_SECRET_KEY, MISSING_ACCESS_KEY_MESSAGE),
                Arguments.of(DATASOURCE_ACCESS_KEY_ID, null, MISSING_SECRET_KEY_MESSAGE),
                Arguments.of(DATASOURCE_ACCESS_KEY_ID, "", MISSING_SECRET_KEY_MESSAGE),
                Arguments.of(null, null, MISSING_ACCESS_KEY_MESSAGE + " " + MISSING_SECRET_KEY_MESSAGE));
    }

    static Stream<Arguments> refusedSettingsOnCloudHosting() {
        return Stream.of(
                Arguments.of("instanceRole", INSTANCE_ROLE_ON_CLOUD_HOSTING_MESSAGE),
                Arguments.of("InstanceRole", INVALID_AUTHENTICATION_TYPE_MESSAGE),
                Arguments.of("someUnknownType", INVALID_AUTHENTICATION_TYPE_MESSAGE),
                Arguments.of("", INVALID_AUTHENTICATION_TYPE_MESSAGE),
                Arguments.of(null, INVALID_AUTHENTICATION_TYPE_MESSAGE));
    }

    private static AwsLambdaPlugin.AwsLambdaPluginExecutor selfHosted() {
        return executor(false);
    }

    private static AwsLambdaPlugin.AwsLambdaPluginExecutor cloudHosted() {
        return executor(true);
    }

    private static AwsLambdaPlugin.AwsLambdaPluginExecutor executor(boolean cloudHosting) {
        return new AwsLambdaPlugin.AwsLambdaPluginExecutor() {
            @Override
            boolean isCloudHosting() {
                return cloudHosting;
            }
        };
    }

    private static void expectArgumentError(Mono<LambdaClient> client, String expectedMessage) {
        StepVerifier.create(client.doOnNext(LambdaClient::close))
                .expectErrorSatisfies(error -> {
                    assertThat(error)
                            .isInstanceOf(AppsmithPluginException.class)
                            .hasMessage(expectedMessage);
                    assertThat(((AppsmithPluginException) error).getError())
                            .isEqualTo(AppsmithPluginError.PLUGIN_DATASOURCE_ARGUMENT_ERROR);
                })
                .verify(Duration.ofSeconds(30));
    }

    private static void useServerIdentityAndEndpoint(LambdaStub lambda) {
        System.setProperty("aws.accessKeyId", SERVER_ACCESS_KEY_ID);
        System.setProperty("aws.secretAccessKey", "server-identity-secret-key");
        System.setProperty("aws.endpointUrl", lambda.url());
    }

    private static BasicAuth basicAuth() {
        BasicAuth authentication = new BasicAuth();
        authentication.setAuthenticationType(Authentication.BASIC);
        authentication.setUsername(DATASOURCE_ACCESS_KEY_ID);
        authentication.setPassword(DATASOURCE_SECRET_KEY);
        return authentication;
    }

    private static DatasourceConfiguration datasourceConfiguration(
            String authenticationType, String accessKey, String secretKey) {
        DBAuth authentication = new DBAuth();
        authentication.setAuthenticationType(authenticationType);
        authentication.setUsername(accessKey);
        authentication.setPassword(secretKey);
        return datasourceConfiguration(authentication);
    }

    private static DatasourceConfiguration datasourceConfiguration(AuthenticationDTO authentication) {
        return datasourceConfiguration(authentication, "us-east-1");
    }

    private static DatasourceConfiguration datasourceConfiguration(AuthenticationDTO authentication, String region) {
        DatasourceConfiguration configuration = new DatasourceConfiguration();
        configuration.setAuthentication(authentication);
        ArrayList<Property> properties = new ArrayList<>();
        properties.add(null); // index 0 is not used.
        properties.add(new Property("region", region));
        configuration.setProperties(properties);
        return configuration;
    }

    /** A stand-in for Lambda: records the access key ID that signed each request and answers with no functions. */
    private static final class LambdaStub implements AutoCloseable {

        private static final String UNSIGNED = "(unsigned)";

        private final HttpServer server;
        private final List<String> signingAccessKeyIds = new CopyOnWriteArrayList<>();

        LambdaStub() throws IOException {
            server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
            server.createContext("/", exchange -> {
                signingAccessKeyIds.add(
                        signingAccessKeyId(exchange.getRequestHeaders().getFirst("Authorization")));
                byte[] body = "{\"Functions\":[]}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(body);
                }
            });
            server.start();
        }

        String url() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        List<String> signingAccessKeyIds() {
            return signingAccessKeyIds;
        }

        /** The access key ID in a SigV4 header: {@code ... Credential=<key id>/<date>/<region>/lambda/aws4_request}. */
        private static String signingAccessKeyId(String authorization) {
            if (authorization == null) {
                return UNSIGNED;
            }
            int start = authorization.indexOf("Credential=");
            if (start < 0) {
                return UNSIGNED;
            }
            start += "Credential=".length();
            int end = authorization.indexOf('/', start);
            return end < 0 ? authorization.substring(start) : authorization.substring(start, end);
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
