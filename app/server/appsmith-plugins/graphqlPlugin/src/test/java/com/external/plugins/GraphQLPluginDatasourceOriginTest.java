package com.external.plugins;

import com.appsmith.external.dtos.ExecuteActionDTO;
import com.appsmith.external.exceptions.pluginExceptions.AppsmithPluginError;
import com.appsmith.external.helpers.restApiUtils.connections.APIConnection;
import com.appsmith.external.models.ActionConfiguration;
import com.appsmith.external.models.ActionExecutionResult;
import com.appsmith.external.models.BearerTokenAuth;
import com.appsmith.external.models.DatasourceConfiguration;
import com.appsmith.external.models.Param;
import com.appsmith.external.models.Property;
import mockwebserver3.MockResponse;
import mockwebserver3.MockWebServer;
import mockwebserver3.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("GHSA-mxmf-j5hj-95rq: GraphQL plugin datasource origin")
class GraphQLPluginDatasourceOriginTest {

    private static final String BINDING = "Input1.text";
    private static final String BEARER_TOKEN = "datasource-bearer-token";
    private static final String DATASOURCE_HEADER = "X-Datasource-Header";
    private static final String DATASOURCE_HEADER_VALUE = "datasource-header-value";
    private static final String SIGNATURE_HEADER = "X-Appsmith-Signature";
    private static final String SIGNATURE_KEY = "a-random-key-that-should-be-32-chars-long-at-least";
    private static final String GRAPHQL_RESPONSE = "{\"data\":{}}";
    private static final String ORIGIN_MISMATCH_MESSAGE =
            "This datasource sends its authentication, headers, and query parameters only to the scheme, host, and"
                    + " port of the datasource URL. The request URL points elsewhere. Change the path or the"
                    + " pagination URL so that the request stays on the datasource URL.";
    private static final String NO_FIXED_ORIGIN_MESSAGE =
            "This datasource has authentication, headers, or query parameters, and its URL does not give a fixed"
                    + " scheme, host, and port. Set a fixed scheme, host, and port in the datasource URL.";

    private final GraphQLPlugin.GraphQLPluginExecutor pluginExecutor =
            new GraphQLPlugin.GraphQLPluginExecutor(new GraphQLPluginTest.MockSharedConfig());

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
        otherServer.enqueue(jsonResponse());
        DatasourceConfiguration dsConfig = datasourceWithCredentials();
        APIConnection connection = pluginExecutor.datasourceCreate(dsConfig).block();
        ActionConfiguration actionConfig = actionWithPath("{{" + BINDING + "}}");
        ExecuteActionDTO executeActionDTO = executeWithBindingValue("@" + authorityOf(otherServer) + "/graphql");

        // When
        Mono<ActionExecutionResult> resultMono =
                pluginExecutor.executeParameterized(connection, executeActionDTO, dsConfig, actionConfig);

