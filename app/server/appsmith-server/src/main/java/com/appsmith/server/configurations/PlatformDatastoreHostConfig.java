package com.appsmith.server.configurations;

import com.appsmith.util.PlatformDatastore;
import com.appsmith.util.PlatformDatastoreHosts;
import com.mongodb.connection.ConnectionId;
import com.mongodb.connection.ServerDescription;
import com.mongodb.event.ClusterDescriptionChangedEvent;
import com.mongodb.event.ClusterListener;
import com.mongodb.event.ConnectionClosedEvent;
import com.mongodb.event.ConnectionCreatedEvent;
import com.mongodb.event.ConnectionPoolListener;
import com.mongodb.event.ConnectionReadyEvent;
import com.mongodb.spi.dns.InetAddressResolver;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.mongodb.autoconfigure.MongoClientSettingsBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.List;

/**
 * Tells the restricted host policy which hosts are the platform's own database, so that a datasource of the same type
 * cannot be pointed at it. The hosts are kept in {@link PlatformDatastoreHosts}.
 *
 * <p>Two things keep the entry current:
 * <ul>
 *     <li>At startup, the database URL the application resolved ({@code appsmith.db.url}) is registered, before any
 *     datasource is served.</li>
 *     <li>For MongoDB, each of the platform's own clients reports its servers, the addresses it connects to, and
 *     when its pooled connections open and close. A {@code mongodb+srv} URL names a service, and the servers behind
 *     it can change when a pod restarts or the replica set changes. The addresses a pooled connection got when it
 *     opened stay registered until it closes.</li>
 * </ul>
 * Spring Boot builds a reactive client and a blocking client, and applies the customizer to both. The platform's own
 * clients are only observed. Their lookups never go through the policy.
 */
@Configuration
@Slf4j
public class PlatformDatastoreHostConfig {

    @Value("${appsmith.db.url:}")
    private String platformDatabaseUrl;

    @PostConstruct
    public void registerPlatformDatabaseWithHostPolicy() {
        PlatformDatastoreHosts.registerConfiguredUrl(platformDatabaseUrl);
    }

    @Bean
    public MongoClientSettingsBuilderCustomizer platformMongoHostTrackingCustomizer() {
        return builder -> builder.applyToClusterSettings(
                        cluster -> cluster.addClusterListener(new PlatformMongoTopologyListener()))
                .applyToConnectionPoolSettings(
                        pool -> pool.addConnectionPoolListener(new PlatformMongoConnectionListener()))
                .inetAddressResolver(new ObservingInetAddressResolver());
    }

    /**
     * Publishes the servers of one platform MongoDB client whenever the driver's view of the cluster changes. The
     * driver's cluster id tells the clients apart.
     */
    static final class PlatformMongoTopologyListener implements ClusterListener {

        @Override
        public void clusterDescriptionChanged(ClusterDescriptionChangedEvent event) {
            final List<String> hosts = event.getNewDescription().getServerDescriptions().stream()
                    .map(ServerDescription::getAddress)
                    .map(address -> address.getHost())
                    .toList();
            PlatformDatastoreHosts.replaceTopologyHosts(
                    PlatformDatastore.MONGODB, event.getClusterId().getValue(), hosts);
        }
    }

    /**
     * Publishes when a pooled connection of a platform MongoDB client is created, ready and closed. The driver
     * reports the creation before the connection resolves its server, and reports every created connection as closed
     * later. Only pooled connections send these events. A failure to record an event never reaches the driver.
     */
    static final class PlatformMongoConnectionListener implements ConnectionPoolListener {

        @Override
        public void connectionCreated(ConnectionCreatedEvent event) {
            record(event.getConnectionId(), PlatformDatastoreHosts::recordConnectionCreated);
        }

        @Override
        public void connectionReady(ConnectionReadyEvent event) {
            record(event.getConnectionId(), PlatformDatastoreHosts::recordConnectionReady);
        }

        @Override
        public void connectionClosed(ConnectionClosedEvent event) {
            record(event.getConnectionId(), PlatformDatastoreHosts::recordConnectionClosed);
        }

        private static void record(ConnectionId connection, ConnectionRecorder recorder) {
            try {
                // The server value of the id changes when the connection opens. The local value does not, and
                // the driver gives every connection of every client a different one.
                recorder.record(
                        PlatformDatastore.MONGODB,
                        connection.getServerId().getAddress().getHost(),
                        connection.getLocalValue());
            } catch (RuntimeException e) {
                log.warn(
                        "Could not record a connection of the platform MongoDB client for the restricted-host policy.",
                        e);
            }
        }

        @FunctionalInterface
        private interface ConnectionRecorder {
            void record(PlatformDatastore datastore, String host, long connectionId);
        }
    }

    /**
     * Resolves a host the way the driver does by default, and records the result for the policy. It makes no policy
     * decision and always returns the lookup result unchanged.
     */
    static final class ObservingInetAddressResolver implements InetAddressResolver {

        @Override
        public List<InetAddress> lookupByName(String host) throws UnknownHostException {
            final List<InetAddress> addresses = Arrays.asList(InetAddress.getAllByName(host));
            try {
                PlatformDatastoreHosts.recordResolvedAddresses(PlatformDatastore.MONGODB, host, addresses);
            } catch (RuntimeException e) {
                log.warn(
                        "Could not record the addresses of a platform MongoDB host for the restricted-host policy.", e);
            }
            return addresses;
        }
    }
}
