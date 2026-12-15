package com.external.plugins;

import com.appsmith.external.dtos.ExecuteActionDTO;
import com.appsmith.external.exceptions.pluginExceptions.AppsmithPluginError;
import com.appsmith.external.helpers.restApiUtils.connections.APIConnection;
import com.appsmith.external.models.ActionConfiguration;
import com.appsmith.external.models.ActionExecutionResult;
import com.appsmith.external.models.BearerTokenAuth;
import com.appsmith.external.models.DatasourceConfiguration;
import com.appsmith.external.models.PaginationField;
import com.appsmith.external.models.PaginationType;
import com.appsmith.external.models.Param;
import com.appsmith.external.models.Property;
import io.micrometer.observation.ObservationRegistry;
import mockwebserver3.MockResponse;
import mockwebserver3.MockWebServer;
import mockwebserver3.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("GHSA-mxmf-j5hj-95rq: REST API plugin datasource origin")
class RestApiPluginDatasourceOriginTest {

    private static final String BINDING = "Input1.text";
    private static final String BEARER_TOKEN = "datasource-bearer-token";
    private static final String DATASOURCE_HEADER = "X-Datasource-Header";
    private static final String DATASOURCE_HEADER_VALUE = "datasource-header-value";
    private static final String DATASOURCE_QUERY_PARAM = "datasourceParam";
    private static final String DATASOURCE_QUERY_PARAM_VALUE = "datasource-param-value";
    private static final String ACTION_HEADER = "X-Action-Header";
    private static final String ACTION_HEADER_VALUE = "action-header-value";
    private static final String SHARED_HEADER = "X-Shared-Header";
    private static final String SIGNATURE_HEADER = "X-Appsmith-Signature";
    private static final String SIGNATURE_KEY = "a-random-key-that-should-be-32-chars-long-at-least";
    private static final String ORIGIN_MISMATCH_MESSAGE =
            "This datasource sends its authentication, headers, and query parameters only to the scheme, host, and"
                    + " port of the datasource URL. The request URL points elsewhere. Change the path or the"
                    + " pagination URL so that the request stays on the datasource URL.";
    private static final String NO_FIXED_ORIGIN_MESSAGE =
            "This datasource has authentication, headers, or query parameters, and its URL does not give a fixed"
                    + " scheme, host, and port. Set a fixed scheme, host, and port in the datasource URL.";

    private final RestApiPlugin.RestApiPluginExecutor pluginExecutor =
            new RestApiPlugin.RestApiPluginExecutor(new RestApiPluginTest.MockSharedConfig(), ObservationRegistry.NOOP);

    private MockWebServer datasourceServer;
    private MockWebServer otherServer;

    @BeforeEach
    void setUp() throws IOException {
        datasourceServer = new MockWebServer();
        datasourceServer.start();
        otherServer = new MockWebServer();
        otherServer.start();
    }

    @AfterEach
    void tearDown() throws IOException {
        datasourceServer.shutdown();
        otherServer.shutdown();
    }

    @Test
    void should_refuseRequest_when_renderedPathChangesDatasourceOrigin() {
        // Given
        otherServer.enqueue(new MockResponse().setResponseCode(200));
        DatasourceConfiguration dsConfig = datasourceWithCredentials();
        APIConnection connection = pluginExecutor.datasourceCreate(dsConfig).block();
        ActionConfiguration actionConfig = actionWithPath("{{" + BINDING + "}}");
        ExecuteActionDTO executeActionDTO = executeWithBindingValue("@" + authorityOf(otherServer) + "/users");

        // When
        Mono<ActionExecutionResult> resultMono =
                pluginExecutor.executeParameterized(connection, executeActionDTO, dsConfig, actionConfig);

        // Then
        StepVerifier.create(resultMono)
                .assertNext(result -> assertRefusedWithoutAnyRequest(
                        result, AppsmithPluginError.PLUGIN_EXECUTE_ARGUMENT_ERROR, ORIGIN_MISMATCH_MESSAGE))
                .verifyComplete();
    }

