package com.appsmith.util;

import com.appsmith.external.exceptions.pluginExceptions.AppsmithPluginException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

import static com.appsmith.util.PlatformDatastore.MONGODB;
import static com.appsmith.util.PlatformDatastore.POSTGRESQL;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PlatformDatastoreHostsTest {

    @BeforeEach
    void startWithEmptyRegistryAndPolicyOn() {
        PlatformDatastoreHosts.clearForTesting();
        RestrictedHostFilter.setSsrfFilterDisabledForTesting(false);
    }

    @AfterEach
    void restoreJvmDefaults() {
        PlatformDatastoreHosts.resetForTesting();
        RestrictedHostFilter.clearAlwaysAllowedHostsForTesting();
        RestrictedHostFilter.resetSsrfFilterDisabledForTesting();
    }

    private static Stream<Arguments> databaseUrls() {
        return Stream.of(
                Arguments.of("mongodb://db.internal:27017/appsmith", MONGODB, Set.of("db.internal")),
                Arguments.of("mongodb://one.internal", MONGODB, Set.of("one.internal")),
                Arguments.of(
                        "mongodb://app:s3cr%40t@one.internal:27017,two.internal/appsmith?replicaSet=rs0",
                        MONGODB, Set.of("one.internal", "two.internal")),
                Arguments.of(
                        "mongodb+srv://app:secret@Seed.DB.example.test./appsmith?ssl=false",
                        MONGODB,
                        Set.of("seed.db.example.test")),
                Arguments.of("mongodb://one.internal?replicaSet=rs0&appName=a/b", MONGODB, Set.of("one.internal")),
                Arguments.of(
                        "mongodb://10.9.0.1:27017,10.9.0.2:27018/appsmith", MONGODB, Set.of("10.9.0.1", "10.9.0.2")),
                Arguments.of(
                        "postgresql://postgres:secret@pg.internal:5432/appsmith", POSTGRESQL, Set.of("pg.internal")),
                Arguments.of("jdbc:postgresql://pg.internal/appsmith", POSTGRESQL, Set.of("pg.internal")));
    }

    @ParameterizedTest
    @MethodSource("databaseUrls")
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_readTypeAndHosts_when_parsingDatabaseUrl(String url, PlatformDatastore datastore, Set<String> hosts) {
        // When
        Optional<PlatformDatastoreHosts.ParsedUrl> parsed = PlatformDatastoreHosts.parse(url);

        // Then: only host names are kept, never the user name or the password
        assertThat(parsed).isPresent();
        assertThat(parsed.get().datastore()).isEqualTo(datastore);
        assertThat(parsed.get().hosts()).containsExactlyInAnyOrderElementsOf(hosts);
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_readBracketedIpv6Host_when_parsingDatabaseUrl() {
        // When
        PlatformDatastoreHosts.registerEnvironmentUrl("mongodb://app:secret@[fd00::10]:27017/appsmith");

        // Then
        assertThat(RestrictedHostFilter.isPlatformDatastoreHost("fd00::10", MONGODB))
                .isTrue();
        assertThat(RestrictedHostFilter.isPlatformDatastoreHost("[FD00:0:0:0:0:0:0:10]", MONGODB))
                .isTrue();
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"  ", "redis://cache.internal:6379", "db.internal:27017"})
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_readNothing_when_urlIsBlankOrForAnUntrackedDatastore(String url) {
        // When / Then
        assertThat(PlatformDatastoreHosts.parse(url)).isEmpty();
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_useOlderVariable_when_dbUrlVariableIsBlank() {
        // When / Then
        assertThat(PlatformDatastoreHosts.effectiveEnvironmentUrl(
                        "mongodb://new.internal/x", "mongodb://old.internal/x"))
                .isEqualTo("mongodb://new.internal/x");
        assertThat(PlatformDatastoreHosts.effectiveEnvironmentUrl(" ", "mongodb://old.internal/x"))
                .isEqualTo("mongodb://old.internal/x");
        assertThat(PlatformDatastoreHosts.effectiveEnvironmentUrl(null, null)).isNull();
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_replaceEnvironmentHosts_when_configuredUrlIsRegistered() {
        // Given: the environment named one database, and the application resolved another
        PlatformDatastoreHosts.registerEnvironmentUrl("mongodb://10.9.1.1:27017/appsmith");

        // When
        PlatformDatastoreHosts.registerConfiguredUrl("mongodb://10.9.1.2:27017/appsmith");

        // Then
        assertThat(RestrictedHostFilter.isPlatformDatastoreHost("10.9.1.2", MONGODB))
                .isTrue();
        assertThat(RestrictedHostFilter.isPlatformDatastoreHost("10.9.1.1", MONGODB))
                .isFalse();
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_refuseToRegister_when_configuredUrlNamesNoHost() {
        // When / Then
        assertThatThrownBy(() -> PlatformDatastoreHosts.registerConfiguredUrl("mongodb:///appsmith"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Could not read a host from the platform database URL for the restricted-host policy.");
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_leaveRegistryUnchanged_when_configuredUrlIsBlankOrUntracked() {
        // Given
        PlatformDatastoreHosts.registerEnvironmentUrl("mongodb://10.9.1.1:27017/appsmith");

        // When
        PlatformDatastoreHosts.registerConfiguredUrl("");
        PlatformDatastoreHosts.registerConfiguredUrl("redis://cache.internal:6379");

        // Then
        assertThat(RestrictedHostFilter.isPlatformDatastoreHost("10.9.1.1", MONGODB))
                .isTrue();
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_dropDepartedServerAndItsAddresses_when_topologyChanges() throws UnknownHostException {
        // Given: two reported servers with their addresses
        PlatformDatastoreHosts.replaceTopologyHosts(MONGODB, "client-1", List.of("M1.internal", "m2.internal"));
        PlatformDatastoreHosts.recordResolvedAddresses(MONGODB, "m1.internal", addresses("10.9.2.1"));
        PlatformDatastoreHosts.recordResolvedAddresses(MONGODB, "m2.internal", addresses("10.9.2.2"));

        // When: the second server leaves
        PlatformDatastoreHosts.replaceTopologyHosts(MONGODB, "client-1", List.of("m1.internal"));

        // Then
        assertThat(PlatformDatastoreHosts.matchesHost(MONGODB, "m1.internal")).isTrue();
        assertThat(PlatformDatastoreHosts.matchesHost(MONGODB, "10.9.2.1")).isTrue();
        assertThat(PlatformDatastoreHosts.matchesHost(MONGODB, "m2.internal")).isFalse();
        assertThat(PlatformDatastoreHosts.matchesHost(MONGODB, "10.9.2.2")).isFalse();
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_ignoreLookupResult_when_itsServerAlreadyLeft() throws UnknownHostException {
        // Given: a server that left the cluster
        PlatformDatastoreHosts.replaceTopologyHosts(MONGODB, "client-1", List.of("m1.internal", "m2.internal"));
        PlatformDatastoreHosts.replaceTopologyHosts(MONGODB, "client-1", List.of("m1.internal"));

        // When: a lookup for it finishes afterwards
        PlatformDatastoreHosts.recordResolvedAddresses(MONGODB, "m2.internal", addresses("10.9.2.2"));

        // Then: neither the name nor the address is refused
        assertThat(PlatformDatastoreHosts.matchesHost(MONGODB, "m2.internal")).isFalse();
        assertThat(PlatformDatastoreHosts.matchesHost(MONGODB, "10.9.2.2")).isFalse();
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_applyEarlierLookupResult_when_aLaterReportNamesItsServer() throws UnknownHostException {
        // Given: a lookup that finishes before any report names the server
        PlatformDatastoreHosts.replaceTopologyHosts(MONGODB, "client-1", List.of("seed.internal"));
        PlatformDatastoreHosts.recordResolvedAddresses(MONGODB, "m1.internal", addresses("10.9.2.1"));
        assertThat(PlatformDatastoreHosts.matchesHost(MONGODB, "10.9.2.1")).isFalse();

        // When
        PlatformDatastoreHosts.replaceTopologyHosts(MONGODB, "client-1", List.of("seed.internal", "m1.internal"));

        // Then
        assertThat(PlatformDatastoreHosts.matchesHost(MONGODB, "10.9.2.1")).isTrue();
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_boundUnnamedHosts_when_manyLookupsNameNoRegisteredServer() throws UnknownHostException {
        // Given
        PlatformDatastoreHosts.replaceTopologyHosts(MONGODB, "client-1", List.of("m1.internal"));
        PlatformDatastoreHosts.recordResolvedAddresses(MONGODB, "m1.internal", addresses("10.9.2.1"));

        // When: more unnamed hosts are recorded than the registry keeps
        for (int i = 0; i <= PlatformDatastoreHosts.MAX_UNNAMED_HOSTS; i++) {
            PlatformDatastoreHosts.recordResolvedAddresses(
                    MONGODB, "unnamed-" + i + ".internal", addresses("10.9.8.1"));
        }
        PlatformDatastoreHosts.replaceTopologyHosts(MONGODB, "client-1", List.of("m1.internal", "unnamed-0.internal"));

        // Then: the unnamed entries were dropped, and the named server kept its address
        assertThat(PlatformDatastoreHosts.matchesHost(MONGODB, "10.9.8.1")).isFalse();
        assertThat(PlatformDatastoreHosts.matchesHost(MONGODB, "10.9.2.1")).isTrue();
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_stopCountingClientAddresses_when_clientNoLongerReportsAConfiguredHost() throws UnknownHostException {
        // Given: a configured seed that the client reports at first, with the address the client got for it
        PlatformDatastoreHosts.registerEnvironmentUrl("mongodb://seed.appsmith.test:27017/appsmith");
        PlatformDatastoreHosts.replaceTopologyHosts(MONGODB, "client-1", List.of("seed.appsmith.test"));
        PlatformDatastoreHosts.recordResolvedAddresses(MONGODB, "seed.appsmith.test", addresses("10.9.3.2"));
        assertThat(PlatformDatastoreHosts.matchesHost(MONGODB, "10.9.3.2")).isTrue();

        // When: the client reports only the servers behind the seed, and never looks the seed up again
        PlatformDatastoreHosts.replaceTopologyHosts(MONGODB, "client-1", List.of("m1.appsmith.test"));

        // Then: the seed stays refused by name, and its old client address does not stay refused
        assertThat(PlatformDatastoreHosts.matchesHost(MONGODB, "seed.appsmith.test"))
                .isTrue();
        assertThat(PlatformDatastoreHosts.matchesHost(MONGODB, "10.9.3.2")).isFalse();
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_keepLastTopology_when_reportIsEmpty() {
        // Given
        PlatformDatastoreHosts.replaceTopologyHosts(MONGODB, "client-1", List.of("m1.internal"));

        // When: the client reports no servers, as it does while it reconnects or closes
        PlatformDatastoreHosts.replaceTopologyHosts(MONGODB, "client-1", List.of());

        // Then
        assertThat(PlatformDatastoreHosts.matchesHost(MONGODB, "m1.internal")).isTrue();
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_keepConfiguredHostAndItsAddresses_when_topologyDoesNotListIt() throws UnknownHostException {
        // Given: a configured seed name, as in a mongodb+srv URL, with an address from a refresh
        PlatformDatastoreHosts.registerEnvironmentUrl("mongodb+srv://seed.internal/appsmith");
        PlatformDatastoreHosts.record(MONGODB, "seed.internal", addresses("10.9.3.1"), false);

        // When: the client reports the servers behind the seed, twice
        PlatformDatastoreHosts.replaceTopologyHosts(MONGODB, "client-1", List.of("m1.internal", "m2.internal"));
        PlatformDatastoreHosts.replaceTopologyHosts(MONGODB, "client-1", List.of("m1.internal"));

        // Then
        assertThat(PlatformDatastoreHosts.matchesHost(MONGODB, "seed.internal")).isTrue();
        assertThat(PlatformDatastoreHosts.matchesHost(MONGODB, "10.9.3.1")).isTrue();
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_replaceAddresses_when_hostResolvesToANewAddress() throws UnknownHostException {
        // Given
        PlatformDatastoreHosts.replaceTopologyHosts(MONGODB, "client-1", List.of("m1.internal"));
        PlatformDatastoreHosts.recordResolvedAddresses(MONGODB, "m1.internal", addresses("10.9.4.1"));

        // When: the pod restarts with another address, then a lookup returns nothing
        PlatformDatastoreHosts.recordResolvedAddresses(MONGODB, "m1.internal", addresses("10.9.4.2"));
        PlatformDatastoreHosts.recordResolvedAddresses(MONGODB, "m1.internal", List.of());

        // Then
        assertThat(PlatformDatastoreHosts.matchesAnyAddress(
                        MONGODB, addresses("10.9.4.2").toArray(new InetAddress[0])))
                .isTrue();
        assertThat(PlatformDatastoreHosts.matchesAnyAddress(
                        MONGODB, addresses("10.9.4.1").toArray(new InetAddress[0])))
                .isFalse();
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_refuseHostAtCreateTime_when_itIsRegisteredForTheDatastoreType() throws UnknownHostException {
        // Given: a platform MongoDB known by a name, by a literal address, and by a recorded address
        PlatformDatastoreHosts.registerEnvironmentUrl(
                "mongodb://platform-db.appsmith.test:27017,10.9.5.1:27017/appsmith");
        PlatformDatastoreHosts.record(MONGODB, "platform-db.appsmith.test", addresses("10.9.5.2"), false);

        // When / Then
        for (String host : List.of("Platform-DB.appsmith.test.", "10.9.5.1", "10.9.5.2")) {
            assertThatThrownBy(() -> RestrictedHostFilter.assertHostAllowed(host, MONGODB))
                    .isInstanceOf(AppsmithPluginException.class)
                    .hasMessage(RestrictedHostFilter.HOST_NOT_ALLOWED);
        }
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_allowHost_when_itIsNotRegisteredOrTheTypeDiffers() {
        // Given
        PlatformDatastoreHosts.registerEnvironmentUrl("mongodb://10.9.5.1:27017/appsmith");

        // When / Then: another private address, the same address for another type, and the untyped check
        assertThatCode(() -> RestrictedHostFilter.assertHostAllowed("10.9.5.9", MONGODB))
                .doesNotThrowAnyException();
        assertThatCode(() -> RestrictedHostFilter.assertHostAllowed("10.9.5.1", POSTGRESQL))
                .doesNotThrowAnyException();
        assertThatCode(() -> RestrictedHostFilter.assertHostAllowed("10.9.5.1")).doesNotThrowAnyException();
        assertThat(RestrictedHostFilter.isHostBlocked("10.9.5.1")).isFalse();
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_allowRegisteredHost_when_policyIsOffOrHostIsOnTheTestAllowlist() throws UnknownHostException {
        // Given
        PlatformDatastoreHosts.registerEnvironmentUrl("mongodb://10.9.5.1:27017,10.9.5.3:27017/appsmith");

        // When / Then: the test allowlist exempts one host
        RestrictedHostFilter.setAlwaysAllowedHostsForTesting("10.9.5.3");
        assertThatCode(() -> RestrictedHostFilter.assertHostAllowed("10.9.5.3", MONGODB))
                .doesNotThrowAnyException();
        assertThat(RestrictedHostFilter.resolveAllIfAllowed("10.9.5.3", MONGODB))
                .hasSize(1);

        // When / Then: the kill switch exempts every host
        RestrictedHostFilter.setSsrfFilterDisabledForTesting(true);
        assertThatCode(() -> RestrictedHostFilter.assertHostAllowed("10.9.5.1", MONGODB))
                .doesNotThrowAnyException();
        assertThat(RestrictedHostFilter.resolveAllIfAllowed("10.9.5.1", MONGODB))
                .hasSize(1);
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_refuseHostAtCreateTime_when_itResolvesToWhereARegisteredNameResolvesNow() {
        // Given: a registered name with no recorded address yet. It resolves at check time.
        PlatformDatastoreHosts.registerEnvironmentUrl("postgresql://localhost:5432/appsmith");

        // When / Then
        assertThat(RestrictedHostFilter.isPlatformDatastoreHost("127.0.0.1", POSTGRESQL))
                .isTrue();
        assertThat(RestrictedHostFilter.isPlatformDatastoreHost("10.9.5.9", POSTGRESQL))
                .isFalse();
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_stopRefusingAnAddress_when_itsRegisteredHostResolvesElsewhereNow() throws UnknownHostException {
        // Given: a registered name whose last refresh result is no longer where the name resolves
        PlatformDatastoreHosts.registerEnvironmentUrl("postgresql://localhost:5432/appsmith");
        PlatformDatastoreHosts.record(POSTGRESQL, "localhost", addresses("10.9.5.7"), false);
        assertThat(PlatformDatastoreHosts.matchesHost(POSTGRESQL, "10.9.5.7")).isTrue();

        // When: a create-time check resolves the registered names again
        boolean refused = RestrictedHostFilter.isPlatformDatastoreHost("10.9.5.7", POSTGRESQL);

        // Then: the old address is free for another datastore, and the current one is refused
        assertThat(refused).isFalse();
        assertThat(RestrictedHostFilter.isPlatformDatastoreHost("127.0.0.1", POSTGRESQL))
                .isTrue();
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_keepRefusingAnAddress_when_platformClientRecordedItForAReportedServer() throws UnknownHostException {
        // Given: a server the platform's own client reports, with the address that client connected to.
        // DNS returns another address for that name now.
        PlatformDatastoreHosts.replaceTopologyHosts(POSTGRESQL, "client-1", List.of("localhost"));
        PlatformDatastoreHosts.recordResolvedAddresses(POSTGRESQL, "localhost", addresses("10.9.5.8"));

        // When: a create-time check resolves the registered names again
        boolean refused = RestrictedHostFilter.isPlatformDatastoreHost("10.9.5.8", POSTGRESQL);

        // Then: the address the client recorded is still refused, and so is the one the name resolves to now
        assertThat(refused).isTrue();
        assertThat(PlatformDatastoreHosts.matchesHost(POSTGRESQL, "10.9.5.8")).isTrue();
        assertThat(PlatformDatastoreHosts.matchesHost(POSTGRESQL, "127.0.0.1")).isTrue();

        // When: the client looks the server up again and gets one address
        PlatformDatastoreHosts.recordResolvedAddresses(POSTGRESQL, "localhost", addresses("10.9.5.9"));

        // Then: the client's result replaces what the client recorded before, and the refresh result stays
        assertThat(PlatformDatastoreHosts.matchesHost(POSTGRESQL, "10.9.5.9")).isTrue();
        assertThat(PlatformDatastoreHosts.matchesHost(POSTGRESQL, "10.9.5.8")).isFalse();
        assertThat(PlatformDatastoreHosts.matchesHost(POSTGRESQL, "127.0.0.1")).isTrue();
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_keepOnlyTheLatestRefreshResult_when_aReportedServerIsRefreshedRepeatedly() throws UnknownHostException {
        // Given: a server the platform's own client reports, with the address that client connected to
        PlatformDatastoreHosts.replaceTopologyHosts(MONGODB, "client-1", List.of("m1.appsmith.test"));
        PlatformDatastoreHosts.recordResolvedAddresses(MONGODB, "m1.appsmith.test", addresses("10.9.5.10"));

        // When: two refreshes get different addresses for it
        PlatformDatastoreHosts.record(MONGODB, "m1.appsmith.test", addresses("10.9.5.11"), false);
        PlatformDatastoreHosts.record(MONGODB, "m1.appsmith.test", addresses("10.9.5.12"), false);

        // Then: the client's address and the latest refresh result count, and the earlier refresh result does not
        assertThat(PlatformDatastoreHosts.matchesHost(MONGODB, "10.9.5.10")).isTrue();
        assertThat(PlatformDatastoreHosts.matchesHost(MONGODB, "10.9.5.12")).isTrue();
        assertThat(PlatformDatastoreHosts.matchesHost(MONGODB, "10.9.5.11")).isFalse();
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_refuseAtConnectTime_when_hostOrAddressIsRegisteredForTheDatastoreType() throws UnknownHostException {
        // Given
        PlatformDatastoreHosts.replaceTopologyHosts(MONGODB, "client-1", List.of("m1.internal"));
        PlatformDatastoreHosts.recordResolvedAddresses(MONGODB, "m1.internal", addresses("10.9.6.1"));

        // When / Then: the recorded address is refused, by itself and for the registered type only
        assertThatThrownBy(() -> RestrictedHostFilter.resolveAllIfAllowed("10.9.6.1", MONGODB))
                .isInstanceOf(UnknownHostException.class)
                .hasMessage(RestrictedHostFilter.HOST_NOT_ALLOWED);
        assertThat(RestrictedHostFilter.resolveAllIfAllowed("10.9.6.1", POSTGRESQL))
                .hasSize(1);
        assertThat(RestrictedHostFilter.resolveAllIfAllowed("10.9.6.1")).hasSize(1);
        assertThat(RestrictedHostFilter.resolveAllIfAllowed("10.9.6.9", MONGODB))
                .hasSize(1);
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_keepAddressOfAnOpenConnection_when_laterClientLookupsReturnOtherAddresses()
            throws UnknownHostException {
        // Given: a reported server, and a pooled connection that opened while the client got the first address
        PlatformDatastoreHosts.replaceTopologyHosts(MONGODB, "client-1", List.of("m1.internal"));
        PlatformDatastoreHosts.recordConnectionCreated(MONGODB, "M1.internal.", 1L);
        PlatformDatastoreHosts.recordResolvedAddresses(MONGODB, "m1.internal", addresses("10.9.6.11"));
        PlatformDatastoreHosts.recordConnectionReady(MONGODB, "m1.internal", 1L);

        // When: later lookups by the client return other addresses
        PlatformDatastoreHosts.recordResolvedAddresses(MONGODB, "m1.internal", addresses("10.9.6.12"));
        PlatformDatastoreHosts.recordResolvedAddresses(MONGODB, "m1.internal", addresses("10.9.6.13"));

        // Then: the connection's address and the latest result count, and the result in between does not
        assertThat(PlatformDatastoreHosts.matchesHost(MONGODB, "10.9.6.11")).isTrue();
        assertThat(PlatformDatastoreHosts.matchesHost(MONGODB, "10.9.6.12")).isFalse();
        assertThat(PlatformDatastoreHosts.matchesHost(MONGODB, "10.9.6.13")).isTrue();

        // When: the connection closes
        PlatformDatastoreHosts.recordConnectionClosed(MONGODB, "m1.internal", 1L);

        // Then: only the latest lookup result counts
        assertThat(PlatformDatastoreHosts.matchesHost(MONGODB, "10.9.6.11")).isFalse();
        assertThat(PlatformDatastoreHosts.matchesHost(MONGODB, "10.9.6.13")).isTrue();
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_keepEveryClientResultForAConnection_when_theyArriveWhileItOpens() throws UnknownHostException {
        // Given: a reported server, and a pooled connection that is opening
        PlatformDatastoreHosts.replaceTopologyHosts(MONGODB, "client-1", List.of("m1.internal"));
        PlatformDatastoreHosts.recordConnectionCreated(MONGODB, "m1.internal", 1L);

        // When: the client gets two results before the connection is ready, and one after
        PlatformDatastoreHosts.recordResolvedAddresses(MONGODB, "m1.internal", addresses("10.9.6.14"));
        PlatformDatastoreHosts.recordResolvedAddresses(MONGODB, "m1.internal", addresses("10.9.6.15"));
        PlatformDatastoreHosts.recordConnectionReady(MONGODB, "m1.internal", 1L);
        PlatformDatastoreHosts.recordResolvedAddresses(MONGODB, "m1.internal", addresses("10.9.6.16"));
        PlatformDatastoreHosts.recordResolvedAddresses(MONGODB, "m1.internal", addresses("10.9.6.17"));

        // Then: both results from the opening count, and of the later ones only the latest
        assertThat(PlatformDatastoreHosts.matchesHost(MONGODB, "10.9.6.14")).isTrue();
        assertThat(PlatformDatastoreHosts.matchesHost(MONGODB, "10.9.6.15")).isTrue();
        assertThat(PlatformDatastoreHosts.matchesHost(MONGODB, "10.9.6.16")).isFalse();
        assertThat(PlatformDatastoreHosts.matchesHost(MONGODB, "10.9.6.17")).isTrue();
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_dropAddressOfAClosedConnection_when_otherConnectionsUseAnotherAddress() throws UnknownHostException {
        // Given: two open connections that opened with different addresses
        PlatformDatastoreHosts.replaceTopologyHosts(MONGODB, "client-1", List.of("m1.internal"));
        PlatformDatastoreHosts.recordConnectionCreated(MONGODB, "m1.internal", 1L);
        PlatformDatastoreHosts.recordResolvedAddresses(MONGODB, "m1.internal", addresses("10.9.6.21"));
        PlatformDatastoreHosts.recordConnectionReady(MONGODB, "m1.internal", 1L);
        PlatformDatastoreHosts.recordConnectionCreated(MONGODB, "m1.internal", 2L);
        PlatformDatastoreHosts.recordResolvedAddresses(MONGODB, "m1.internal", addresses("10.9.6.22"));
        PlatformDatastoreHosts.recordConnectionReady(MONGODB, "m1.internal", 2L);
        PlatformDatastoreHosts.recordResolvedAddresses(MONGODB, "m1.internal", addresses("10.9.6.23"));

        // When: the first connection closes, and a connection that is not open is reported as ready and closed
        PlatformDatastoreHosts.recordConnectionClosed(MONGODB, "m1.internal", 1L);
        PlatformDatastoreHosts.recordConnectionReady(MONGODB, "m1.internal", 99L);
        PlatformDatastoreHosts.recordConnectionClosed(MONGODB, "m1.internal", 99L);

        // Then: the first connection's address stops counting, and the second connection keeps its own
        assertThat(PlatformDatastoreHosts.matchesHost(MONGODB, "10.9.6.21")).isFalse();
        assertThat(PlatformDatastoreHosts.matchesHost(MONGODB, "10.9.6.22")).isTrue();
        assertThat(PlatformDatastoreHosts.matchesHost(MONGODB, "10.9.6.23")).isTrue();
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_keepAddressOfAnOpenConnectionUntilItCloses_when_clientStopsReportingTheServer()
            throws UnknownHostException {
        // Given: two reported servers. Each has an open connection, and a later lookup returned another address.
        // The environment names the first server.
        PlatformDatastoreHosts.registerEnvironmentUrl("mongodb://m1.appsmith.test:27017/appsmith");
        PlatformDatastoreHosts.replaceTopologyHosts(
                MONGODB, "client-1", List.of("m1.appsmith.test", "m2.appsmith.test"));
        PlatformDatastoreHosts.recordConnectionCreated(MONGODB, "m1.appsmith.test", 1L);
        PlatformDatastoreHosts.recordResolvedAddresses(MONGODB, "m1.appsmith.test", addresses("10.9.6.31"));
        PlatformDatastoreHosts.recordConnectionReady(MONGODB, "m1.appsmith.test", 1L);
        PlatformDatastoreHosts.recordResolvedAddresses(MONGODB, "m1.appsmith.test", addresses("10.9.6.32"));
        PlatformDatastoreHosts.recordConnectionCreated(MONGODB, "m2.appsmith.test", 2L);
        PlatformDatastoreHosts.recordResolvedAddresses(MONGODB, "m2.appsmith.test", addresses("10.9.6.71"));
        PlatformDatastoreHosts.recordConnectionReady(MONGODB, "m2.appsmith.test", 2L);
        PlatformDatastoreHosts.recordResolvedAddresses(MONGODB, "m2.appsmith.test", addresses("10.9.6.72"));

        // When: the client stops reporting both servers
        PlatformDatastoreHosts.replaceTopologyHosts(MONGODB, "client-1", List.of("m3.appsmith.test"));

        // Then: the addresses of the open connections still count, and the latest lookup results do not
        assertThat(PlatformDatastoreHosts.matchesHost(MONGODB, "10.9.6.31")).isTrue();
        assertThat(PlatformDatastoreHosts.matchesHost(MONGODB, "10.9.6.71")).isTrue();
        assertThat(PlatformDatastoreHosts.matchesHost(MONGODB, "10.9.6.32")).isFalse();
        assertThat(PlatformDatastoreHosts.matchesHost(MONGODB, "10.9.6.72")).isFalse();

        // When: the connections close
        PlatformDatastoreHosts.recordConnectionClosed(MONGODB, "m1.appsmith.test", 1L);
        PlatformDatastoreHosts.recordConnectionClosed(MONGODB, "m2.appsmith.test", 2L);

        // Then: their addresses stop counting, and the server the environment names stays registered by name
        assertThat(PlatformDatastoreHosts.matchesHost(MONGODB, "10.9.6.31")).isFalse();
        assertThat(PlatformDatastoreHosts.matchesHost(MONGODB, "10.9.6.71")).isFalse();
        assertThat(PlatformDatastoreHosts.matchesHost(MONGODB, "m1.appsmith.test"))
                .isTrue();
        assertThat(PlatformDatastoreHosts.matchesHost(MONGODB, "m2.appsmith.test"))
                .isFalse();
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_countAddressOfAnOpenConnection_when_noSourceNamesAHostOfItsDatastore() throws UnknownHostException {
        // Given: an empty registry

        // When: the client opens a pooled connection before anything names a host
        PlatformDatastoreHosts.recordConnectionCreated(MONGODB, "m1.internal", 1L);
        PlatformDatastoreHosts.recordResolvedAddresses(MONGODB, "m1.internal", addresses("10.9.6.81"));
        PlatformDatastoreHosts.recordConnectionReady(MONGODB, "m1.internal", 1L);
        PlatformDatastoreHosts.recordResolvedAddresses(MONGODB, "m1.internal", addresses("10.9.6.82"));

        // Then: the connection's address counts for its datastore type only, and the later result does not
        assertThat(PlatformDatastoreHosts.matchesHost(MONGODB, "10.9.6.81")).isTrue();
        assertThat(PlatformDatastoreHosts.matchesHost(POSTGRESQL, "10.9.6.81")).isFalse();
        assertThat(PlatformDatastoreHosts.matchesHost(MONGODB, "10.9.6.82")).isFalse();
        assertThat(PlatformDatastoreHosts.matchesHost(MONGODB, "m1.internal")).isFalse();
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_keepUnnamedHostWithAnOpenConnection_when_unnamedHostsExceedTheLimit() throws UnknownHostException {
        // Given: a reported server, and a server that no source names with an open connection and its address
        PlatformDatastoreHosts.replaceTopologyHosts(MONGODB, "client-1", List.of("m1.internal"));
        PlatformDatastoreHosts.recordConnectionCreated(MONGODB, "departed.internal", 1L);
        PlatformDatastoreHosts.recordResolvedAddresses(MONGODB, "departed.internal", addresses("10.9.6.41"));
        PlatformDatastoreHosts.recordConnectionReady(MONGODB, "departed.internal", 1L);

        // When: more hosts that no source names are recorded than the registry keeps. One of them has an open
        // connection, which then closes. Then the client reports another of them.
        PlatformDatastoreHosts.recordConnectionCreated(MONGODB, "unnamed-0.internal", 2L);
        for (int i = 0; i <= PlatformDatastoreHosts.MAX_UNNAMED_HOSTS; i++) {
            PlatformDatastoreHosts.recordResolvedAddresses(
                    MONGODB, "unnamed-" + i + ".internal", addresses("10.9.6.42"));
        }
        PlatformDatastoreHosts.recordConnectionClosed(MONGODB, "unnamed-0.internal", 2L);
        PlatformDatastoreHosts.replaceTopologyHosts(MONGODB, "client-1", List.of("m1.internal", "unnamed-1.internal"));

        // Then: the close dropped the hosts without an open connection, and the open connection kept its address
        assertThat(PlatformDatastoreHosts.matchesHost(MONGODB, "10.9.6.42")).isFalse();
        assertThat(PlatformDatastoreHosts.matchesHost(MONGODB, "10.9.6.41")).isTrue();
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_keepServerAndItsClientAddress_when_anotherClientReportsAListWithoutIt() throws UnknownHostException {
        // Given: one client reports two servers, and a client resolved the second one
        PlatformDatastoreHosts.replaceTopologyHosts(MONGODB, "client-1", List.of("m1.internal", "m2.internal"));
        PlatformDatastoreHosts.recordResolvedAddresses(MONGODB, "m2.internal", addresses("10.9.6.91"));

        // When: another client reports only the first server, and then reports nothing
        PlatformDatastoreHosts.replaceTopologyHosts(MONGODB, "client-2", List.of("M1.internal."));
        PlatformDatastoreHosts.replaceTopologyHosts(MONGODB, "client-2", List.of());

        // Then: the second server and its address still count
        assertThat(PlatformDatastoreHosts.matchesHost(MONGODB, "m2.internal")).isTrue();
        assertThat(PlatformDatastoreHosts.matchesHost(MONGODB, "10.9.6.91")).isTrue();

        // When: the first client stops reporting the second server too
        PlatformDatastoreHosts.replaceTopologyHosts(MONGODB, "client-1", List.of("m1.internal"));

        // Then: the second server and its address stop counting
        assertThat(PlatformDatastoreHosts.matchesHost(MONGODB, "m2.internal")).isFalse();
        assertThat(PlatformDatastoreHosts.matchesHost(MONGODB, "10.9.6.91")).isFalse();
        assertThat(PlatformDatastoreHosts.matchesHost(MONGODB, "m1.internal")).isTrue();
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_ignoreTopologyReport_when_itNamesNoClient() {
        // Given: a server that one client reports
        PlatformDatastoreHosts.replaceTopologyHosts(MONGODB, "client-1", List.of("m1.internal"));

        // When: reports arrive without a client
        PlatformDatastoreHosts.replaceTopologyHosts(MONGODB, null, List.of("m2.internal"));
        PlatformDatastoreHosts.replaceTopologyHosts(MONGODB, " ", List.of("m3.internal"));

        // Then: only the first client's server counts
        assertThat(PlatformDatastoreHosts.matchesHost(MONGODB, "m1.internal")).isTrue();
        assertThat(PlatformDatastoreHosts.matchesHost(MONGODB, "m2.internal")).isFalse();
        assertThat(PlatformDatastoreHosts.matchesHost(MONGODB, "m3.internal")).isFalse();
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_dropTheClientThatReportedLongestAgo_when_moreClientsReportThanTheRegistryKeeps() {
        // Given: the first client reports its own server, and reports again after the second client
        PlatformDatastoreHosts.replaceTopologyHosts(MONGODB, "client-1", List.of("m1.internal"));
        PlatformDatastoreHosts.replaceTopologyHosts(MONGODB, "client-2", List.of("m2.internal"));
        PlatformDatastoreHosts.replaceTopologyHosts(MONGODB, "client-1", List.of("m1.internal"));

        // When: enough other clients report to exceed the limit by one
        for (int i = 3; i <= PlatformDatastoreHosts.MAX_TOPOLOGY_CLIENTS + 1; i++) {
            PlatformDatastoreHosts.replaceTopologyHosts(MONGODB, "client-" + i, List.of("shared.internal"));
        }

        // Then: the second client's server is dropped, and the others stay
        assertThat(PlatformDatastoreHosts.matchesHost(MONGODB, "m2.internal")).isFalse();
        assertThat(PlatformDatastoreHosts.matchesHost(MONGODB, "m1.internal")).isTrue();
        assertThat(PlatformDatastoreHosts.matchesHost(MONGODB, "shared.internal"))
                .isTrue();
    }

    private static List<InetAddress> addresses(String... literals) throws UnknownHostException {
        final InetAddress[] addresses = new InetAddress[literals.length];
        for (int i = 0; i < literals.length; i++) {
            addresses[i] = InetAddress.getByName(literals[i]);
        }
        return List.of(addresses);
    }
}
