package com.external.config;

import com.appsmith.external.dtos.ExecuteActionDTO;
import com.appsmith.external.exceptions.pluginExceptions.AppsmithPluginException;
import com.appsmith.external.models.ActionConfiguration;
import com.appsmith.external.models.AuthenticationResponse;
import com.appsmith.external.models.DatasourceConfiguration;
import com.appsmith.external.models.OAuth2;
import com.appsmith.external.models.PaginationType;
import com.external.constants.ErrorMessages;
import com.external.domains.RowObject;
import com.external.plugins.GoogleSheetsPlugin;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.http.HttpStatus;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.net.URI;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

public class RowsUpdateMethodTest {

    GoogleSheetsPlugin.GoogleSheetsPluginExecutor pluginExecutor =
            new GoogleSheetsPlugin.GoogleSheetsPluginExecutor(ObservationRegistry.NOOP);

    @Test
    public void testRowUpdateMethodWithEmptyBody() {

        DatasourceConfiguration datasourceConfiguration = new DatasourceConfiguration();
        datasourceConfiguration.setAuthentication(getOAuthObject());

        Map<String, Object> formData = new HashMap<>();
        formData.put("command", Collections.singletonMap("data", "UPDATE_ONE"));
        formData.put("entityType", Collections.singletonMap("data", "ROWS"));
        formData.put("tableHeaderIndex", Collections.singletonMap("data", "1"));
        formData.put("projection", Collections.singletonMap("data", Collections.emptyList()));
        formData.put("queryFormat", Collections.singletonMap("data", "ROWS"));
        formData.put("range", Collections.singletonMap("data", ""));
        formData.put(
                "where",
                Collections.singletonMap(
                        "data",
                        Map.of(
                                "condition",
                                "AND",
                                "children",
                                Collections.singletonList(Collections.singletonMap("condition", "LT")))));
        formData.put("pagination", Collections.singletonMap("data", Map.of("limit", 20, "offset", 0)));
        formData.put("smartSubstitution", Collections.singletonMap("data", true));
        formData.put("sheetUrl", Collections.singletonMap("data", "https://docs.google.com/spreadsheets/d/123/edit"));
        formData.put("sheetName", Collections.singletonMap("data", "portSheet"));
        formData.put(
                "sortBy",
                Collections.singletonMap(
                        "data", Collections.singletonList(Map.of("column", "", "order", "Ascending"))));

        ActionConfiguration actionConfiguration = new ActionConfiguration();

        actionConfiguration.setTimeoutInMillisecond("10000");
        actionConfiguration.setPaginationType(PaginationType.NONE);
        actionConfiguration.setEncodeParamsToggle(true);
        actionConfiguration.setFormData(formData);

        String[] testDataArray = {null, "", "{}"};

        for (int i = 0; i < testDataArray.length; i++) {

            formData.put("rowObjects", new HashMap<>(Collections.singletonMap("data", testDataArray[i])));

            AppsmithPluginException appsmithPluginException = assertThrows(AppsmithPluginException.class, () -> {
                pluginExecutor.executeParameterized(
                        null, new ExecuteActionDTO(), datasourceConfiguration, actionConfiguration);
            });

            String actualMessage = appsmithPluginException.getMessage();

            assertEquals(actualMessage, ErrorMessages.EMPTY_UPDATE_ROW_OBJECT_MESSAGE);
        }
    }

    /**
     * Simulated oAuth2 object, just to bypass few case.
     * @return
     */
    private OAuth2 getOAuthObject() {
        OAuth2 oAuth2 = new OAuth2();
        oAuth2.setAuthenticationResponse(new AuthenticationResponse());
        oAuth2.getAuthenticationResponse().setToken("welcome123");
        oAuth2.setGrantType(OAuth2.Type.AUTHORIZATION_CODE);
        oAuth2.setScopeString(
                "https://www.googleapis.com/auth/spreadsheets.readonly,https://www.googleapis.com/auth/drive.readonly");
        oAuth2.setScope(Set.of(
                "https://www.googleapis.com/auth/spreadsheets.readonly",
                "https://www.googleapis.com/auth/drive.readonly"));
        return oAuth2;
    }

    @ParameterizedTest(name = "{0} -> {1}")
    @CsvSource({"update, /values/'Sheet%2B1%20Test'!A2:B2", "clear, /values/'Sheet%2B1%20Test'!A2:B2:clear"})
    void should_encodePlusAndSpaceInPath_when_rangeContainsBoth(String operation, String expectedPathSuffix) {
        // Given
        AtomicReference<URI> capturedUri = new AtomicReference<>();
        WebClient webClient = WebClient.builder()
                .exchangeFunction(clientRequest -> {
                    capturedUri.set(clientRequest.url());
                    return Mono.just(ClientResponse.create(HttpStatus.OK).build());
                })
                .build();

        ObjectMapper objectMapper = new ObjectMapper();
        LinkedHashMap<String, String> rowMap = new LinkedHashMap<>();
        rowMap.put("Name", "Alice");
        MethodConfig methodConfig = MethodConfig.builder()
                .spreadsheetId("testSpreadsheetId")
                .spreadsheetRange("'Sheet+1 Test'!A2:B2")
                .body(new RowObject(rowMap, 0))
                .build();

        ExecutionMethod method =
                "update".equals(operation) ? new RowsUpdateMethod(objectMapper) : new ClearMethod(objectMapper);

        // When
        Mono<ClientResponse> exchange =
                method.getExecutionClient(webClient, methodConfig).exchange();

        // Then
        StepVerifier.create(exchange).expectNextCount(1).verifyComplete();
        assertThat(capturedUri.get()).isNotNull();
        assertThat(capturedUri.get().getRawPath()).endsWith(expectedPathSuffix);
    }
}