    @Test
    void should_refuseRequest_when_renderedDatasourceUrlChangesOrigin() {
        // Given
        otherServer.enqueue(new MockResponse().setResponseCode(200));
        DatasourceConfiguration dsConfig = datasourceWithCredentials();
        dsConfig.setUrl("http://{{" + BINDING + "}}");
        APIConnection connection = pluginExecutor.datasourceCreate(dsConfig).block();
        ActionConfiguration actionConfig = actionWithPath("/users");
        ExecuteActionDTO executeActionDTO = executeWithBindingValue(authorityOf(otherServer));

        // When
        Mono<ActionExecutionResult> resultMono =
                pluginExecutor.executeParameterized(connection, executeActionDTO, dsConfig, actionConfig);

        // Then
        StepVerifier.create(resultMono)
                .assertNext(result -> assertRefusedWithoutAnyRequest(
                        result, AppsmithPluginError.PLUGIN_DATASOURCE_ARGUMENT_ERROR, NO_FIXED_ORIGIN_MESSAGE))
                .verifyComplete();
    }

    @Test
    void should_sendDatasourceCredentials_when_renderedPathKeepsDatasourceOrigin() throws InterruptedException {
        // Given
        datasourceServer.enqueue(new MockResponse().setResponseCode(200));
        DatasourceConfiguration dsConfig = datasourceWithCredentials();
        APIConnection connection = pluginExecutor.datasourceCreate(dsConfig).block();
        ActionConfiguration actionConfig = actionWithPath("/{{" + BINDING + "}}");
        ExecuteActionDTO executeActionDTO = executeWithBindingValue("users");

        // When
        Mono<ActionExecutionResult> resultMono =
                pluginExecutor.executeParameterized(connection, executeActionDTO, dsConfig, actionConfig);

        // Then
        StepVerifier.create(resultMono)
                .assertNext(result -> assertThat(result.getIsExecutionSuccess()).isTrue())
                .verifyComplete();
        RecordedRequest request = datasourceServer.takeRequest(30, TimeUnit.SECONDS);
        assertThat(request).isNotNull();
        assertThat(request.getRequestUrl().encodedPath()).isEqualTo("/users");
        assertCarriesDatasourceCredentials(request);
        assertThat(request.getRequestUrl().queryParameter(DATASOURCE_QUERY_PARAM))
                .isEqualTo(DATASOURCE_QUERY_PARAM_VALUE);
        assertThat(otherServer.getRequestCount()).isZero();
    }

    @ParameterizedTest
    @EnumSource(
            value = PaginationField.class,
            names = {"NEXT", "PREV"})
    void should_refuseRequest_when_paginationLinkChangesDatasourceOrigin(PaginationField paginationField) {
        // Given
        otherServer.enqueue(new MockResponse().setResponseCode(200));
        DatasourceConfiguration dsConfig = datasourceWithCredentials();
        APIConnection connection = pluginExecutor.datasourceCreate(dsConfig).block();
        ActionConfiguration actionConfig = actionWithPath("/items");
        actionConfig.setPaginationType(PaginationType.URL);
        actionConfig.setNext("{{" + BINDING + "}}");
        actionConfig.setPrev("{{" + BINDING + "}}");
        ExecuteActionDTO executeActionDTO = executeWithBindingValue(originOf(otherServer) + "/items?page=2");
        executeActionDTO.setPaginationField(paginationField);

        // When
        Mono<ActionExecutionResult> resultMono =
                pluginExecutor.executeParameterized(connection, executeActionDTO, dsConfig, actionConfig);

        // Then
        StepVerifier.create(resultMono)
                .assertNext(result -> assertRefusedWithoutAnyRequest(
                        result, AppsmithPluginError.PLUGIN_EXECUTE_ARGUMENT_ERROR, ORIGIN_MISMATCH_MESSAGE))
                .verifyComplete();
    }

