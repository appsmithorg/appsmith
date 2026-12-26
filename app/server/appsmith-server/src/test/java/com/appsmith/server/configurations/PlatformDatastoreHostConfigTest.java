package com.appsmith.server.configurations;

import com.appsmith.server.configurations.PlatformDatastoreHostConfig.ObservingInetAddressResolver;
import com.appsmith.server.configurations.PlatformDatastoreHostConfig.PlatformMongoConnectionListener;
import com.appsmith.server.configurations.PlatformDatastoreHostConfig.PlatformMongoTopologyListener;
import com.appsmith.util.PlatformDatastoreHosts;
import com.appsmith.util.RestrictedHostFilter;
import com.mongodb.ConnectionString;
import com.mongodb.MongoClientSettings;
import com.mongodb.ServerAddress;
import com.mongodb.connection.ClusterConnectionMode;
import com.mongodb.connection.ClusterDescription;
import com.mongodb.connection.ClusterId;
import com.mongodb.connection.ClusterType;
import com.mongodb.connection.ConnectionId;
import com.mongodb.connection.ServerConnectionState;
import com.mongodb.connection.ServerDescription;
import com.mongodb.connection.ServerId;
import com.mongodb.event.ClusterDescriptionChangedEvent;
import com.mongodb.event.ClusterListener;
import com.mongodb.event.ConnectionClosedEvent;
import com.mongodb.event.ConnectionCreatedEvent;
import com.mongodb.event.ConnectionPoolListener;
import com.mongodb.event.ConnectionReadyEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.mongodb.autoconfigure.MongoAutoConfiguration;
import org.springframework.boot.mongodb.autoconfigure.MongoClientSettingsBuilderCustomizer;
import org.springframework.boot.mongodb.autoconfigure.MongoReactiveAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;

import static com.appsmith.util.PlatformDatastore.MONGODB;
import static com.appsmith.util.PlatformDatastore.POSTGRESQL;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

class PlatformDatastoreHostConfigTest {

    private final ApplicationContextRunner contextRunner =
            new ApplicationContextRunner().withUserConfiguration(PlatformDatastoreHostConfig.class);

    @BeforeEach
    void startWithEmptyRegistryAndPolicyOn() {
        PlatformDatastoreHosts.clearForTesting();
        RestrictedHostFilter.setSsrfFilterDisabledForTesting(false);
    }

