package com.appsmith.util;

import lombok.extern.slf4j.Slf4j;
import org.springframework.util.StringUtils;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The hosts of the datastores that the platform runs for its own state, by {@link PlatformDatastore} type.
 *
 * <p>A datasource plugin refuses the hosts of its own datastore type through
 * {@link RestrictedHostFilter#assertHostAllowed(String, PlatformDatastore)} at create time and
 * {@link RestrictedHostFilter#resolveAllIfAllowed(String, PlatformDatastore)} at connect time. Other policy consumers
 * do not read this registry.
 *
 * <p>Hosts come from three sources, kept apart under each type:
 * <ul>
 *     <li>{@link #SOURCE_ENVIRONMENT}: the database URL in the process environment, read once when this class loads.
 *     It applies until the application registers its own value.</li>
 *     <li>{@link #SOURCE_CONFIGURATION}: the database URL the application resolved, from
 *     {@link #registerConfiguredUrl(String)}. It replaces the environment source.</li>
 *     <li>{@link #SOURCE_TOPOLOGY}: the servers the platform's own clients report, from
 *     {@link #replaceTopologyHosts(PlatformDatastore, String, Collection)}. The platform can have more than one
 *     client. Each client's list is kept apart, and a server counts while any client reports it.</li>
 * </ul>
 * Addresses are kept per host, in two groups: the ones a platform client got, from
 * {@link #recordResolvedAddresses(PlatformDatastore, String, Collection)}, and the ones a refresh got, from
 * {@link #refreshAddresses(PlatformDatastore)}. A refresh replaces the earlier refresh result. A client lookup
 * replaces the earlier client result, whichever client made it. The addresses the clients got while a pooled
 * connection was opening are also kept until that connection closes, from
 * {@link #recordConnectionCreated(PlatformDatastore, String, long)},
 * {@link #recordConnectionReady(PlatformDatastore, String, long)} and
 * {@link #recordConnectionClosed(PlatformDatastore, String, long)}. Only pooled connections are followed: the
 * driver reports these events for no other connection. A refreshed address counts while any source names its
 * host. The latest client result counts while a client reports its host, because a client looks up only the
 * servers it reports. An address can arrive before the report that names its host, and a lookup can finish after
 * its host left, so the two are matched when the snapshot is published. The addresses of an open pooled
 * connection count until it closes, also after the clients stop reporting its host.
 *
 * <p>Readers use an immutable snapshot and do no DNS. Only host names and addresses are kept. A database URL is never
 * stored or logged, because it can carry credentials.
 *
 * <p>The {@link PlatformDatastore#POSTGRESQL} entries are registration data only: the configured host and its
 * addresses at startup. No plugin reads them, and nothing refreshes them.
 */
@Slf4j
public final class PlatformDatastoreHosts {

    static final String SOURCE_ENVIRONMENT = "environment";
    static final String SOURCE_CONFIGURATION = "configuration";
    static final String SOURCE_TOPOLOGY = "topology";

    /**
     * How many hosts with addresses, no source that names them and no open pooled connection are kept while their
     * report is awaited.
     */
    static final int MAX_UNNAMED_HOSTS = 32;

    /** How many clients' server lists are kept. The client that reported longest ago goes first. */
    static final int MAX_TOPOLOGY_CLIENTS = 8;

    private static final Object LOCK = new Object();

    /** Guarded by {@link #LOCK}. Type, then source, then canonical hosts. */
    private static final Map<PlatformDatastore, Map<String, Set<String>>> hostsBySource =
            new EnumMap<>(PlatformDatastore.class);

    /**
     * Guarded by {@link #LOCK}. Type, then canonical host, then its canonical addresses. It can hold hosts that no
     * source names: up to {@link #MAX_UNNAMED_HOSTS} of them, and the ones with an open pooled connection.
     */
    private static final Map<PlatformDatastore, Map<String, HostAddresses>> addressesByHost =
            new EnumMap<>(PlatformDatastore.class);

    /**
     * Guarded by {@link #LOCK}. Type, then client, then the canonical hosts that client reports, with the client
     * that reported last at the end. Their union is the {@link #SOURCE_TOPOLOGY} source.
     */
    private static final Map<PlatformDatastore, Map<String, Set<String>>> topologyByClient =
            new EnumMap<>(PlatformDatastore.class);

    private static volatile Map<PlatformDatastore, Snapshot> snapshots = Collections.emptyMap();

    static {
        seedFromEnvironment();
    }

    private PlatformDatastoreHosts() {}

    record ParsedUrl(PlatformDatastore datastore, Set<String> hosts) {}

    private record Snapshot(Set<String> hosts, Set<String> addresses) {}

    /** The addresses of one host: from a refresh, and from the platform's own clients. Guarded by {@link #LOCK}. */
    private static final class HostAddresses {

        /** The latest refresh result. */
        private Set<String> refreshed = Collections.emptySet();

        /** The result of the latest lookup by a platform client. */
        private Set<String> latestClientLookup = Collections.emptySet();

        /** The open pooled connections of the platform's own clients, by connection id. The pools' sizes bound it. */
        private final Map<Long, PooledConnection> openConnections = new HashMap<>();

        private void recordClientLookup(Set<String> addresses) {
            latestClientLookup = Collections.unmodifiableSet(addresses);
            for (PooledConnection connection : openConnections.values()) {
                if (connection.opening) {
                    connection.addresses.addAll(addresses);
                }
            }
        }

        /** Forgets the latest lookup result of the platform's own clients. */
        private void forgetLatestLookup() {
            latestClientLookup = Collections.emptySet();
        }

        private boolean isEmpty() {
            return refreshed.isEmpty() && latestClientLookup.isEmpty() && openConnections.isEmpty();
        }
    }

    /**
     * A pooled connection of a platform client. It resolves its host once, while it opens. The registry does
     * not know which lookup was its own, so it keeps every result the clients got for the host in that time.
     */
    private static final class PooledConnection {
        private boolean opening = true;
        private final Set<String> addresses = new HashSet<>();
    }

    /**
     * Registers the database URL the application uses. Call it at startup, before the application serves requests: it
     * resolves the hosts once, which blocks.
     *
     * @throws IllegalArgumentException when the URL is for a tracked datastore type and no host can be read from it,
     *     so that the application does not start with its database missing from the policy
     */
    public static void registerConfiguredUrl(String url) {
        final Optional<ParsedUrl> parsed = parse(url);
        if (parsed.isEmpty()) {
            return;
        }
        final PlatformDatastore datastore = parsed.get().datastore();
        final Set<String> hosts = parsed.get().hosts();
        if (hosts.isEmpty()) {
            throw new IllegalArgumentException(
                    "Could not read a host from the platform database URL for the restricted-host policy.");
        }
        synchronized (LOCK) {
            hostsBySource.values().forEach(sources -> sources.remove(SOURCE_ENVIRONMENT));
            hostsBySource.computeIfAbsent(datastore, key -> new HashMap<>()).put(SOURCE_CONFIGURATION, hosts);
            publish();
        }
        refreshAddresses(datastore);
    }

    /**
     * Replaces the servers that one of the platform's own clients reports for a datastore. A host counts while any
     * client reports it. A host that no client reports any more loses the latest lookup result the clients got for
     * it. Its open pooled connections keep their addresses until they close. It keeps its refreshed addresses only
     * while another source still names it. An empty report keeps that client's last one, so that a client that is
     * reconnecting or closing does not clear the entries.
     *
     * @param client a value that identifies the client among the platform's clients
     */
    public static void replaceTopologyHosts(PlatformDatastore datastore, String client, Collection<String> hosts) {
        final Set<String> canonicalHosts = canonicalize(hosts);
        if (datastore == null || !StringUtils.hasText(client) || canonicalHosts.isEmpty()) {
            return;
        }
        synchronized (LOCK) {
            final Map<String, Set<String>> hostsByClient =
                    topologyByClient.computeIfAbsent(datastore, key -> new LinkedHashMap<>());
            hostsByClient.remove(client);
            hostsByClient.put(client, canonicalHosts);
            if (hostsByClient.size() > MAX_TOPOLOGY_CLIENTS) {
                hostsByClient.remove(hostsByClient.keySet().iterator().next());
            }
            final Set<String> reportedByAnyClient = new HashSet<>();
            hostsByClient.values().forEach(reportedByAnyClient::addAll);
            applyTopologyHosts(datastore, reportedByAnyClient);
            publish();
        }
    }

    /** Caller holds {@link #LOCK}. Sets the hosts the clients report, and clears what the hosts that left lose. */
    private static void applyTopologyHosts(PlatformDatastore datastore, Set<String> canonicalHosts) {
        final Map<String, Set<String>> sources = hostsBySource.computeIfAbsent(datastore, key -> new HashMap<>());
        final Set<String> noLongerReported =
                new HashSet<>(sources.getOrDefault(SOURCE_TOPOLOGY, Collections.emptySet()));
        noLongerReported.removeAll(canonicalHosts);
        sources.put(SOURCE_TOPOLOGY, canonicalHosts);
        final Map<String, HostAddresses> addresses = addressesByHost.get(datastore);
        if (addresses == null) {
            return;
        }
        final Set<String> namedHosts = namedHosts(datastore);
        for (String host : noLongerReported) {
            final HostAddresses recorded = addresses.get(host);
            if (recorded == null) {
                continue;
            }
            recorded.forgetLatestLookup();
            if (!namedHosts.contains(host)) {
                recorded.refreshed = Collections.emptySet();
            }
            if (recorded.isEmpty()) {
                addresses.remove(host);
            }
        }
    }

    /**
     * Records the addresses a platform client got for a datastore host. They replace the result of the earlier
     * client lookup, whichever client made it, and they are added to every pooled connection that is opening. An
     * empty result keeps the last one. The latest result takes effect while a client reports the host.
     */
    public static void recordResolvedAddresses(
            PlatformDatastore datastore, String host, Collection<InetAddress> addresses) {
        record(datastore, host, addresses, true);
    }

    /**
     * Records that a platform client created a pooled connection to a datastore host. Report it before the
     * connection resolves the host. The addresses the clients get for the host until
     * {@link #recordConnectionReady(PlatformDatastore, String, long)} reports the connection are kept for it. They
     * stay registered until {@link #recordConnectionClosed(PlatformDatastore, String, long)} reports it.
     *
     * @param connectionId a value that identifies the connection among the open connections of all the platform's
     *     clients
     */
    public static void recordConnectionCreated(PlatformDatastore datastore, String host, long connectionId) {
        if (datastore == null || !StringUtils.hasText(host)) {
            return;
        }
        final String canonicalHost = RestrictedHostFilter.normalizeHostForComparisonQuietly(host);
        synchronized (LOCK) {
            final Map<String, HostAddresses> byHost =
                    addressesByHost.computeIfAbsent(datastore, key -> new HashMap<>());
            byHost.computeIfAbsent(canonicalHost, key -> new HostAddresses())
                    .openConnections
                    .put(connectionId, new PooledConnection());
            dropUnnamedHostsOverLimit(datastore, byHost);
        }
    }

    /**
     * Records that a pooled connection of a platform client finished opening. Later lookups by the clients do
     * not change the addresses kept for this connection.
     */
    public static void recordConnectionReady(PlatformDatastore datastore, String host, long connectionId) {
        if (datastore == null || !StringUtils.hasText(host)) {
            return;
        }
        final String canonicalHost = RestrictedHostFilter.normalizeHostForComparisonQuietly(host);
        synchronized (LOCK) {
            final HostAddresses recorded = addressesByHost
                    .getOrDefault(datastore, Collections.emptyMap())
                    .get(canonicalHost);
            final PooledConnection connection = recorded == null ? null : recorded.openConnections.get(connectionId);
            if (connection != null) {
                connection.opening = false;
            }
        }
    }

    /**
     * Records that a pooled connection of a platform client closed. The addresses kept for this connection
     * alone stop counting. A host that no source names counts toward {@link #MAX_UNNAMED_HOSTS} again when its last
     * connection closes.
     */
    public static void recordConnectionClosed(PlatformDatastore datastore, String host, long connectionId) {
        if (datastore == null || !StringUtils.hasText(host)) {
            return;
        }
        final String canonicalHost = RestrictedHostFilter.normalizeHostForComparisonQuietly(host);
        synchronized (LOCK) {
            final Map<String, HostAddresses> byHost = addressesByHost.getOrDefault(datastore, Collections.emptyMap());
            final HostAddresses recorded = byHost.get(canonicalHost);
            if (recorded != null && recorded.openConnections.remove(connectionId) != null) {
                if (recorded.isEmpty()) {
                    byHost.remove(canonicalHost);
                }
                dropUnnamedHostsOverLimit(datastore, byHost);
                publish();
            }
        }
    }

    /**
     * @param observed whether a platform client made the lookup, or a refresh did. A refresh replaces only
     *     the earlier refresh result, so it cannot drop an address a client is still connected to.
     */
    static void record(PlatformDatastore datastore, String host, Collection<InetAddress> addresses, boolean observed) {
        if (datastore == null || !StringUtils.hasText(host) || addresses == null || addresses.isEmpty()) {
            return;
        }
        final String canonicalHost = RestrictedHostFilter.normalizeHostForComparisonQuietly(host);
        final Set<String> canonicalAddresses = new HashSet<>();
        for (InetAddress address : addresses) {
            canonicalAddresses.add(RestrictedHostFilter.normalizeHostForComparisonQuietly(address.getHostAddress()));
        }
        synchronized (LOCK) {
            final Map<String, HostAddresses> byHost =
                    addressesByHost.computeIfAbsent(datastore, key -> new HashMap<>());
            final HostAddresses recorded = byHost.computeIfAbsent(canonicalHost, key -> new HostAddresses());
            if (observed) {
                recorded.recordClientLookup(canonicalAddresses);
            } else if (recorded.refreshed.equals(canonicalAddresses)) {
                return;
            } else {
                recorded.refreshed = Collections.unmodifiableSet(canonicalAddresses);
            }
            dropUnnamedHostsOverLimit(datastore, byHost);
            publish();
        }
    }

    /**
     * Caller holds {@link #LOCK}. Drops the hosts that no source names when there are too many of them. A host with
     * an open pooled connection is not counted and not dropped: the pool's size and its close events bound those.
     */
    private static void dropUnnamedHostsOverLimit(PlatformDatastore datastore, Map<String, HostAddresses> byHost) {
        final Set<String> namedHosts = namedHosts(datastore);
        final Set<String> unnamedHosts = new HashSet<>();
        byHost.forEach((host, recorded) -> {
            if (!namedHosts.contains(host) && recorded.openConnections.isEmpty()) {
                unnamedHosts.add(host);
            }
        });
        if (unnamedHosts.size() > MAX_UNNAMED_HOSTS) {
            byHost.keySet().removeAll(unnamedHosts);
        }
    }

    /**
     * Resolves every host registered for a datastore and records the results as that host's refreshed addresses, so
     * that an address a host no longer resolves to stops counting. A host that does not resolve keeps its last
     * result. The addresses the platform's own clients recorded are not changed. Resolves DNS, so call it from a path
     * that tolerates blocking I/O.
     */
    static void refreshAddresses(PlatformDatastore datastore) {
        final Snapshot snapshot = snapshots.get(datastore);
        if (snapshot == null) {
            return;
        }
        for (String host : snapshot.hosts()) {
            try {
                record(datastore, host, Arrays.asList(InetAddress.getAllByName(host)), false);
            } catch (UnknownHostException e) {
                log.debug("Platform {} host {} does not resolve now; it stays registered by name.", datastore, host);
            }
        }
    }

    /** Whether a source names the canonical host for a datastore. Cached addresses are not considered. No DNS. */
    static boolean namesHost(PlatformDatastore datastore, String canonicalHost) {
        final Snapshot snapshot = snapshots.get(datastore);
        return snapshot != null && canonicalHost != null && snapshot.hosts().contains(canonicalHost);
    }

    /** Whether a canonical host, or an address literal, is registered for a datastore. No DNS. */
    static boolean matchesHost(PlatformDatastore datastore, String canonicalHost) {
        return matchesHost(snapshots.get(datastore), canonicalHost);
    }

    private static boolean matchesHost(Snapshot snapshot, String canonicalHost) {
        return snapshot != null
                && canonicalHost != null
                && (snapshot.hosts().contains(canonicalHost)
                        || snapshot.addresses().contains(canonicalHost));
    }

    /** Whether any of the resolved addresses is registered for a datastore, in one snapshot. No DNS. */
    static boolean matchesAnyAddress(PlatformDatastore datastore, InetAddress[] resolvedAddresses) {
        final Snapshot snapshot = snapshots.get(datastore);
        if (snapshot == null || resolvedAddresses == null) {
            return false;
        }
        for (InetAddress address : resolvedAddresses) {
            if (matchesHost(
                    snapshot, RestrictedHostFilter.normalizeHostForComparisonQuietly(address.getHostAddress()))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Reads the datastore type and the hosts from a database URL: a single host, a host list, or a
     * {@code mongodb+srv} seed. The type follows the same prefix rules the application uses to choose its database.
     * Does no DNS.
     *
     * @return empty when the URL is blank or is for no tracked datastore type
     */
    static Optional<ParsedUrl> parse(String url) {
        if (!StringUtils.hasText(url)) {
            return Optional.empty();
        }
        final String trimmed = url.trim();
        final PlatformDatastore datastore;
        if (trimmed.startsWith("mongodb")) {
            datastore = PlatformDatastore.MONGODB;
        } else if (trimmed.contains("postgresql")) {
            datastore = PlatformDatastore.POSTGRESQL;
        } else {
            return Optional.empty();
        }
        final int schemeEnd = trimmed.indexOf("://");
        if (schemeEnd < 0) {
            return Optional.of(new ParsedUrl(datastore, Collections.emptySet()));
        }
        String authority = trimmed.substring(schemeEnd + 3);
        for (char terminator : new char[] {'/', '?'}) {
            final int authorityEnd = authority.indexOf(terminator);
            if (authorityEnd >= 0) {
                authority = authority.substring(0, authorityEnd);
            }
        }
        final int userInfoEnd = authority.lastIndexOf('@');
        if (userInfoEnd >= 0) {
            authority = authority.substring(userInfoEnd + 1);
        }
        final Set<String> hosts = new LinkedHashSet<>();
        for (String hostAndPort : authority.split(",")) {
            String host = hostAndPort.trim();
            if (host.startsWith("[")) {
                final int bracketEnd = host.indexOf(']');
                host = bracketEnd < 0 ? host : host.substring(0, bracketEnd + 1);
            } else {
                final int portStart = host.lastIndexOf(':');
                host = portStart < 0 ? host : host.substring(0, portStart);
            }
            if (StringUtils.hasText(host) && !host.endsWith(".sock")) {
                hosts.add(RestrictedHostFilter.normalizeHostForComparisonQuietly(host));
            }
        }
        return Optional.of(new ParsedUrl(datastore, Collections.unmodifiableSet(hosts)));
    }

    /** The URL the application falls back to: {@code APPSMITH_DB_URL}, or the older variable when that is blank. */
    static String effectiveEnvironmentUrl(String dbUrl, String olderMongoUri) {
        return StringUtils.hasText(dbUrl) ? dbUrl : olderMongoUri;
    }

    static void registerEnvironmentUrl(String url) {
        final Optional<ParsedUrl> parsed = parse(url);
        if (parsed.isEmpty() || parsed.get().hosts().isEmpty()) {
            return;
        }
        synchronized (LOCK) {
            hostsBySource
                    .computeIfAbsent(parsed.get().datastore(), key -> new HashMap<>())
                    .put(SOURCE_ENVIRONMENT, parsed.get().hosts());
            publish();
        }
    }

    private static void seedFromEnvironment() {
        registerEnvironmentUrl(
                effectiveEnvironmentUrl(System.getenv("APPSMITH_DB_URL"), System.getenv("APPSMITH_MONGODB_URI")));
    }

    /** Visible for testing only. Empties the registry. */
    public static void clearForTesting() {
        synchronized (LOCK) {
            hostsBySource.clear();
            topologyByClient.clear();
            addressesByHost.clear();
            publish();
        }
    }

    /** Visible for testing only. Restores the registry to its state when this class loaded. */
    public static void resetForTesting() {
        synchronized (LOCK) {
            hostsBySource.clear();
            topologyByClient.clear();
            addressesByHost.clear();
            publish();
        }
        seedFromEnvironment();
    }

    private static Set<String> canonicalize(Collection<String> hosts) {
        final Set<String> canonicalHosts = new HashSet<>();
        if (hosts != null) {
            for (String host : hosts) {
                if (StringUtils.hasText(host)) {
                    canonicalHosts.add(RestrictedHostFilter.normalizeHostForComparisonQuietly(host));
                }
            }
        }
        return canonicalHosts;
    }

    /** Caller holds {@link #LOCK}. The canonical hosts that any source names for a datastore. */
    private static Set<String> namedHosts(PlatformDatastore datastore) {
        final Set<String> hosts = new HashSet<>();
        hostsBySource.getOrDefault(datastore, Collections.emptyMap()).values().forEach(hosts::addAll);
        return hosts;
    }

    /** Caller holds {@link #LOCK}. */
    private static void publish() {
        final Map<PlatformDatastore, Snapshot> published = new EnumMap<>(PlatformDatastore.class);
        for (PlatformDatastore datastore : PlatformDatastore.values()) {
            final Set<String> hosts = namedHosts(datastore);
            final Set<String> addresses = new HashSet<>();
            final Set<String> reportedHosts = hostsBySource
                    .getOrDefault(datastore, Collections.emptyMap())
                    .getOrDefault(SOURCE_TOPOLOGY, Collections.emptySet());
            addressesByHost.getOrDefault(datastore, Collections.emptyMap()).forEach((host, resolved) -> {
                if (hosts.contains(host)) {
                    addresses.addAll(resolved.refreshed);
                }
                if (reportedHosts.contains(host)) {
                    addresses.addAll(resolved.latestClientLookup);
                }
                for (PooledConnection connection : resolved.openConnections.values()) {
                    addresses.addAll(connection.addresses);
                }
            });
            if (!hosts.isEmpty() || !addresses.isEmpty()) {
                published.put(
                        datastore,
                        new Snapshot(Collections.unmodifiableSet(hosts), Collections.unmodifiableSet(addresses)));
            }
        }
        snapshots = Collections.unmodifiableMap(published);
    }
}