    @ParameterizedTest
    @EnumSource(
            value = PaginationField.class,
            names = {"NEXT", "PREV"})
    void should_sendDatasourceCredentials_when_paginationLinkKeepsDatasourceOrigin(PaginationField paginationField)
            throws InterruptedException {
        // Given
        datasourceServer.enqueue(new MockResponse().setResponseCode(200));
        DatasourceConfiguration dsConfig = datasourceWithCredentials();
        APIConnection connection = pluginExecutor.datasourceCreate(dsConfig).block();
        ActionConfiguration actionConfig = actionWithPath("/items");
        actionConfig.setPaginationType(PaginationType.URL);
        actionConfig.setNext("{{" + BINDING + "}}");
        actionConfig.setPrev("{{" + BINDING + "}}");
        ExecuteActionDTO executeActionDTO = executeWithBindingValue(originOf(datasourceServer) + "/items?page=2");
        executeActionDTO.setPaginationField(paginationField);

        // When
        Mono<ActionExecutionResult> resultMono =
                pluginExecutor.executeParameterized(connection, executeActionDTO, dsConfig, actionConfig);

        // Then
        StepVerifier.create(resultMono)
                .assertNext(result -> assertThat(result.getIsExecutionSuccess()).isTrue())
                .verifyComplete();
        RecordedRequest request = datasourceServer.takeRequest(30, TimeUnit.SECONDS);
        assertThat(request).isNotNull();
        assertThat(request.getRequestUrl().encodedPath()).isEqualTo("/items");
        assertThat(request.getRequestUrl().queryParameter("page")).isEqualTo("2");
        assertCarriesDatasourceCredentials(request);
        assertThat(otherServer.getRequestCount()).isZero();
    }

    @Test
    void should_followRedirectWithoutDatasourceCredentials_when_redirectChangesOrigin() throws InterruptedException {
        // Given
        datasourceServer.enqueue(new MockResponse()
                .setResponseCode(302)
                .addHeader(HttpHeaders.LOCATION, originOf(otherServer) + "/landing"));
        otherServer.enqueue(new MockResponse().setResponseCode(200));
        DatasourceConfiguration dsConfig = datasourceWithCredentials();
        APIConnection connection = pluginExecutor.datasourceCreate(dsConfig).block();
        ActionConfiguration actionConfig = actionWithPath("/start");

        // When
        Mono<ActionExecutionResult> resultMono =
                pluginExecutor.executeParameterized(connection, new ExecuteActionDTO(), dsConfig, actionConfig);

        // Then
        StepVerifier.create(resultMono)
                .assertNext(result -> assertThat(result.getIsExecutionSuccess()).isTrue())
                .verifyComplete();
        RecordedRequest firstRequest = datasourceServer.takeRequest(30, TimeUnit.SECONDS);
        assertThat(firstRequest).isNotNull();
        assertCarriesDatasourceCredentials(firstRequest);
        RecordedRequest redirectedRequest = otherServer.takeRequest(30, TimeUnit.SECONDS);
        assertThat(redirectedRequest).isNotNull();
        assertThat(redirectedRequest.getRequestUrl().encodedPath()).isEqualTo("/landing");
        assertThat(redirectedRequest.getHeaders().get(HttpHeaders.AUTHORIZATION))
                .isNull();
        assertThat(redirectedRequest.getHeaders().get(DATASOURCE_HEADER)).isNull();
        assertThat(redirectedRequest.getHeaders().get(SIGNATURE_HEADER)).isNull();
        assertThat(redirectedRequest.getRequestUrl().queryParameter(DATASOURCE_QUERY_PARAM))
                .isNull();
        assertThat(redirectedRequest.getHeaders().get(ACTION_HEADER)).isEqualTo(ACTION_HEADER_VALUE);
    }

