package com.external.plugins.utils;

import com.appsmith.external.models.DBAuth;
import com.appsmith.external.models.DatasourceConfiguration;
import com.appsmith.external.models.Endpoint;
import com.appsmith.external.models.Property;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;

import static com.external.plugins.utils.DatasourceUtils.buildClientURI;
import static com.external.plugins.utils.DatasourceUtils.hostsFromDatasourceConfiguration;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;

public class DatasourceUtilsTest {

    @Test
    public void testBuildClientURI_withoutDbInfoAndPortsAndParams() {

        final String testUri = "mongodb://user:pass@host";
        final String resultUri = "mongodb://user:newPass@host/?authsource=admin&minpoolsize=0";

        DatasourceConfiguration datasourceConfiguration = new DatasourceConfiguration();
        final DBAuth dbAuth = new DBAuth();
        dbAuth.setPassword("newPass");
        datasourceConfiguration.setAuthentication(dbAuth);
        datasourceConfiguration.setProperties(List.of(new Property("0", "Yes"), new Property("1", testUri)));
        final String clientURI = buildClientURI(datasourceConfiguration);
        assertEquals(resultUri, clientURI);
    }

    @Test
    public void testBuildClientURI_withoutUserInfoAndAuthSource() {

        final String testUri = "mongodb://host:port/db?param";
        final String resultUri = "mongodb://host:port/db?param&authsource=admin&minpoolsize=0";

        DatasourceConfiguration datasourceConfiguration = new DatasourceConfiguration();
        final DBAuth dbAuth = new DBAuth();
        datasourceConfiguration.setAuthentication(dbAuth);
        datasourceConfiguration.setProperties(List.of(new Property("0", "Yes"), new Property("1", testUri)));
        final String clientURI = buildClientURI(datasourceConfiguration);
        assertEquals(resultUri, clientURI);
    }

    @Test
    public void testBuildClientURI_withUserInfoAndAuthSource() {

        final String testUri = "mongodb://user:pass@host:port/db?param&authSource=notAdmin";
        final String resultUri = "mongodb://user:newPass@host:port/db?param&authSource=notAdmin&minpoolsize=0";

        DatasourceConfiguration datasourceConfiguration = new DatasourceConfiguration();
        final DBAuth dbAuth = new DBAuth();
        dbAuth.setPassword("newPass");
        datasourceConfiguration.setAuthentication(dbAuth);
        datasourceConfiguration.setProperties(List.of(new Property("0", "Yes"), new Property("1", testUri)));
        final String clientURI = buildClientURI(datasourceConfiguration);
        assertEquals(resultUri, clientURI);
    }

    @Test
    public void testBuildClientURI_withUpperCaseCharacters_CaseRemainsUnchanged() {

        final String testUri = "mongodb://user:pass@host:port/db?Param&authSource=notAdmin";
        final String resultUri = "mongodb://user:newPass@host:port/db?Param&authSource=notAdmin&minpoolsize=0";

        DatasourceConfiguration datasourceConfiguration = new DatasourceConfiguration();
        final DBAuth dbAuth = new DBAuth();
        dbAuth.setPassword("newPass");
        datasourceConfiguration.setAuthentication(dbAuth);
        datasourceConfiguration.setProperties(List.of(new Property("0", "Yes"), new Property("1", testUri)));
        final String clientURI = buildClientURI(datasourceConfiguration);
        assertEquals(resultUri, clientURI);
    }

    private static DatasourceConfiguration uriConfiguration(String uri) {
        DatasourceConfiguration datasourceConfiguration = new DatasourceConfiguration();
        datasourceConfiguration.setProperties(
                List.of(new Property("isUriString", "Yes"), new Property("uriString", uri)));
        return datasourceConfiguration;
    }

    private static Endpoint endpoint(String host, Long port) {
        Endpoint endpoint = new Endpoint();
        endpoint.setHost(host);
        endpoint.setPort(port);
        return endpoint;
    }

    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                "mongodb://user:pass@one.internal:27017,two.internal:27018/db?retryWrites=true | one.internal,two.internal",
                "mongodb+srv://cluster0.example.net/db?retryWrites=true | cluster0.example.net",
                "mongodb://one.internal/db | one.internal",
                "mongodb://[fd00::5]:27017/db | [fd00::5]",
                "mongodb://10.0.0.5:27017/ | 10.0.0.5",
                "mongodb://cert-user@one.internal:27017/db?authMechanism=MONGODB-X509 | one.internal",
                "mongodb://cert-user@one.internal:27017,two.internal:27018/db | one.internal,two.internal",
            })
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_listEveryHost_when_connectionUriNamesHosts(String uri, String expectedHosts) {
        // When
        List<String> hosts = hostsFromDatasourceConfiguration(uriConfiguration(uri));

        // Then
        assertThat(hosts).containsExactly(expectedHosts.split(","));
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_listEndpointHosts_when_endpointsAreConfigured() {
        // Given
        DatasourceConfiguration datasourceConfiguration = new DatasourceConfiguration();
        datasourceConfiguration.setEndpoints(List.of(endpoint("one.internal", 27017L), endpoint("two.internal", null)));

        // When
        List<String> hosts = hostsFromDatasourceConfiguration(datasourceConfiguration);

        // Then
        assertThat(hosts).containsExactly("one.internal", "two.internal");
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_parseConnectionUri_when_endpointHostCarriesOne() {
        // Given: a user pasted a whole connection string into the host field
        DatasourceConfiguration datasourceConfiguration = new DatasourceConfiguration();
        datasourceConfiguration.setEndpoints(
                List.of(endpoint("mongodb://one.internal:27017,two.internal:27017/db", null)));

        // When
        List<String> hosts = hostsFromDatasourceConfiguration(datasourceConfiguration);

        // Then
        assertThat(hosts).containsExactly("one.internal", "two.internal");
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_returnNoHosts_when_uriModeHasNoReadableUri() {
        // When / Then
        assertThat(hostsFromDatasourceConfiguration(uriConfiguration(""))).isEmpty();
        assertThat(hostsFromDatasourceConfiguration(uriConfiguration("not a connection string")))
                .isEmpty();
    }
}
