package com.external.plugins;

import com.appsmith.util.RestrictedHostFilter;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RestrictedHostInetAddressResolverTest {

    private final RestrictedHostInetAddressResolver resolver = new RestrictedHostInetAddressResolver();

    @BeforeAll
    static void enableFilterForThisClass() {
        RestrictedHostFilter.setSsrfFilterDisabledForTesting(false);
        RestrictedHostFilter.setOwnHostsForTesting();
        RestrictedHostFilter.clearOwnResolvedIpsForTesting();
    }

    @AfterAll
    static void restoreSurefireDefault() {
        RestrictedHostFilter.resetSsrfFilterDisabledForTesting();
    }

    @BeforeEach
    void enforceMongoPolicyUnlessATestTurnsItOff() {
        MongoHostPolicy.setDisabledForTesting(false);
    }

    @AfterEach
    void clearTestOverrides() {
        MongoHostPolicy.resetDisabledForTesting();
        RestrictedHostFilter.clearAlwaysAllowedHostsForTesting();
        RestrictedHostFilter.setSsrfFilterDisabledForTesting(false);
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_refuseLookup_when_resolvedAddressIsBlocked() {
        // When / Then
        assertThatThrownBy(() -> resolver.lookupByName("169.254.169.254"))
                .isInstanceOf(UnknownHostException.class)
                .hasMessage(RestrictedHostFilter.HOST_NOT_ALLOWED);
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_refuseLookup_when_addressBelongsToPlatformDatabase() {
        // When / Then: the address is private, and it is a host of the platform database, see APPSMITH_DB_URL in
        // pom.xml
        assertThatThrownBy(() -> resolver.lookupByName("10.255.255.1"))
                .isInstanceOf(UnknownHostException.class)
                .hasMessage(RestrictedHostFilter.HOST_NOT_ALLOWED);
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_returnAddresses_when_privateAddressIsNotThePlatformDatabase() throws UnknownHostException {
        // When
        List<InetAddress> addresses = resolver.lookupByName("10.255.255.2");

        // Then
        assertThat(addresses).extracting(InetAddress::getHostAddress).containsExactly("10.255.255.2");
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_refuseLookup_when_hostnameResolvesToBlockedAddress() {
        // When / Then
        assertThatThrownBy(() -> resolver.lookupByName("localhost"))
                .isInstanceOf(UnknownHostException.class)
                .hasMessage(RestrictedHostFilter.HOST_NOT_ALLOWED);
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_returnAddresses_when_hostIsAllowed() throws UnknownHostException {
        // Given: the loopback fixture is explicitly allowed, as a Testcontainers host would be
        RestrictedHostFilter.setAlwaysAllowedHostsForTesting("127.0.0.1");

        // When
        List<InetAddress> addresses = resolver.lookupByName("127.0.0.1");

        // Then
        assertThat(addresses).isNotEmpty().allMatch(InetAddress::isLoopbackAddress);
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_returnAddresses_when_filterIsDisabled() throws UnknownHostException {
        // Given: the operator kill switch is on
        RestrictedHostFilter.setSsrfFilterDisabledForTesting(true);

        // When
        List<InetAddress> addresses = resolver.lookupByName("127.0.0.1");

        // Then
        assertThat(addresses).isNotEmpty();
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_returnAddresses_when_mongoSwitchIsOn() throws UnknownHostException {
        // Given: the policy is on for other plugins and the operator turned it off for Mongo
        MongoHostPolicy.setDisabledForTesting(true);
        try {
            // When
            List<InetAddress> addresses = resolver.lookupByName("169.254.169.254");

            // Then
            assertThat(addresses).extracting(InetAddress::getHostAddress).containsExactly("169.254.169.254");
        } finally {
            MongoHostPolicy.resetDisabledForTesting();
        }
    }
}