    @Test
    void should_sendActionHeaderValue_when_redirectChangesOriginAndDatasourceSharesHeaderName()
            throws InterruptedException {
        // Given
        datasourceServer.enqueue(new MockResponse()
                .setResponseCode(302)
                .addHeader(HttpHeaders.LOCATION, originOf(otherServer) + "/landing"));
        otherServer.enqueue(new MockResponse().setResponseCode(200));
        DatasourceConfiguration dsConfig = datasourceWithCredentials();
        dsConfig.setHeaders(List.of(
                new Property(DATASOURCE_HEADER, DATASOURCE_HEADER_VALUE),
                new Property(SHARED_HEADER, "datasource-shared-value")));
        APIConnection connection = pluginExecutor.datasourceCreate(dsConfig).block();
        ActionConfiguration actionConfig = actionWithPath("/start");
        actionConfig.setHeaders(List.of(new Property(SHARED_HEADER.toLowerCase(), ACTION_HEADER_VALUE)));

        // When
        Mono<ActionExecutionResult> resultMono =
                pluginExecutor.executeParameterized(connection, new ExecuteActionDTO(), dsConfig, actionConfig);

        // Then
        StepVerifier.create(resultMono)
                .assertNext(result -> assertThat(result.getIsExecutionSuccess()).isTrue())
                .verifyComplete();
        RecordedRequest firstRequest = datasourceServer.takeRequest(30, TimeUnit.SECONDS);
        assertThat(firstRequest).isNotNull();
        assertThat(firstRequest.getHeaders().values(SHARED_HEADER)).containsExactly(ACTION_HEADER_VALUE);
        RecordedRequest redirectedRequest = otherServer.takeRequest(30, TimeUnit.SECONDS);
        assertThat(redirectedRequest).isNotNull();
        assertThat(redirectedRequest.getHeaders().values(SHARED_HEADER)).containsExactly(ACTION_HEADER_VALUE);
        assertThat(redirectedRequest.getHeaders().get(DATASOURCE_HEADER)).isNull();
        assertThat(redirectedRequest.getHeaders().get(HttpHeaders.AUTHORIZATION))
                .isNull();
    }

    @Test
    void should_keepDatasourceCredentials_when_redirectKeepsOrigin() throws InterruptedException {
        // Given
        datasourceServer.enqueue(new MockResponse().setResponseCode(302).addHeader(HttpHeaders.LOCATION, "/landing"));
        datasourceServer.enqueue(new MockResponse().setResponseCode(200));
        DatasourceConfiguration dsConfig = datasourceWithCredentials();
        APIConnection connection = pluginExecutor.datasourceCreate(dsConfig).block();
        ActionConfiguration actionConfig = actionWithPath("/start");

        // When
        Mono<ActionExecutionResult> resultMono =
                pluginExecutor.executeParameterized(connection, new ExecuteActionDTO(), dsConfig, actionConfig);

        // Then
        StepVerifier.create(resultMono)
                .assertNext(result -> assertThat(result.getIsExecutionSuccess()).isTrue())
                .verifyComplete();
        RecordedRequest firstRequest = datasourceServer.takeRequest(30, TimeUnit.SECONDS);
        assertThat(firstRequest).isNotNull();
        assertCarriesDatasourceCredentials(firstRequest);
        RecordedRequest redirectedRequest = datasourceServer.takeRequest(30, TimeUnit.SECONDS);
        assertThat(redirectedRequest).isNotNull();
        assertThat(redirectedRequest.getRequestUrl().encodedPath()).isEqualTo("/landing");
        assertCarriesDatasourceCredentials(redirectedRequest);
    }

