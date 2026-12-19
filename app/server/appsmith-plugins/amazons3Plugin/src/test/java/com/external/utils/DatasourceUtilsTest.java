package com.external.utils;

import com.appsmith.external.exceptions.pluginExceptions.AppsmithPluginException;
import com.appsmith.external.models.DBAuth;
import com.appsmith.external.models.DatasourceConfiguration;
import com.appsmith.external.models.Endpoint;
import com.appsmith.external.models.Property;
import com.external.plugins.exceptions.S3ErrorMessages;
import com.external.utils.DatasourceUtils.S3ConnectionSettings;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DatasourceUtilsTest {

    @ParameterizedTest(name = "{0} -> {1}")
    @CsvSource({
        "10.0.0.255, true",
        "255.255.255.255, true",
        "0.0.0.0, true",
        "10.0.0.256, false",
        "256.0.0.1, false",
        "10.0.0, false",
        "10.0.0.5.1, false",
        "[::1], true",
        "minio.example.com, false"
    })
    void should_recognizeIpAddressOnlyWithOctetsUpTo255_when_hostIsChecked(String host, boolean expected) {
        // Given
        // the host

        // When
        boolean ipAddress = DatasourceUtils.isIpAddress(host);

        // Then
        assertThat(ipAddress).isEqualTo(expected);
    }

    /**
     * The service endpoint keeps the endpoint's scheme, host and port, and its path only when the bucket goes in the
     * path, without trailing slashes. Query, fragment and user info are dropped.
     */
    @ParameterizedTest(name = "{0} {1}")
    @CsvSource({
        "minio, https://minio.example.com:9000/base/path/, https://minio.example.com:9000/base/path, true",
        "minio, https://minio.example.com/base/path, https://minio.example.com/base/path, true",
        "minio, https://minio.example.com/, https://minio.example.com, true",
        "minio, http://10.0.0.5:9000/base/path//, http://10.0.0.5:9000/base/path, true",
        "minio, http://[::1]:9000/base/, http://[::1]:9000/base, true",
        "minio, https://endpoint-user:endpoint-pass@minio.example.com:9000/base/?x=1#frag,"
                + " https://minio.example.com:9000/base, true",
        "minio, minio.example.com:9000/base%20path/, https://minio.example.com:9000/base%20path, true",
        "other, http://10.0.0.5:9000/base/path/, http://10.0.0.5:9000/base/path, true",
        "other, https://objects.example.com/base/path, https://objects.example.com, false",
        "other, https://endpoint-user:endpoint-pass@objects.example.com:8443/base/?x=1#frag,"
                + " https://objects.example.com:8443, false",
        "google-cloud-storage, https://storage.googleapis.com/base/path/, https://storage.googleapis.com, false"
    })
    void should_keepSchemeHostPortAndPathStylePrefixOnly_when_endpointHasPathQueryFragmentOrUserInfo(
            String provider, String endpoint, String expectedEndpoint, boolean expectedPathStyle) {
        // Given
        DatasourceConfiguration configuration = datasourceConfiguration(provider, endpoint);

        // When
        S3ConnectionSettings settings = DatasourceUtils.getS3ConnectionSettings(configuration);

        // Then
        assertThat(settings.endpoint()).hasToString(expectedEndpoint);
        assertThat(settings.pathStyleAccess()).isEqualTo(expectedPathStyle);
    }

    @ParameterizedTest(name = "{0} -> region={1}, endpoint={2}")
    @CsvSource({
        "fra1.digitaloceanspaces.com, fra1, https://fra1.digitaloceanspaces.com",
        "https://nyc3.digitaloceanspaces.com/, nyc3, https://nyc3.digitaloceanspaces.com",
        "HTTPS://nyc3.digitaloceanspaces.com, nyc3, https://nyc3.digitaloceanspaces.com",
        "http://sfo3.digitaloceanspaces.com, sfo3, http://sfo3.digitaloceanspaces.com",
        "my-space.nyc3.digitaloceanspaces.com, nyc3, https://nyc3.digitaloceanspaces.com",
        "https://appsmithmedia.sfo3.digitaloceanspaces.com/, sfo3, https://sfo3.digitaloceanspaces.com",
        "http://my-space.fra1.digitaloceanspaces.com, fra1, http://fra1.digitaloceanspaces.com",
        "https://fra1.cdn.digitaloceanspaces.com, fra1, https://fra1.digitaloceanspaces.com",
        "https://appsmithmedia.sfo3.cdn.digitaloceanspaces.com, sfo3, https://sfo3.digitaloceanspaces.com",
        "https://cdn.nyc3.digitaloceanspaces.com/, nyc3, https://nyc3.digitaloceanspaces.com"
    })
    void should_extractRegionAndNormalizeServiceEndpoint_when_digitalOceanSpacesEndpointIsValid(
            String endpoint, String expectedRegion, String expectedServiceEndpoint) throws AppsmithPluginException {
        // Given
        DatasourceConfiguration configuration = datasourceConfiguration("digital-ocean-spaces", endpoint);

        // When
        S3ConnectionSettings settings = DatasourceUtils.getS3ConnectionSettings(configuration);

        // Then
        assertThat(settings.region().id()).isEqualTo(expectedRegion);
        assertThat(settings.endpoint()).hasToString(expectedServiceEndpoint);
        assertThat(settings.pathStyleAccess()).isFalse();
    }

    @ParameterizedTest(name = "invalid endpoint: {0}")
    @ValueSource(
            strings = {
                "digitaloceanspaces.com",
                "https://cdn.digitaloceanspaces.com",
                "appsmith..sfo3.digitaloceanspaces.com",
                "a.b.nyc3.digitaloceanspaces.com",
                "https://foo?x=bar.nyc3.digitaloceanspaces.com",
                "https://foo#frag.nyc3.digitaloceanspaces.com",
                "https://user:pass@nyc3.digitaloceanspaces.com",
                "https://nyc3.digitaloceanspaces.com/my-bucket",
                "ftp://nyc3.digitaloceanspaces.com",
                "https://nyc3.example.com"
            })
    void should_rejectEndpoint_when_digitalOceanSpacesEndpointIsInvalid(String endpoint) {
        // Given
        DatasourceConfiguration configuration = datasourceConfiguration("digital-ocean-spaces", endpoint);

        // When
        ThrowingCallable settingsLookup = () -> DatasourceUtils.getS3ConnectionSettings(configuration);

        // Then
        assertThatThrownBy(settingsLookup)
                .isInstanceOf(AppsmithPluginException.class)
                .hasMessage(S3ErrorMessages.INCORRECT_S3_ENDPOINT_URL_ERROR_MSG);
    }

    private static DatasourceConfiguration datasourceConfiguration(String provider, String endpoint) {
        DBAuth authentication = new DBAuth();
        authentication.setAuthType(DBAuth.Type.USERNAME_PASSWORD);
        authentication.setUsername("AKIAIOSFODNN7EXAMPLE");
        authentication.setPassword("test-secret-key");

        DatasourceConfiguration configuration = new DatasourceConfiguration();
        configuration.setAuthentication(authentication);
        ArrayList<Property> properties = new ArrayList<>();
        properties.add(null); // index 0 is not used.
        properties.add(new Property("s3Provider", provider));
        properties.add(new Property("customRegion", ""));
        properties.add(new Property("default bucket", "my-bucket"));
        configuration.setProperties(properties);
        configuration.setEndpoints(List.of(new Endpoint(endpoint, null)));
        return configuration;
    }
}
