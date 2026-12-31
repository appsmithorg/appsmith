package com.appsmith.external.helpers.restApiUtils.helpers;

import com.appsmith.external.exceptions.pluginExceptions.AppsmithPluginError;
import com.appsmith.external.exceptions.pluginExceptions.AppsmithPluginException;
import com.appsmith.external.helpers.restApiUtils.connections.APIConnection;
import com.appsmith.external.models.DatasourceConfiguration;
import com.appsmith.external.models.Property;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.reactive.function.client.ClientRequest;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.ExchangeFunction;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

@DisplayName("GHSA-mxmf-j5hj-95rq: datasource origin policy")
class DatasourceOriginPolicyTest {

    private static final APIConnection CONNECTION = new APIConnection() {
        @Override
        public Mono<ClientResponse> filter(ClientRequest request, ExchangeFunction next) {
            return next.exchange(request);
        }
    };

    @ParameterizedTest
    @CsvSource({
        "https://api.example.com, https://api.example.com/v1/users",
        "https://api.example.com, https://api.example.com:443/v1/users",
        "https://api.example.com:443/base, https://api.example.com/base/users",
        "http://api.example.com, http://api.example.com:80/users",
        "https://API.Example.com, https://api.example.com/users",
        "HTTPS://api.example.com, https://api.example.com/users",
        "https://api.example.com., https://api.example.com/users",
        "https://api.example.com, https://api.example.com./users",
        "api.example.com, http://api.example.com/users",
        "'  https://api.example.com  ', https://api.example.com/users",
        "https://[::1]:8443, https://[::1]:8443/users",
        "https://api.example.com/{{tenant}}/v1, https://api.example.com/acme/v1/users",
        "https://user:secret@api.example.com, https://user:secret@api.example.com/users"
    })
    void should_allowRequest_when_requestKeepsDatasourceOrigin(String datasourceUrl, String requestUrl) {
        // Given
        DatasourceOriginPolicy policy = DatasourceOriginPolicy.from(datasourceWithUrl(datasourceUrl), CONNECTION);
        URI requestUri = URI.create(requestUrl);

        // When
        Throwable thrown = catchThrowable(() -> policy.checkRequest(requestUri));

        // Then
        assertThat(thrown).isNull();
        assertThat(policy.isSameOrigin(requestUri)).isTrue();
    }

    @ParameterizedTest
    @CsvSource({
        "https://api.example.com, http://api.example.com/users",
        "https://api.example.com, https://other.example.org/users",
        "https://api.example.com, https://api.example.com:8443/users",
        "https://api.example.com:8443, https://api.example.com/users",
        "https://[::1]:8443, https://[::2]:8443/users",
        "https://api.example.com, http:/users"
    })
    void should_refuseRequest_when_schemeHostOrPortDiffers(String datasourceUrl, String requestUrl) {
        // Given
        DatasourceOriginPolicy policy = DatasourceOriginPolicy.from(datasourceWithUrl(datasourceUrl), CONNECTION);
        URI requestUri = URI.create(requestUrl);

        // When
        Throwable thrown = catchThrowable(() -> policy.checkRequest(requestUri));

        // Then
        assertRefused(
                thrown,
                AppsmithPluginError.PLUGIN_EXECUTE_ARGUMENT_ERROR,
                DatasourceOriginPolicy.ORIGIN_MISMATCH_ERROR_MSG);
        assertThat(policy.isSameOrigin(requestUri)).isFalse();
    }

