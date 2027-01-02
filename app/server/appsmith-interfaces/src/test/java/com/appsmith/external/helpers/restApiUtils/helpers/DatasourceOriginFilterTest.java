package com.appsmith.external.helpers.restApiUtils.helpers;

import com.appsmith.external.helpers.restApiUtils.connections.APIConnection;
import com.appsmith.external.models.ActionConfiguration;
import com.appsmith.external.models.DatasourceConfiguration;
import com.appsmith.external.models.Property;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.web.reactive.function.client.ClientRequest;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.ExchangeFunction;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.net.URI;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static com.appsmith.external.helpers.restApiUtils.helpers.RestAPIActivateUtils.SIGNATURE_HEADER_NAME;
import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("GHSA-mxmf-j5hj-95rq: datasource origin filter")
class DatasourceOriginFilterTest {

    private static final String DATASOURCE_URL = "https://api.example.com";
    private static final URI SAME_ORIGIN_URI = URI.create("https://api.example.com/v1/users");
    private static final URI OTHER_ORIGIN_URI = URI.create("https://other.example.org/v1/users");
    private static final String CONNECTION_HEADER_VALUE = "Bearer datasource-bearer-token";
    private static final String DATASOURCE_HEADER = "X-Datasource-Header";
    private static final String ACTION_HEADER = "X-Action-Header";
    private static final String SHARED_HEADER = "X-Shared-Header";

    private final AtomicReference<ClientRequest> sentRequest = new AtomicReference<>();
    private final ExchangeFunction exchange = request -> {
        sentRequest.set(request);
        return Mono.just(ClientResponse.create(HttpStatus.OK).build());
    };

    @Test
    void should_applyConnectionAndKeepDatasourceHeaders_when_requestKeepsDatasourceOrigin() {
        // Given
        DatasourceOriginFilter filter = filterWithCredentials(new ActionConfiguration());
        ClientRequest request = requestTo(SAME_ORIGIN_URI);

        // When
        Mono<ClientResponse> response = filter.filter(request, exchange);

        // Then
        StepVerifier.create(response).expectNextCount(1).verifyComplete();
        HttpHeaders headers = sentRequest.get().headers();
        assertThat(headers.getFirst(HttpHeaders.AUTHORIZATION)).isEqualTo(CONNECTION_HEADER_VALUE);
        assertThat(headers.getFirst(DATASOURCE_HEADER)).isEqualTo("datasource-value");
        assertThat(headers.getFirst(SIGNATURE_HEADER_NAME)).isEqualTo("signature-value");
        assertThat(headers.getFirst(ACTION_HEADER)).isEqualTo("action-value");
    }

    @Test
    void should_skipConnectionAndRemoveDatasourceHeaders_when_requestChangesOrigin() {
        // Given
        DatasourceOriginFilter filter = filterWithCredentials(new ActionConfiguration());
        ClientRequest request = requestTo(OTHER_ORIGIN_URI);

        // When
        Mono<ClientResponse> response = filter.filter(request, exchange);

        // Then
        StepVerifier.create(response).expectNextCount(1).verifyComplete();
        HttpHeaders headers = sentRequest.get().headers();
        assertThat(headers.containsHeader(HttpHeaders.AUTHORIZATION)).isFalse();
        assertThat(headers.containsHeader(DATASOURCE_HEADER)).isFalse();
        assertThat(headers.containsHeader(SIGNATURE_HEADER_NAME)).isFalse();
        assertThat(headers.getFirst(ACTION_HEADER)).isEqualTo("action-value");
        assertThat(sentRequest.get().url()).isEqualTo(OTHER_ORIGIN_URI);
    }

    @Test
    void should_keepActionHeader_when_actionAndDatasourceShareHeaderName() {
        // Given
        ActionConfiguration actionConfiguration = new ActionConfiguration();
        actionConfiguration.setHeaders(List.of(new Property(SHARED_HEADER.toLowerCase(), "action-shared-value")));
        DatasourceOriginFilter filter = filterWithCredentials(actionConfiguration);
        ClientRequest request = ClientRequest.from(requestTo(OTHER_ORIGIN_URI))
                .header(SHARED_HEADER, "action-shared-value")
                .build();

        // When
        Mono<ClientResponse> response = filter.filter(request, exchange);

        // Then
        StepVerifier.create(response).expectNextCount(1).verifyComplete();
        HttpHeaders headers = sentRequest.get().headers();
        assertThat(headers.get(SHARED_HEADER)).containsExactly("action-shared-value");
        assertThat(headers.containsHeader(DATASOURCE_HEADER)).isFalse();
    }

    @Test
    void should_passRequestThrough_when_datasourceHasNoCredentialMaterial() {
        // Given
        DatasourceConfiguration datasourceConfiguration = new DatasourceConfiguration();
        datasourceConfiguration.setUrl(DATASOURCE_URL);
        DatasourceOriginPolicy originPolicy = DatasourceOriginPolicy.from(datasourceConfiguration, null);
        DatasourceOriginFilter filter =
                new DatasourceOriginFilter(originPolicy, null, datasourceConfiguration, new ActionConfiguration());
        ClientRequest request = requestTo(OTHER_ORIGIN_URI);

        // When
        Mono<ClientResponse> response = filter.filter(request, exchange);

        // Then
        StepVerifier.create(response).expectNextCount(1).verifyComplete();
        assertThat(sentRequest.get()).isSameAs(request);
    }

    private DatasourceOriginFilter filterWithCredentials(ActionConfiguration actionConfiguration) {
        DatasourceConfiguration datasourceConfiguration = new DatasourceConfiguration();
        datasourceConfiguration.setUrl(DATASOURCE_URL);
        datasourceConfiguration.setHeaders(
                List.of(new Property(DATASOURCE_HEADER, "datasource-value"), new Property(SHARED_HEADER, "unused")));
        datasourceConfiguration.setProperties(List.of(
                new Property("isSendSessionEnabled", "Y"),
                new Property("sessionSignatureKey", "a-random-key-that-should-be-32-chars-long-at-least")));
        APIConnection connection = new APIConnection() {
            @Override
            public Mono<ClientResponse> filter(ClientRequest request, ExchangeFunction next) {
                return next.exchange(ClientRequest.from(request)
                        .headers(headers -> headers.set(HttpHeaders.AUTHORIZATION, CONNECTION_HEADER_VALUE))
                        .build());
            }
        };
        DatasourceOriginPolicy originPolicy = DatasourceOriginPolicy.from(datasourceConfiguration, connection);
        return new DatasourceOriginFilter(originPolicy, connection, datasourceConfiguration, actionConfiguration);
    }

    private static ClientRequest requestTo(URI uri) {
        return ClientRequest.create(HttpMethod.GET, uri)
                .header(DATASOURCE_HEADER, "datasource-value")
                .header(SIGNATURE_HEADER_NAME, "signature-value")
                .header(ACTION_HEADER, "action-value")
                .build();
    }
}