    @Test
    void should_executeRequest_when_originChangesAndDatasourceHasNoCredentialMaterial() throws InterruptedException {
        // Given
        otherServer.enqueue(new MockResponse().setResponseCode(200));
        DatasourceConfiguration dsConfig = new DatasourceConfiguration();
        dsConfig.setUrl(originOf(datasourceServer));
        ActionConfiguration actionConfig = actionWithPath("{{" + BINDING + "}}");
        ExecuteActionDTO executeActionDTO = executeWithBindingValue("@" + authorityOf(otherServer) + "/users");

        // When
        Mono<ActionExecutionResult> resultMono =
                pluginExecutor.executeParameterized(null, executeActionDTO, dsConfig, actionConfig);

        // Then
        StepVerifier.create(resultMono)
                .assertNext(result -> assertThat(result.getIsExecutionSuccess()).isTrue())
                .verifyComplete();
        RecordedRequest request = otherServer.takeRequest(30, TimeUnit.SECONDS);
        assertThat(request).isNotNull();
        assertThat(request.getRequestUrl().encodedPath()).isEqualTo("/users");
        assertThat(request.getHeaders().get(ACTION_HEADER)).isEqualTo(ACTION_HEADER_VALUE);
        assertThat(datasourceServer.getRequestCount()).isZero();
    }

    private void assertRefusedWithoutAnyRequest(
            ActionExecutionResult result, AppsmithPluginError expectedError, String expectedMessage) {
        assertThat(otherServer.getRequestCount()).isZero();
        assertThat(datasourceServer.getRequestCount()).isZero();
        assertThat(result.getIsExecutionSuccess()).isFalse();
        assertThat(result.getStatusCode()).isEqualTo(expectedError.getAppErrorCode());
        assertThat(result.getPluginErrorDetails().getAppsmithErrorMessage()).isEqualTo(expectedMessage);
    }

    private void assertCarriesDatasourceCredentials(RecordedRequest request) {
        assertThat(request.getHeaders().get(HttpHeaders.AUTHORIZATION)).isEqualTo("Bearer " + BEARER_TOKEN);
        assertThat(request.getHeaders().get(DATASOURCE_HEADER)).isEqualTo(DATASOURCE_HEADER_VALUE);
        assertThat(request.getHeaders().get(SIGNATURE_HEADER)).isNotBlank();
        assertThat(request.getHeaders().get(ACTION_HEADER)).isEqualTo(ACTION_HEADER_VALUE);
    }

    private DatasourceConfiguration datasourceWithCredentials() {
        DatasourceConfiguration dsConfig = new DatasourceConfiguration();
        dsConfig.setUrl(originOf(datasourceServer));
        dsConfig.setAuthentication(new BearerTokenAuth(BEARER_TOKEN));
        dsConfig.setHeaders(List.of(new Property(DATASOURCE_HEADER, DATASOURCE_HEADER_VALUE)));
        dsConfig.setQueryParameters(List.of(new Property(DATASOURCE_QUERY_PARAM, DATASOURCE_QUERY_PARAM_VALUE)));
        dsConfig.setProperties(
                List.of(new Property("isSendSessionEnabled", "Y"), new Property("sessionSignatureKey", SIGNATURE_KEY)));
        return dsConfig;
    }

    private ActionConfiguration actionWithPath(String path) {
        ActionConfiguration actionConfig = new ActionConfiguration();
        actionConfig.setHttpMethod(HttpMethod.GET);
        actionConfig.setPath(path);
        actionConfig.setHeaders(List.of(new Property(ACTION_HEADER, ACTION_HEADER_VALUE)));
        return actionConfig;
    }

    private ExecuteActionDTO executeWithBindingValue(String value) {
        Param param = new Param();
        param.setKey(BINDING);
        param.setValue(value);
        ExecuteActionDTO executeActionDTO = new ExecuteActionDTO();
        executeActionDTO.setParams(List.of(param));
        return executeActionDTO;
    }

    private static String authorityOf(MockWebServer server) {
        return server.getHostName() + ":" + server.getPort();
    }

    private static String originOf(MockWebServer server) {
        return "http://" + authorityOf(server);
    }
}
