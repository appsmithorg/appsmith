package com.appsmith.external.helpers.restApiUtils.helpers;

import com.appsmith.external.exceptions.pluginExceptions.AppsmithPluginError;
import com.appsmith.external.exceptions.pluginExceptions.AppsmithPluginException;
import com.appsmith.external.helpers.restApiUtils.connections.APIConnection;
import com.appsmith.external.models.DatasourceConfiguration;
import com.appsmith.external.models.Property;
import org.springframework.util.StringUtils;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

import static org.springframework.util.CollectionUtils.isEmpty;

/**
 * Ties the credential material of a datasource to the origin of the datasource URL. The origin is the scheme, host
 * and port. The credential material is the datasource authentication, the datasource headers, the datasource query
 * parameters and the Appsmith signature.
 * <p>
 * Build the policy from the stored datasource configuration, before bindings are rendered and before pagination
 * replaces the datasource URL.
 */
public final class DatasourceOriginPolicy {

    public static final String ORIGIN_MISMATCH_ERROR_MSG =
            "This datasource sends its authentication, headers, and query parameters only to the scheme, host, and"
                    + " port of the datasource URL. The request URL points elsewhere. Change the path or the"
                    + " pagination URL so that the request stays on the datasource URL.";

    public static final String NO_FIXED_ORIGIN_ERROR_MSG =
            "This datasource has authentication, headers, or query parameters, and its URL does not give a fixed"
                    + " scheme, host, and port. Set a fixed scheme, host, and port in the datasource URL.";

    private static final String BINDING_START = "{{";
    private static final String SCHEME_SEPARATOR = "://";
    private static final URIUtils URI_UTILS = new URIUtils();
    private static final HeaderUtils HEADER_UTILS = new HeaderUtils();

    /**
     * Null when the datasource URL does not give a fixed origin.
     */
    private final Origin datasourceOrigin;

    private final String datasourceUserInfo;
    private final boolean hasCredentialMaterial;

    private DatasourceOriginPolicy(Origin datasourceOrigin, String datasourceUserInfo, boolean hasCredentialMaterial) {
        this.datasourceOrigin = datasourceOrigin;
        this.datasourceUserInfo = datasourceUserInfo;
        this.hasCredentialMaterial = hasCredentialMaterial;
    }

    public static DatasourceOriginPolicy from(
            DatasourceConfiguration datasourceConfiguration, APIConnection apiConnection) {
        URI schemeAndAuthority = parseSchemeAndAuthority(datasourceConfiguration.getUrl());
        Origin datasourceOrigin = originOf(schemeAndAuthority);
        String datasourceUserInfo = datasourceOrigin == null ? null : schemeAndAuthority.getRawUserInfo();
        boolean hasCredentialMaterial = apiConnection != null
                || hasNamedProperty(datasourceConfiguration.getHeaders())
                || hasNamedProperty(datasourceConfiguration.getQueryParameters())
                || HEADER_UTILS.isSendSessionEnabled(datasourceConfiguration);

        return new DatasourceOriginPolicy(datasourceOrigin, datasourceUserInfo, hasCredentialMaterial);
    }

    public boolean hasCredentialMaterial() {
        return hasCredentialMaterial;
    }

    /**
     * Refuses a request that would carry the credential material of the datasource to another origin. A datasource
     * without credential material accepts any request URL.
     *
     * @throws AppsmithPluginException when the datasource has credential material and its URL gives no fixed origin,
     *                                 or the request URL does not keep the origin and the user info of the
     *                                 datasource URL.
     */
    public void checkRequest(URI requestUri) {
        if (!hasCredentialMaterial) {
            return;
        }

        if (datasourceOrigin == null) {
            throw new AppsmithPluginException(
                    AppsmithPluginError.PLUGIN_DATASOURCE_ARGUMENT_ERROR, NO_FIXED_ORIGIN_ERROR_MSG);
        }

        if (!isSameOrigin(requestUri) || !Objects.equals(datasourceUserInfo, requestUri.getRawUserInfo())) {
            throw new AppsmithPluginException(
                    AppsmithPluginError.PLUGIN_EXECUTE_ARGUMENT_ERROR, ORIGIN_MISMATCH_ERROR_MSG);
        }
    }

    /**
     * @return true only when the datasource URL gives a fixed origin and the request URL has the same origin.
     */
    public boolean isSameOrigin(URI requestUri) {
        return datasourceOrigin != null && datasourceOrigin.equals(originOf(requestUri));
    }

    private static boolean hasNamedProperty(List<Property> properties) {
        return !isEmpty(properties)
                && properties.stream()
                        .anyMatch(property -> property != null && StringUtils.hasLength(property.getKey()));
    }

    /**
     * Reads only the scheme and the authority of the datasource URL, so that a binding in the path or the query of
     * the datasource URL does not hide the origin.
     *
     * @return null when the datasource URL is blank, has a binding in the scheme or the authority, or does not parse.
     */
    private static URI parseSchemeAndAuthority(String datasourceUrl) {
        if (!StringUtils.hasText(datasourceUrl)) {
            return null;
        }

        String url = URI_UTILS.addHttpToUrlWhenPrefixNotPresent(datasourceUrl.trim());
        int authorityStart = url.indexOf(SCHEME_SEPARATOR) + SCHEME_SEPARATOR.length();
        int authorityEnd = url.length();
        for (int index = authorityStart; index < url.length(); index++) {
            char character = url.charAt(index);
            if (character == '/' || character == '?' || character == '#') {
                authorityEnd = index;
                break;
            }
        }

        String schemeAndAuthority = url.substring(0, authorityEnd);
        if (schemeAndAuthority.contains(BINDING_START)) {
            return null;
        }

        try {
            return new URI(schemeAndAuthority);
        } catch (URISyntaxException e) {
            // No fixed origin. A datasource with credential material then refuses every request.
            return null;
        }
    }

    private static Origin originOf(URI uri) {
        if (uri == null || uri.getScheme() == null || uri.getHost() == null) {
            return null;
        }

        String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        if (host.length() > 1 && host.endsWith(".")) {
            host = host.substring(0, host.length() - 1);
        }

        int port = uri.getPort() == -1 ? defaultPort(scheme) : uri.getPort();

        return new Origin(scheme, host, port);
    }

    private static int defaultPort(String scheme) {
        return switch (scheme) {
            case "http" -> 80;
            case "https" -> 443;
            default -> -1;
        };
    }

    private record Origin(String scheme, String host, int port) {}
}
