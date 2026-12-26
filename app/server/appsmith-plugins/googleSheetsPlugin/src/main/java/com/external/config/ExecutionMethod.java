package com.external.config;

import com.appsmith.external.constants.DataType;
import com.appsmith.external.exceptions.pluginExceptions.AppsmithPluginError;
import com.appsmith.external.exceptions.pluginExceptions.AppsmithPluginException;
import com.appsmith.external.models.OAuth2;
import com.external.constants.ErrorMessages;
import com.external.plugins.exceptions.GSheetsPluginError;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.web.reactive.function.client.ExchangeStrategies;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.util.UriComponentsBuilder;
import org.springframework.web.util.UriUtils;
import reactor.core.Exceptions;
import reactor.core.publisher.Mono;

import java.net.MalformedURLException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

public interface ExecutionMethod {

    String BASE_SHEETS_API_URL = "https://sheets.googleapis.com/v4/spreadsheets/";

    String BASE_DRIVE_API_URL = "https://www.googleapis.com/drive/v3/files/";

    ExchangeStrategies EXCHANGE_STRATEGIES = ExchangeStrategies.builder()
            .codecs(configurer -> configurer.defaultCodecs().maxInMemorySize(/* 10MB */ 10 * 1024 * 1024))
            .build();

    default UriComponentsBuilder getBaseUriBuilder(String baseUri, String path) {
        return getBaseUriBuilder(baseUri, path, false);
    }

    default UriComponentsBuilder getBaseUriBuilder(String baseUri, String path, boolean isEncoded) {
        if (!isEncoded) {
            try {
                String decodedURL = URLDecoder.decode(baseUri + path, StandardCharsets.UTF_8);
                URL url = new URL(decodedURL);
                URI uri = new URI(
                        url.getProtocol(),
                        url.getUserInfo(),
                        url.getHost(),
                        url.getPort(),
                        url.getPath(),
                        url.getQuery(),
                        url.getRef());
                UriComponentsBuilder uriBuilder = UriComponentsBuilder.newInstance();
                return uriBuilder.uri(uri);
            } catch (URISyntaxException | MalformedURLException e) {
                throw Exceptions.propagate(new AppsmithPluginException(
                        AppsmithPluginError.PLUGIN_EXECUTE_ARGUMENT_ERROR,
                        ErrorMessages.UNABLE_TO_CREATE_URI_ERROR_MSG,
                        e.getMessage()));
            }
        } else {
            try {
                UriComponentsBuilder uriBuilder = UriComponentsBuilder.newInstance();
                return uriBuilder.uri(new URI(baseUri + path));
            } catch (URISyntaxException e) {
                throw Exceptions.propagate(new AppsmithPluginException(
                        AppsmithPluginError.PLUGIN_EXECUTE_ARGUMENT_ERROR,
                        ErrorMessages.UNABLE_TO_CREATE_URI_ERROR_MSG,
                        e.getMessage()));
            }
        }
    }

    /**
     * Builds a Google Sheets {@code values:batchGet} URI with percent-encoded {@code ranges} query parameters,
     * encoding literal {@code +} characters as {@code %2B} so Google Sheets does not interpret them as spaces.
     *
     * @param spreadsheetId Google Spreadsheet ID
     * @param ranges        A1-notation ranges to request
     * @return encoded {@link URI} safe for WebClient execution
     */
    default URI buildBatchGetUri(String spreadsheetId, List<String> ranges) {
        UriComponentsBuilder uriBuilder =
                getBaseUriBuilder(this.BASE_SHEETS_API_URL, spreadsheetId + "/values:batchGet");
        uriBuilder.queryParam("majorDimension", "ROWS");
        uriBuilder.queryParam("ranges", ranges);
        // Spring's RFC 3986 query encoder leaves '+' unencoded, which Google decodes as a space.
        return URI.create(uriBuilder.build().encode().toUriString().replace("+", "%2B"));
    }

    /**
     * Percent-encodes a Google Sheets range for placement inside a URL path segment, preserving spaces as
     * {@code %20} (unlike {@link java.net.URLEncoder}) and encoding literal {@code +} characters as {@code %2B}.
     *
     * @param range A1-notation sheet range
     * @return RFC 3986 path-segment-encoded string safe for pre-encoded URI construction
     */
    default String encodeSheetsPathSegment(String range) {
        if (range == null) {
            return "";
        }
        return UriUtils.encodePathSegment(range, StandardCharsets.UTF_8).replace("+", "%2B");
    }

    boolean validateExecutionMethodRequest(MethodConfig methodConfig);

    default Mono<Object> executePrerequisites(MethodConfig methodConfig, OAuth2 oauth2) {
        return Mono.just(true);
    }

    default WebClient.RequestHeadersSpec<?> getExecutionClient(WebClient webClient, MethodConfig methodConfig) {
        return null;
    }

    default JsonNode transformExecutionResponse(
            JsonNode response, MethodConfig methodConfig, Set<String> userAuthorizedSheetIds) {
        if (response == null) {
            throw Exceptions.propagate(new AppsmithPluginException(
                    GSheetsPluginError.QUERY_EXECUTION_FAILED, ErrorMessages.MISSING_VALID_RESPONSE_ERROR_MSG));
        }
        // By default, no transformation takes place
        return response;
    }

    /**
     * Method for custom DataType Mapping based on plugin,
     * so here in GoogleSheet, DataTypes like Integer, Long, Float will be processed as Double as required.
     * For example, another plugin may implement this method to process all DataType as String etc.
     * @return  -   Map containing custom DataType to be considered against input DataType.
     */
    default Map<DataType, DataType> getDataTypeConversionMap() {
        Map<DataType, DataType> conversionMap = new HashMap<DataType, DataType>();
        conversionMap.put(DataType.INTEGER, DataType.DOUBLE);
        conversionMap.put(DataType.LONG, DataType.DOUBLE);
        conversionMap.put(DataType.FLOAT, DataType.DOUBLE);
        return conversionMap;
    }
}
