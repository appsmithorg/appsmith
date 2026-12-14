package com.external.config;

import com.appsmith.external.exceptions.pluginExceptions.AppsmithPluginException;
import com.appsmith.external.models.TriggerRequestDTO;
import com.external.constants.ErrorMessages;
import com.external.constants.FieldName;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class RowsGetMethodTest {

    @Test
    public void testTransformResponse_missingJSON_throwsException() {
        ObjectMapper objectMapper = new ObjectMapper();

        RowsGetMethod rowsGetMethod = new RowsGetMethod(objectMapper);
        try {
            rowsGetMethod.transformExecutionResponse(null, null, null);
        } catch (AppsmithPluginException e) {
            assertTrue(ErrorMessages.MISSING_VALID_RESPONSE_ERROR_MSG.equalsIgnoreCase(e.getMessage()));
        }
    }

    @Test
    public void testTransformResponse_missingValues_returnsEmpty() throws JsonProcessingException {
        ObjectMapper objectMapper = new ObjectMapper();

        final String jsonString = "{\"valueRanges\":[{},{}]}";

        JsonNode jsonNode = objectMapper.readTree(jsonString);

        assertNotNull(jsonNode);

        RowsGetMethod rowsGetMethod = new RowsGetMethod(objectMapper);
        JsonNode result = rowsGetMethod.transformExecutionResponse(jsonNode, null, null);

        assertNotNull(result);
        assertTrue(result.isArray());
        assertEquals(0, result.size());
    }

    @Test
    public void testTransformResponse_singleRowJSON_returnsEmpty() throws JsonProcessingException {
        ObjectMapper objectMapper = new ObjectMapper();

        final String jsonString = "{\"valueRanges\":[" + "{\"values\":[\"abc\"]},{}" + "]}";

        JsonNode jsonNode = objectMapper.readTree(jsonString);

        assertNotNull(jsonNode);

        RowsGetMethod rowsGetMethod = new RowsGetMethod(objectMapper);
        JsonNode result = rowsGetMethod.transformExecutionResponse(jsonNode, null, null);

        assertNotNull(result);
        assertTrue(result.isArray());
        assertEquals(0, result.size());
    }

    @Test
    public void testTransformResponse_emptyJSON_returnsEmpty() throws JsonProcessingException {
        ObjectMapper objectMapper = new ObjectMapper();

        final String jsonString = "{\"valueRanges\":[" + "{\"values\":[]},{\"values\":[]}" + "]}";

        JsonNode jsonNode = objectMapper.readTree(jsonString);

        assertNotNull(jsonNode);

        RowsGetMethod rowsGetMethod = new RowsGetMethod(objectMapper);
        JsonNode result = rowsGetMethod.transformExecutionResponse(jsonNode, null, null);

        assertNotNull(result);
        assertTrue(result.isArray());
        assertEquals(0, result.size());
    }

    @Test
    public void testTransformResponse_emptyStartingRows_toListOfObjects() throws JsonProcessingException {
        ObjectMapper objectMapper = new ObjectMapper();

        final String jsonString = "{\"valueRanges\":[" + "{\"range\":\"Sheet1!A1:D1\","
                + "\"majorDimension\":\"ROWS\","
                + "\"values\":[[\"Some\",\"123\",\"values\",\"to\"]]},"
                + "{\"range\":\"Sheet1!A2:D6\","
                + "\"majorDimension\":\"ROWS\","
                + "\"values\":[[],[],[],[\"Some\",\"123\",\"values\",\"to\"],[\"work\",\"with\",\"and\",\"manipulate\"],[\"q\",\"w\",\"e\",\"r\"],[\"a\",\"s\",\"d\",\"f\"],[\"z\",\"x\",\"c\",\"v\"]]}"
                + "]}";

        JsonNode jsonNode = objectMapper.readTree(jsonString);

        assertNotNull(jsonNode);

        RowsGetMethod rowsGetMethod = new RowsGetMethod(objectMapper);
        JsonNode result = rowsGetMethod.transformExecutionResponse(
                jsonNode,
                new MethodConfig(Map.of()).toBuilder().tableHeaderIndex("1").build(),
                null);

        assertNotNull(result);
        assertTrue(result.isArray() && result.size() == 8);

        assertTrue("".equalsIgnoreCase(result.get(0).get("Some").asText()));
        assertTrue("Some".equalsIgnoreCase(result.get(3).get("Some").asText()));
    }

    @Test
    public void testTransformResponse_emptyRows_returnsIndices() throws JsonProcessingException {
        ObjectMapper objectMapper = new ObjectMapper();

        final String jsonString = "{\"valueRanges\":[" + "{\"range\":\"Sheet1!A1:D1\","
                + "\"majorDimension\":\"ROWS\","
                + "\"values\":[[\"Some\",\"123\",\"values\",\"to\"]]},"
                + "{\"range\":\"Sheet1!A2:D6\","
                + "\"majorDimension\":\"ROWS\","
                + "\"values\":[[],[],[]]}"
                + "]}";

        JsonNode jsonNode = objectMapper.readTree(jsonString);

        assertNotNull(jsonNode);

        RowsGetMethod rowsGetMethod = new RowsGetMethod(objectMapper);
        JsonNode result = rowsGetMethod.transformExecutionResponse(
                jsonNode,
                new MethodConfig(Map.of()).toBuilder().tableHeaderIndex("1").build(),
                null);

        assertNotNull(result);
        assertTrue(result.isArray());
        assertEquals(3, result.size());
        assertEquals(0, result.get(0).get(FieldName.ROW_INDEX).asInt());
    }

    @Test
    public void transformResponse() throws JsonProcessingException {
        ObjectMapper objectMapper = new ObjectMapper();

        final String jsonString = "{\"valueRanges\":\n" + "[ {\n"
                + "  \"range\" : \"Sheet1!A1:Z1\",\n"
                + "  \"majorDimension\" : \"ROWS\",\n"
                + "  \"values\" : [ [ \"The timeline includes other auxillary functions each team will need to perform such as supporting the community with feature requests, fixing bugs, clearing tech debt, improving performance, re-architecting parts of the codebase, writing documentation, etc.\" ] ]\n"
                + "}, {\n"
                + "  \"range\" : \"Sheet1!A2:Z4\",\n"
                + "  \"majorDimension\" : \"ROWS\",\n"
                + "  \"values\" : [ [ \"Quarter\", \"Projects\", \"Teams\", \"Frontend\", \"Backend\", \"QA\" ], [ \"\", \"Add 15 Widgets\", \"Widget Team\", \"0\", \"0\" ], [ \"\", \"Add 20 SAAS Integrations\", \"Integrations\", \"1\", \"1\", \"\", \"1\" ] ]\n"
                + "} ]}";

        JsonNode jsonNode = objectMapper.readTree(jsonString);

        assertNotNull(jsonNode);

        RowsGetMethod rowsGetMethod = new RowsGetMethod(objectMapper);
        JsonNode result = rowsGetMethod.transformExecutionResponse(
                jsonNode,
                new MethodConfig(Map.of()).toBuilder().tableHeaderIndex("1").build(),
                null);

        assertNotNull(result);
        assertTrue(result.isArray());
        assertEquals(3, result.size());
        assertEquals(0, result.get(0).get(FieldName.ROW_INDEX).asInt());
    }

    @Test
    public void testValidateExecutionMethodRequest_noSpreadsheetId_returnsException() throws JsonProcessingException {
        ObjectMapper objectMapper = new ObjectMapper();
        RowsGetMethod rowsGetMethod = new RowsGetMethod(objectMapper);
        TriggerRequestDTO triggerRequest = new TriggerRequestDTO();
        Map<String, Object> params = new HashMap<String, Object>();

        triggerRequest.setParameters(params);

        MethodConfig methodConfig = new MethodConfig(triggerRequest);
        final AppsmithPluginException exception = assertThrows(
                AppsmithPluginException.class, () -> rowsGetMethod.validateExecutionMethodRequest(methodConfig));

        assertEquals("Missing required field 'Spreadsheet Url'", exception.getMessage());
    }

    @Test
    public void testValidateExecutionMethodRequest_noSheetName_returnsException() throws JsonProcessingException {
        ObjectMapper objectMapper = new ObjectMapper();
        RowsGetMethod rowsGetMethod = new RowsGetMethod(objectMapper);
        TriggerRequestDTO triggerRequest = new TriggerRequestDTO();
        Map<String, Object> params = new HashMap<String, Object>();
        params.put("sheetUrl", "https://docs.google.com/spreadsheets/d/spreadsheetId/");

        triggerRequest.setParameters(params);

        MethodConfig methodConfig = new MethodConfig(triggerRequest);
        final AppsmithPluginException exception = assertThrows(
                AppsmithPluginException.class, () -> rowsGetMethod.validateExecutionMethodRequest(methodConfig));

        assertEquals("Missing required field 'Spreadsheet Name'", exception.getMessage());
    }

    @Test
    public void testValidateExecutionMethodRequest_noTableHeaderIndex_returnsException()
            throws JsonProcessingException {
        ObjectMapper objectMapper = new ObjectMapper();
        RowsGetMethod rowsGetMethod = new RowsGetMethod(objectMapper);
        TriggerRequestDTO triggerRequest = new TriggerRequestDTO();
        Map<String, Object> params = new HashMap<String, Object>();
        params.put("sheetUrl", "https://docs.google.com/spreadsheets/d/spreadsheetId/");
        params.put("queryFormat", "ROWS");
        params.put("sheetName", "sample_sheet_name");

        triggerRequest.setParameters(params);

        MethodConfig methodConfig = new MethodConfig(triggerRequest);
        final AppsmithPluginException exception = assertThrows(
                AppsmithPluginException.class, () -> rowsGetMethod.validateExecutionMethodRequest(methodConfig));

        assertEquals(
                "Unexpected value for table header index. Please use a number starting from 1", exception.getMessage());
    }

    @Test
    public void testValidateExecutionMethodRequest_allParamsPresent_returnsTrue() throws JsonProcessingException {
        ObjectMapper objectMapper = new ObjectMapper();
        RowsGetMethod rowsGetMethod = new RowsGetMethod(objectMapper);
        TriggerRequestDTO triggerRequest = new TriggerRequestDTO();
        Map<String, Object> params = new HashMap<String, Object>();
        params.put("sheetUrl", "https://docs.google.com/spreadsheets/d/spreadsheetId/");
        params.put("queryFormat", "ROWS");
        params.put("sheetName", "sample_sheet_name");
        params.put("tableHeaderIndex", 1);

        triggerRequest.setParameters(params);

        MethodConfig methodConfig = new MethodConfig(triggerRequest);
        Boolean actualResult = rowsGetMethod.validateExecutionMethodRequest(methodConfig);
        assertEquals(true, actualResult);
    }

    @Test
    public void testGetExecutionClient_sheetNameWithAmpersand_properlyUrlEncoded() {
        AtomicReference<URI> capturedUri = new AtomicReference<>();
        WebClient webClient = WebClient.builder()
                .exchangeFunction(clientRequest -> {
                    capturedUri.set(clientRequest.url());
                    return Mono.just(ClientResponse.create(HttpStatus.OK).build());
                })
                .build();

        MethodConfig methodConfig = MethodConfig.builder()
                .spreadsheetId("testSpreadsheetId")
                .sheetName("Sheet&27")
                .tableHeaderIndex("1")
                .queryFormat("ROWS")
                .build();

        RowsGetMethod rowsGetMethod = new RowsGetMethod(new ObjectMapper());
        rowsGetMethod.getExecutionClient(webClient, methodConfig).exchange().block();

        assertNotNull(capturedUri.get());
        String rawQuery = capturedUri.get().getRawQuery();
        assertTrue(
                rawQuery.contains("ranges='Sheet%2627'!1:1"),
                "Expected range parameter to be URL-encoded with %26 for ampersand, but got: " + rawQuery);
        assertTrue(
                rawQuery.contains("ranges='Sheet%2627'!A2:ZZZ"),
                "Expected range parameter to be URL-encoded with %26 for ampersand, but got: " + rawQuery);
    }

    @Test
    public void testGetExecutionClient_normalSheetName_properlyConstructed() {
        AtomicReference<URI> capturedUri = new AtomicReference<>();
        WebClient webClient = WebClient.builder()
                .exchangeFunction(clientRequest -> {
                    capturedUri.set(clientRequest.url());
                    return Mono.just(ClientResponse.create(HttpStatus.OK).build());
                })
                .build();

        MethodConfig methodConfig = MethodConfig.builder()
                .spreadsheetId("testSpreadsheetId")
                .sheetName("Sheet1")
                .tableHeaderIndex("1")
                .queryFormat("ROWS")
                .build();

        RowsGetMethod rowsGetMethod = new RowsGetMethod(new ObjectMapper());
        rowsGetMethod.getExecutionClient(webClient, methodConfig).exchange().block();

        assertNotNull(capturedUri.get());
        String rawQuery = capturedUri.get().getRawQuery();
        assertTrue(
                rawQuery.contains("ranges='Sheet1'!1:1"),
                "Expected range parameter to contain 'Sheet1'!1:1, but got: " + rawQuery);
        assertTrue(
                rawQuery.contains("ranges='Sheet1'!A2:ZZZ"),
                "Expected range parameter to contain 'Sheet1'!A2:ZZZ, but got: " + rawQuery);
    }

    @Test
    public void testGetExecutionClient_sheetNameWithSpaces_properlyUrlEncoded() {
        AtomicReference<URI> capturedUri = new AtomicReference<>();
        WebClient webClient = WebClient.builder()
                .exchangeFunction(clientRequest -> {
                    capturedUri.set(clientRequest.url());
                    return Mono.just(ClientResponse.create(HttpStatus.OK).build());
                })
                .build();

        MethodConfig methodConfig = MethodConfig.builder()
                .spreadsheetId("testSpreadsheetId")
                .sheetName("My Sheet")
                .tableHeaderIndex("1")
                .queryFormat("ROWS")
                .build();

        RowsGetMethod rowsGetMethod = new RowsGetMethod(new ObjectMapper());
        rowsGetMethod.getExecutionClient(webClient, methodConfig).exchange().block();

        assertNotNull(capturedUri.get());
        String rawQuery = capturedUri.get().getRawQuery();
        assertTrue(
                rawQuery.contains("ranges='My%20Sheet'!1:1"),
                "Expected range parameter to be URL-encoded with %20 for spaces, but got: " + rawQuery);
        assertTrue(
                rawQuery.contains("ranges='My%20Sheet'!A2:ZZZ"),
                "Expected range parameter to be URL-encoded with %20 for spaces, but got: " + rawQuery);
    }

    @Test
    void testGetExecutionClient_sheetNameWithPlus_properlyUrlEncoded() {
        // Given
        AtomicReference<URI> capturedUri = new AtomicReference<>();
        WebClient webClient = WebClient.builder()
                .exchangeFunction(clientRequest -> {
                    capturedUri.set(clientRequest.url());
                    return Mono.just(ClientResponse.create(HttpStatus.OK).build());
                })
                .build();

        MethodConfig methodConfig = MethodConfig.builder()
                .spreadsheetId("testSpreadsheetId")
                .sheetName("List+1 Test")
                .tableHeaderIndex("1")
                .queryFormat("ROWS")
                .build();

        RowsGetMethod rowsGetMethod = new RowsGetMethod(new ObjectMapper());

        // When
        rowsGetMethod.getExecutionClient(webClient, methodConfig).exchange().block();

        // Then
        assertNotNull(capturedUri.get());
        String rawQuery = capturedUri.get().getRawQuery();
        assertTrue(
                rawQuery.contains("ranges='List%2B1%20Test'!1:1"),
                "Expected range parameter to encode '+' as %2B and space as %20, but got: " + rawQuery);
        assertTrue(
                rawQuery.contains("ranges='List%2B1%20Test'!A2:ZZZ"),
                "Expected range parameter to encode '+' as %2B and space as %20, but got: " + rawQuery);
    }

    @Test
    void testGetExecutionClient_rangeFormatWithPlus_properlyUrlEncoded() {
        // Given
        AtomicReference<URI> capturedUri = new AtomicReference<>();
        WebClient webClient = WebClient.builder()
                .exchangeFunction(clientRequest -> {
                    capturedUri.set(clientRequest.url());
                    return Mono.just(ClientResponse.create(HttpStatus.OK).build());
                })
                .build();

        MethodConfig methodConfig = MethodConfig.builder()
                .spreadsheetId("testSpreadsheetId")
                .sheetName("A+B")
                .tableHeaderIndex("1")
                .queryFormat("RANGE")
                .spreadsheetRange("A1:C5")
                .build();

        RowsGetMethod rowsGetMethod = new RowsGetMethod(new ObjectMapper());

        // When
        rowsGetMethod.getExecutionClient(webClient, methodConfig).exchange().block();

        // Then
        assertNotNull(capturedUri.get());
        String rawQuery = capturedUri.get().getRawQuery();
        assertTrue(
                rawQuery.contains("ranges='A%2BB'!A1:C5"),
                "Expected RANGE query parameter to encode '+' as %2B, but got: " + rawQuery);
    }
}
