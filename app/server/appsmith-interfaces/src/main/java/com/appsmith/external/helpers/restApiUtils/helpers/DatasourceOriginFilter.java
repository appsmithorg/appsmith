package com.appsmith.external.helpers.restApiUtils.helpers;

import com.appsmith.external.helpers.restApiUtils.connections.APIConnection;
import com.appsmith.external.models.ActionConfiguration;
import com.appsmith.external.models.DatasourceConfiguration;
import com.appsmith.external.models.Property;
import org.springframework.util.StringUtils;
import org.springframework.web.reactive.function.client.ClientRequest;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.ExchangeFilterFunction;
import org.springframework.web.reactive.function.client.ExchangeFunction;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

import static com.appsmith.external.helpers.restApiUtils.helpers.RestAPIActivateUtils.SIGNATURE_HEADER_NAME;
import static org.springframework.util.CollectionUtils.isEmpty;

/**
 * Applies the datasource authentication, the datasource headers and the Appsmith signature only to a request that
 * goes to the origin of the datasource URL. The filter runs for every request of the client, which includes every
 * redirect hop.
 * <p>
 * A request to another origin is sent without the datasource authentication, without the Appsmith signature, and
 * without the datasource headers. A header that the action also sets holds the value of the action, so it stays.
 */
public class DatasourceOriginFilter implements ExchangeFilterFunction {

    private static final HeaderUtils HEADER_UTILS = new HeaderUtils();

    private final DatasourceOriginPolicy originPolicy;
    private final APIConnection apiConnection;
    private final Set<String> datasourceOnlyHeaderNames;

    public DatasourceOriginFilter(
            DatasourceOriginPolicy originPolicy,
            APIConnection apiConnection,
            DatasourceConfiguration datasourceConfiguration,
            ActionConfiguration actionConfiguration) {
        this.originPolicy = Objects.requireNonNull(originPolicy, "originPolicy");
        this.apiConnection = apiConnection;
        this.datasourceOnlyHeaderNames = getDatasourceOnlyHeaderNames(datasourceConfiguration, actionConfiguration);
    }

    @Override
    public Mono<ClientResponse> filter(ClientRequest request, ExchangeFunction next) {
        if (originPolicy.isSameOrigin(request.url())) {
            return apiConnection == null ? next.exchange(request) : apiConnection.filter(request, next);
        }

        if (datasourceOnlyHeaderNames.isEmpty()) {
            return next.exchange(request);
        }

        ClientRequest requestWithoutDatasourceHeaders = ClientRequest.from(request)
                .headers(headers -> datasourceOnlyHeaderNames.forEach(headers::remove))
                .build();

        return next.exchange(requestWithoutDatasourceHeaders);
    }

    private static Set<String> getDatasourceOnlyHeaderNames(
            DatasourceConfiguration datasourceConfiguration, ActionConfiguration actionConfiguration) {
        Set<String> headerNames = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        headerNames.addAll(getHeaderNames(datasourceConfiguration.getHeaders()));
        headerNames.removeAll(getHeaderNames(actionConfiguration.getHeaders()));

        // The signature is added after the action headers, so it replaces an action header of the same name.
        if (HEADER_UTILS.isSendSessionEnabled(datasourceConfiguration)) {
            headerNames.add(SIGNATURE_HEADER_NAME);
        }

        return headerNames;
    }

    private static Set<String> getHeaderNames(List<Property> headers) {
        Set<String> headerNames = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        if (!isEmpty(headers)) {
            headers.stream()
                    .filter(header -> header != null && StringUtils.hasLength(header.getKey()))
                    .forEach(header -> headerNames.add(header.getKey()));
        }

        return headerNames;
    }
}