        // Then
        StepVerifier.create(resultMono)
                .assertNext(result -> {
                    assertThat(otherServer.getRequestCount()).isZero();
                    assertThat(datasourceServer.getRequestCount()).isZero();
                    assertThat(result.getIsExecutionSuccess()).isFalse();
                    assertThat(result.getStatusCode())
                            .isEqualTo(AppsmithPluginError.PLUGIN_EXECUTE_ARGUMENT_ERROR.getAppErrorCode());
                    assertThat(result.getPluginErrorDetails().getAppsmithErrorMessage())
                            .isEqualTo(ORIGIN_MISMATCH_MESSAGE);
                })
                .verifyComplete();
    }

    @Test
    void should_refuseRequest_when_renderedDatasourceUrlChangesOrigin() {
        // Given
        otherServer.enqueue(jsonResponse());
        DatasourceConfiguration dsConfig = datasourceWithCredentials();
        dsConfig.setUrl("http://{{" + BINDING + "}}");
        APIConnection connection = pluginExecutor.datasourceCreate(dsConfig).block();
        ActionConfiguration actionConfig = actionWithPath("/graphql");
        ExecuteActionDTO executeActionDTO = executeWithBindingValue(authorityOf(otherServer));

        // When
        Mono<ActionExecutionResult> resultMono =
                pluginExecutor.executeParameterized(connection, executeActionDTO, dsConfig, actionConfig);

        // Then
        StepVerifier.create(resultMono)
                .assertNext(result -> {
                    assertThat(otherServer.getRequestCount()).isZero();
                    assertThat(datasourceServer.getRequestCount()).isZero();
                    assertThat(result.getIsExecutionSuccess()).isFalse();
                    assertThat(result.getStatusCode())
                            .isEqualTo(AppsmithPluginError.PLUGIN_DATASOURCE_ARGUMENT_ERROR.getAppErrorCode());
                    assertThat(result.getPluginErrorDetails().getAppsmithErrorMessage())
                            .isEqualTo(NO_FIXED_ORIGIN_MESSAGE);
                })
                .verifyComplete();
    }

    @Test
    void should_sendDatasourceCredentials_when_renderedPathKeepsDatasourceOrigin() throws InterruptedException {
        // Given
        datasourceServer.enqueue(jsonResponse());
        DatasourceConfiguration dsConfig = datasourceWithCredentials();
        APIConnection connection = pluginExecutor.datasourceCreate(dsConfig).block();
        ActionConfiguration actionConfig = actionWithPath("/{{" + BINDING + "}}");
        ExecuteActionDTO executeActionDTO = executeWithBindingValue("graphql");

        // When
        Mono<ActionExecutionResult> resultMono =
                pluginExecutor.executeParameterized(connection, executeActionDTO, dsConfig, actionConfig);

        // Then
        StepVerifier.create(resultMono)
                .assertNext(result -> assertThat(result.getIsExecutionSuccess()).isTrue())
                .verifyComplete();
        RecordedRequest request = datasourceServer.takeRequest(30, TimeUnit.SECONDS);
        assertThat(request).isNotNull();
        assertThat(request.getRequestUrl().encodedPath()).isEqualTo("/graphql");
        assertCarriesDatasourceCredentials(request);
        assertThat(otherServer.getRequestCount()).isZero();
    }

    @Test
    void should_followRedirectWithoutDatasourceCredentials_when_redirectChangesOrigin() throws InterruptedException {
        // Given
        datasourceServer.enqueue(new MockResponse()
                .setResponseCode(307)
                .addHeader(HttpHeaders.LOCATION, originOf(otherServer) + "/graphql"));
        otherServer.enqueue(jsonResponse());
        DatasourceConfiguration dsConfig = datasourceWithCredentials();
        APIConnection connection = pluginExecutor.datasourceCreate(dsConfig).block();
        ActionConfiguration actionConfig = actionWithPath("/graphql");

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
        assertThat(redirectedRequest.getHeaders().get(HttpHeaders.AUTHORIZATION))
                .isNull();
        assertThat(redirectedRequest.getHeaders().get(DATASOURCE_HEADER)).isNull();
        assertThat(redirectedRequest.getHeaders().get(SIGNATURE_HEADER)).isNull();
    }

    private void assertCarriesDatasourceCredentials(RecordedRequest request) {
        assertThat(request.getHeaders().get(HttpHeaders.AUTHORIZATION)).isEqualTo("Bearer " + BEARER_TOKEN);
        assertThat(request.getHeaders().get(DATASOURCE_HEADER)).isEqualTo(DATASOURCE_HEADER_VALUE);
        assertThat(request.getHeaders().get(SIGNATURE_HEADER)).isNotBlank();
    }

    private DatasourceConfiguration datasourceWithCredentials() {
        DatasourceConfiguration dsConfig = new DatasourceConfiguration();
        dsConfig.setUrl(originOf(datasourceServer));
        dsConfig.setAuthentication(new BearerTokenAuth(BEARER_TOKEN));
        dsConfig.setHeaders(List.of(new Property(DATASOURCE_HEADER, DATASOURCE_HEADER_VALUE)));
        dsConfig.setProperties(
                List.of(new Property("isSendSessionEnabled", "Y"), new Property("sessionSignatureKey", SIGNATURE_KEY)));
        return dsConfig;
    }

    private ActionConfiguration actionWithPath(String path) {
        ActionConfiguration actionConfig = new ActionConfiguration();
        actionConfig.setHeaders(List.of(new Property("content-type", "application/json")));
        actionConfig.setHttpMethod(HttpMethod.POST);
        actionConfig.setPath(path);
        actionConfig.setBody(
                """
                query {
                  allPosts(first: 1) {
                    nodes {
                      id
                    }
                  }
                }""");
        List<Property> properties = new ArrayList<>();
        properties.add(new Property("smartSubstitution", "true"));
        properties.add(new Property("queryVariables", ""));
        actionConfig.setPluginSpecifiedTemplates(properties);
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

    private static MockResponse jsonResponse() {
        return new MockResponse().setBody(GRAPHQL_RESPONSE).addHeader(HttpHeaders.CONTENT_TYPE, "application/json");
    }

    private static String authorityOf(MockWebServer server) {
        return server.getHostName() + ":" + server.getPort();
    }

    private static String originOf(MockWebServer server) {
        return "http://" + authorityOf(server);
    }
}