    @ParameterizedTest
    @CsvSource({
        "https://api.example.com, https://user@api.example.com/users",
        "https://user:secret@api.example.com, https://api.example.com/users",
        "https://user:secret@api.example.com, https://other:secret@api.example.com/users"
    })
    void should_refuseRequest_when_userInfoDiffersFromDatasourceUrl(String datasourceUrl, String requestUrl) {
        // Given
        DatasourceOriginPolicy policy = DatasourceOriginPolicy.from(datasourceWithUrl(datasourceUrl), CONNECTION);

        // When
        Throwable thrown = catchThrowable(() -> policy.checkRequest(URI.create(requestUrl)));

        // Then
        assertRefused(
                thrown,
                AppsmithPluginError.PLUGIN_EXECUTE_ARGUMENT_ERROR,
                DatasourceOriginPolicy.ORIGIN_MISMATCH_ERROR_MSG);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(
            strings = {"", "   ", "https://{{host}}/v1", "{{baseUrl}}/v1", "https://api.{{env}}.example.com", "https://"
            })
    void should_refuseRequest_when_datasourceUrlHasNoFixedOriginAndCredentialsExist(String datasourceUrl) {
        // Given
        DatasourceOriginPolicy policy = DatasourceOriginPolicy.from(datasourceWithUrl(datasourceUrl), CONNECTION);
        URI requestUri = URI.create("https://api.example.com/v1/users");

        // When
        Throwable thrown = catchThrowable(() -> policy.checkRequest(requestUri));

        // Then
        assertRefused(
                thrown,
                AppsmithPluginError.PLUGIN_DATASOURCE_ARGUMENT_ERROR,
                DatasourceOriginPolicy.NO_FIXED_ORIGIN_ERROR_MSG);
        assertThat(policy.isSameOrigin(requestUri)).isFalse();
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "https://api.example.com", "https://{{host}}/v1"})
    void should_allowAnyOrigin_when_datasourceHasNoCredentialMaterial(String datasourceUrl) {
        // Given
        DatasourceOriginPolicy policy = DatasourceOriginPolicy.from(datasourceWithUrl(datasourceUrl), null);

        // When
        Throwable thrown = catchThrowable(() -> policy.checkRequest(URI.create("https://other.example.org/users")));

        // Then
        assertThat(thrown).isNull();
        assertThat(policy.hasCredentialMaterial()).isFalse();
    }

    @ParameterizedTest
    @MethodSource("datasourcesWithCredentialMaterial")
    void should_refuseOriginChange_when_datasourceHasAnyCredentialMaterial(
            DatasourceConfiguration datasourceConfiguration, APIConnection connection) {
        // Given
        DatasourceOriginPolicy policy = DatasourceOriginPolicy.from(datasourceConfiguration, connection);

        // When
        Throwable thrown = catchThrowable(() -> policy.checkRequest(URI.create("https://other.example.org/users")));

        // Then
        assertRefused(
                thrown,
                AppsmithPluginError.PLUGIN_EXECUTE_ARGUMENT_ERROR,
                DatasourceOriginPolicy.ORIGIN_MISMATCH_ERROR_MSG);
        assertThat(policy.hasCredentialMaterial()).isTrue();
    }

    @Test
    void should_notCountCredentialMaterial_when_headerAndQueryParameterKeysAreEmpty() {
        // Given
        DatasourceConfiguration datasourceConfiguration = datasourceWithUrl("https://api.example.com");
        datasourceConfiguration.setHeaders(List.of(new Property("", "value"), new Property(null, "value")));
        datasourceConfiguration.setQueryParameters(List.of(new Property("", "value")));
        datasourceConfiguration.setProperties(Arrays.asList(null, new Property("isSendSessionEnabled", "N")));

        // When
        DatasourceOriginPolicy policy = DatasourceOriginPolicy.from(datasourceConfiguration, null);

        // Then
        assertThat(policy.hasCredentialMaterial()).isFalse();
    }

    private static Stream<Arguments> datasourcesWithCredentialMaterial() {
        DatasourceConfiguration withHeader = datasourceWithUrl("https://api.example.com");
        withHeader.setHeaders(List.of(new Property("X-Datasource-Header", "value")));

        DatasourceConfiguration withQueryParameter = datasourceWithUrl("https://api.example.com");
        withQueryParameter.setQueryParameters(List.of(new Property("datasourceParam", "value")));

        DatasourceConfiguration withSignature = datasourceWithUrl("https://api.example.com");
        withSignature.setProperties(List.of(
                new Property("isSendSessionEnabled", "Y"),
                new Property("sessionSignatureKey", "a-random-key-that-should-be-32-chars-long-at-least")));

        return Stream.of(
                Arguments.of(datasourceWithUrl("https://api.example.com"), CONNECTION),
                Arguments.of(withHeader, null),
                Arguments.of(withQueryParameter, null),
                Arguments.of(withSignature, null));
    }

    private static DatasourceConfiguration datasourceWithUrl(String url) {
        DatasourceConfiguration datasourceConfiguration = new DatasourceConfiguration();
        datasourceConfiguration.setUrl(url);
        return datasourceConfiguration;
    }

    private static void assertRefused(Throwable thrown, AppsmithPluginError expectedError, String expectedMessage) {
        assertThat(thrown).isInstanceOfSatisfying(AppsmithPluginException.class, exception -> {
            assertThat(exception.getAppErrorCode()).isEqualTo(expectedError.getAppErrorCode());
            assertThat(exception.getMessage()).isEqualTo(expectedMessage);
        });
    }
}