    @AfterEach
    void restoreJvmDefaults() {
        PlatformDatastoreHosts.resetForTesting();
        RestrictedHostFilter.resetSsrfFilterDisabledForTesting();
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_registerPlatformDatabaseHosts_when_applicationStarts() {
        // When
        contextRunner
                .withPropertyValues("appsmith.db.url=mongodb://app:secret@10.9.7.1:27017,10.9.7.2:27017/appsmith")
                .run(context -> {
                    // Then
                    assertThat(context).hasNotFailed();
                    assertThat(RestrictedHostFilter.isPlatformDatastoreHost("10.9.7.1", MONGODB))
                            .isTrue();
                    assertThat(RestrictedHostFilter.isPlatformDatastoreHost("10.9.7.2", MONGODB))
                            .isTrue();
                    assertThat(RestrictedHostFilter.isPlatformDatastoreHost("10.9.7.3", MONGODB))
                            .isFalse();
                });
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_registerPostgresHost_when_platformRunsOnPostgres() {
        // Given
        PlatformDatastoreHostConfig config = new PlatformDatastoreHostConfig();
        ReflectionTestUtils.setField(config, "platformDatabaseUrl", "postgresql://app:secret@10.9.7.4:5432/appsmith");

        // When
        config.registerPlatformDatabaseWithHostPolicy();

        // Then
        assertThat(RestrictedHostFilter.isPlatformDatastoreHost("10.9.7.4", POSTGRESQL))
                .isTrue();
        assertThat(RestrictedHostFilter.isPlatformDatastoreHost("10.9.7.4", MONGODB))
                .isFalse();
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_failStartup_when_databaseUrlNamesNoHost() {
        // When
        contextRunner.withPropertyValues("appsmith.db.url=mongodb:///appsmith").run(context -> {
            // Then
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure())
                    .rootCause()
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("Could not read a host from the platform database URL for the restricted-host policy.");
        });
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_addTrackingToPlatformClientSettings_when_customizerRuns() {
        contextRunner
                .withPropertyValues("appsmith.db.url=mongodb://10.9.7.1:27017/appsmith")
                .run(context -> {
                    // Given
                    MongoClientSettingsBuilderCustomizer customizer =
                            context.getBean(MongoClientSettingsBuilderCustomizer.class);
                    ConnectionString connectionString =
                            new ConnectionString("mongodb://10.9.7.1:27017,10.9.7.2:27017/appsmith");

                    // When: the customizer runs before or after the connection string is applied
                    MongoClientSettings.Builder customizedFirst = MongoClientSettings.builder();
                    customizer.customize(customizedFirst);
                    MongoClientSettings.Builder customizedLast =
                            MongoClientSettings.builder().applyConnectionString(connectionString);
                    customizer.customize(customizedLast);

                    // Then: both keep the listeners, the resolver and the configured servers
                    for (MongoClientSettings settings : List.of(
                            customizedFirst
                                    .applyConnectionString(connectionString)
                                    .build(),
                            customizedLast.build())) {
                        assertThat(settings.getClusterSettings().getClusterListeners())
                                .filteredOn(PlatformMongoTopologyListener.class::isInstance)
                                .hasSize(1);
                        assertThat(settings.getConnectionPoolSettings().getConnectionPoolListeners())
                                .filteredOn(PlatformMongoConnectionListener.class::isInstance)
                                .hasSize(1);
                        assertThat(settings.getInetAddressResolver()).isInstanceOf(ObservingInetAddressResolver.class);
                        assertThat(settings.getClusterSettings().getHosts())
                                .containsExactly(
                                        new ServerAddress("10.9.7.1", 27017), new ServerAddress("10.9.7.2", 27017));
                    }
                });
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_trackServersOfTheClientsSpringBootBuilds_when_contextStarts() {
        // Given: no database URL is registered, so a host can only come from a client's own report.
        // The clients target a closed local port and never connect.
        contextRunner
                .withConfiguration(
                        AutoConfigurations.of(MongoAutoConfiguration.class, MongoReactiveAutoConfiguration.class))
                .withPropertyValues(
                        "spring.data.mongodb.uri=mongodb://localhost:1/appsmith?serverSelectionTimeoutMS=500")
                .run(context -> {
                    // When: Spring Boot builds the platform's blocking and reactive Mongo clients with the customizer
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(com.mongodb.client.MongoClient.class);
                    assertThat(context).hasSingleBean(com.mongodb.reactivestreams.client.MongoClient.class);

                    // Then: a client reported its server to the policy
                    await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(
                                    RestrictedHostFilter.isPlatformDatastoreHost("localhost", MONGODB))
                            .isTrue());
                });
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_publishClusterServers_when_clusterDescriptionChanges() {
        // Given
        PlatformMongoTopologyListener listener = new PlatformMongoTopologyListener();
        ClusterId clusterId = new ClusterId();

        // When: the driver reports two servers, then one, then none
        listener.clusterDescriptionChanged(new ClusterDescriptionChangedEvent(
                clusterId, clusterOf("m1.appsmith.test", "m2.appsmith.test"), clusterOf()));
        listener.clusterDescriptionChanged(new ClusterDescriptionChangedEvent(
                clusterId, clusterOf("m1.appsmith.test"), clusterOf("m1.appsmith.test", "m2.appsmith.test")));
        listener.clusterDescriptionChanged(
                new ClusterDescriptionChangedEvent(clusterId, clusterOf(), clusterOf("m1.appsmith.test")));

        // Then: the server that left is gone, and the empty report kept the last one
        assertThat(RestrictedHostFilter.isPlatformDatastoreHost("m1.appsmith.test", MONGODB))
                .isTrue();
        assertThat(RestrictedHostFilter.isPlatformDatastoreHost("m2.appsmith.test", MONGODB))
                .isFalse();
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_returnLookupUnchangedAndRecordIt_when_platformClientResolvesAHost() throws UnknownHostException {
        // Given: both hosts are already registered, so the policy would refuse them for a datasource
        ObservingInetAddressResolver resolver = new ObservingInetAddressResolver();
        PlatformDatastoreHosts.registerConfiguredUrl("mongodb://localhost:27017/appsmith");
        new PlatformMongoTopologyListener()
                .clusterDescriptionChanged(new ClusterDescriptionChangedEvent(
                        new ClusterId(), clusterOf("localhost", "10.9.7.5"), clusterOf()));

        // When
        List<InetAddress> resolved = resolver.lookupByName("localhost");
        List<InetAddress> literal = resolver.lookupByName("10.9.7.5");

        // Then: the platform's own client gets the plain lookup result, and the policy learns the addresses
        assertThat(resolved).containsExactlyElementsOf(Arrays.asList(InetAddress.getAllByName("localhost")));
        assertThat(literal).extracting(InetAddress::getHostAddress).containsExactly("10.9.7.5");
        assertThat(RestrictedHostFilter.isPlatformDatastoreHost("10.9.7.5", MONGODB))
                .isTrue();
        assertThatThrownBy(() -> RestrictedHostFilter.resolveAllIfAllowed("10.9.7.5", MONGODB))
                .isInstanceOf(UnknownHostException.class)
                .hasMessage(RestrictedHostFilter.HOST_NOT_ALLOWED);
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_surfaceLookupFailure_when_platformClientResolvesAnUnknownHost() {
        // When / Then: the driver sees its usual failure
        assertThatThrownBy(() -> new ObservingInetAddressResolver().lookupByName("no-such-host.appsmith.test"))
                .isInstanceOf(UnknownHostException.class);
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_keepRefusingAnAddress_when_aPooledConnectionThatCanUseItIsStillOpen() {
        contextRunner.run(context -> {
            // Given: the platform client's settings, a server it reports, and a pooled connection that opened while
            // the client resolved the server to the first address
            MongoClientSettings.Builder builder = MongoClientSettings.builder();
            context.getBean(MongoClientSettingsBuilderCustomizer.class).customize(builder);
            List<ConnectionPoolListener> poolListeners =
                    builder.build().getConnectionPoolSettings().getConnectionPoolListeners();
            ConnectionId connection =
                    new ConnectionId(new ServerId(new ClusterId(), new ServerAddress("m1.appsmith.test", 27017)));
            PlatformDatastoreHosts.replaceTopologyHosts(MONGODB, "client-1", List.of("m1.appsmith.test"));
            poolListeners.forEach(listener -> listener.connectionCreated(new ConnectionCreatedEvent(connection)));
            PlatformDatastoreHosts.recordResolvedAddresses(MONGODB, "m1.appsmith.test", addresses("10.9.7.6"));
            poolListeners.forEach(
                    listener -> listener.connectionReady(new ConnectionReadyEvent(connection.withServerValue(7), 1L)));

            // When: a later lookup by the client returns another address
            PlatformDatastoreHosts.recordResolvedAddresses(MONGODB, "m1.appsmith.test", addresses("10.9.7.7"));

            // Then: both addresses are refused
            assertThatThrownBy(() -> RestrictedHostFilter.resolveAllIfAllowed("10.9.7.6", MONGODB))
                    .isInstanceOf(UnknownHostException.class)
                    .hasMessage(RestrictedHostFilter.HOST_NOT_ALLOWED);
            assertThatThrownBy(() -> RestrictedHostFilter.resolveAllIfAllowed("10.9.7.7", MONGODB))
                    .isInstanceOf(UnknownHostException.class)
                    .hasMessage(RestrictedHostFilter.HOST_NOT_ALLOWED);

            // When: the pool closes that connection
            poolListeners.forEach(listener -> listener.connectionClosed(
                    new ConnectionClosedEvent(connection.withServerValue(7), ConnectionClosedEvent.Reason.IDLE)));

            // Then: the first address is allowed again, and the address of the latest lookup stays refused
            assertThat(RestrictedHostFilter.resolveAllIfAllowed("10.9.7.6", MONGODB))
                    .hasSize(1);
            assertThatThrownBy(() -> RestrictedHostFilter.resolveAllIfAllowed("10.9.7.7", MONGODB))
                    .isInstanceOf(UnknownHostException.class)
                    .hasMessage(RestrictedHostFilter.HOST_NOT_ALLOWED);
        });
    }

    @Test
    @DisplayName("GHSA-3jvg-r75w-78hj")
    void should_keepServersOfBothPlatformClients_when_theirReportsDiffer() {
        contextRunner.run(context -> {
            // Given: two platform clients built with the customizer, each with its own cluster listener
            MongoClientSettingsBuilderCustomizer customizer =
                    context.getBean(MongoClientSettingsBuilderCustomizer.class);
            MongoClientSettings.Builder firstBuilder = MongoClientSettings.builder();
            customizer.customize(firstBuilder);
            MongoClientSettings.Builder secondBuilder = MongoClientSettings.builder();
            customizer.customize(secondBuilder);
            List<ClusterListener> firstClient =
                    firstBuilder.build().getClusterSettings().getClusterListeners();
            List<ClusterListener> secondClient =
                    secondBuilder.build().getClusterSettings().getClusterListeners();
            ClusterId firstClusterId = new ClusterId();
            ClusterId secondClusterId = new ClusterId();

            // When: the first client reports two servers and resolves the second one, and the other client
            // reports only the first server
            firstClient.forEach(listener -> listener.clusterDescriptionChanged(new ClusterDescriptionChangedEvent(
                    firstClusterId, clusterOf("m1.appsmith.test", "m2.appsmith.test"), clusterOf())));
            PlatformDatastoreHosts.recordResolvedAddresses(MONGODB, "m2.appsmith.test", addresses("10.9.7.13"));
            secondClient.forEach(listener -> listener.clusterDescriptionChanged(
                    new ClusterDescriptionChangedEvent(secondClusterId, clusterOf("m1.appsmith.test"), clusterOf())));

            // Then: the second server is still registered, and its address is still refused
            assertThat(RestrictedHostFilter.isPlatformDatastoreHost("m2.appsmith.test", MONGODB))
                    .isTrue();
            assertThatThrownBy(() -> RestrictedHostFilter.resolveAllIfAllowed("10.9.7.13", MONGODB))
                    .isInstanceOf(UnknownHostException.class)
                    .hasMessage(RestrictedHostFilter.HOST_NOT_ALLOWED);

            // When: the first client stops reporting the second server too
            firstClient.forEach(listener -> listener.clusterDescriptionChanged(new ClusterDescriptionChangedEvent(
                    firstClusterId, clusterOf("m1.appsmith.test"), clusterOf("m1.appsmith.test", "m2.appsmith.test"))));

            // Then: the second server is no longer registered, and its address is allowed again
            assertThat(RestrictedHostFilter.isPlatformDatastoreHost("m2.appsmith.test", MONGODB))
                    .isFalse();
            assertThat(RestrictedHostFilter.resolveAllIfAllowed("10.9.7.13", MONGODB))
                    .hasSize(1);
        });
    }

    private static List<InetAddress> addresses(String... literals) throws UnknownHostException {
        final InetAddress[] addresses = new InetAddress[literals.length];
        for (int i = 0; i < literals.length; i++) {
            addresses[i] = InetAddress.getByName(literals[i]);
        }
        return List.of(addresses);
    }

    private static ClusterDescription clusterOf(String... hosts) {
        List<ServerDescription> servers = Arrays.stream(hosts)
                .map(host -> ServerDescription.builder()
                        .address(new ServerAddress(host, 27017))
                        .state(ServerConnectionState.CONNECTING)
                        .build())
                .toList();
        return new ClusterDescription(ClusterConnectionMode.MULTIPLE, ClusterType.UNKNOWN, servers);
    }
}
