package com.appsmith.util;

import com.appsmith.external.exceptions.pluginExceptions.AppsmithPluginError;
import com.appsmith.external.exceptions.pluginExceptions.AppsmithPluginException;
import io.netty.util.NetUtil;
import io.netty.util.concurrent.Promise;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.validator.routines.InetAddressValidator;
import org.springframework.util.StringUtils;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * Host-allowed/blocked filter for Appsmith's SSRF protections. Today used by:
 * <ul>
 *     <li>{@link WebClientUtils} — request filter + Reactor Netty resolver covering REST,
 *     GraphQL, SaaS, and other WebClient-based plugins.</li>
 *     <li>The Elasticsearch plugin's Apache HttpAsyncClient resolver hook.</li>
 *     <li>The Redis plugin's {@code datasourceCreate} (create-time pre-check) and its
 *     {@code RestrictedHostJedisSocketFactory} (connect-time enforcement). The plugin's
 *     {@code validateDatasource} intentionally does not enforce — see
 *     {@link com.appsmith.external.plugins.PluginExecutor#validateDatasource}, which
 *     documents that method as format-only.</li>
 *     <li>The SMTP datasource plugin's {@code datasourceCreate} (create-time pre-check) and its
 *     {@code RestrictedHostSmtpSocketFactory} (connect-time enforcement on every Test and
 *     Send), through {@link #isHostBlocked(String)} and
 *     {@link #firstAllowedResolvedAddress(String, InetAddress[])}.</li>
 *     <li>The SMTP test-email admin path in {@code EnvManagerCEImpl}, through
 *     {@link #resolveIfAllowed(String)}.</li>
 *     <li>The Amazon S3 and DynamoDB datasource plugins: a create-time check of the custom
 *     endpoint's host through {@link #assertHostAllowed(String)}, and a connect-time check of
 *     every address through {@link #resolveAllIfAllowed(String)}, installed as the AWS SDK
 *     Apache HTTP client's DNS resolver. The operator's configured proxy host is resolved
 *     without the check.</li>
 *     <li>The Mongo datasource plugin: a create-time check of every host named by the endpoints
 *     or the connection string, and of every host the driver reads from the connection string,
 *     through {@link #assertHostAllowed(String)}, and a connect-time check of every server
 *     address through {@link #resolveAllIfAllowed(String)}, installed as the driver's
 *     {@code InetAddressResolver}. Both checks use the typed variants for
 *     {@link PlatformDatastore#MONGODB}, which also refuse the hosts of the platform's own
 *     MongoDB from {@link PlatformDatastoreHosts}. The plugin skips these checks when
 *     {@code APPSMITH_DISABLE_SSRF_FILTER} or {@code APPSMITH_DISABLE_MONGODB_SSRF_FILTER} is
 *     {@code true}.</li>
 *     <li>Git SSH connections: the JGit session factory ({@code AppsmithSshdSessionFactory}) checks
 *     every address it is about to connect to through
 *     {@link #firstAllowedResolvedAddress(String, InetAddress[])}, and the in-memory Git path
 *     ({@code GitRouteAspectCE}) resolves the remote's host once and pins the SSH connection to the
 *     allowed address. Git connect and import also refuse a remote URL whose host
 *     {@link #isLiteralBlocked(String)} blocks. All Git checks are skipped when
 *     {@code APPSMITH_DISABLE_SSRF_FILTER} is {@code true}.</li>
 * </ul>
 *
 * <p>Not applied to the JDBC plugins (Postgres, MySQL, MSSQL, Oracle, Redshift, Snowflake,
 * Databricks) or ArangoDB. Several of those support SSH tunneling, where the
 * user-entered host is resolved on the SSH server rather than in the Java process — a
 * literal/IP check here would false-positive any datasource tunneling to loopback or an
 * RFC1918 address on the far side of the tunnel. Closing those gaps needs per-plugin design,
 * not a drop-in of {@link #isHostBlocked(String)}.
 *
 * <p>Entry points by access pattern: {@link #isHostBlocked(String)} is DNS-aware and intended
 * for plugin connection paths that run on a scheduler tolerating blocking I/O (e.g. the Redis
 * and SMTP {@code datasourceCreate}, wrapped in
 * {@code Mono.fromCallable(...).subscribeOn(boundedElastic)}); {@link #isLiteralBlocked(String)}
 * is literal-only, for pre-resolver fast paths where the Netty/driver resolver runs DNS
 * separately, or for sync paths that can't afford a DNS round-trip;
 * {@link #firstAllowedResolvedAddress(String, InetAddress[])} is for connect-time socket
 * factories that resolve the host exactly once and connect to the address it returns.
 */
@Slf4j
public final class RestrictedHostFilter {

    public static final String HOST_NOT_ALLOWED = "Host not allowed.";

    /**
     * Opt-out env var for the SSRF filter. Default is on (secure by default). Set
     * {@code APPSMITH_DISABLE_SSRF_FILTER=true} in production only when the deployment
     * intentionally needs to allow datasources / WebClient targets that point at loopback,
     * link-local, or cloud-metadata addresses — e.g. local development against a service on
     * {@code localhost}, or a single-tenant install where the operator accepts the risk.
     *
     * <p>The surefire test JVM also sets the {@code appsmith.test.bypass.ssrf} system property
     * (see root pom) so that integration tests using MockWebServer / Testcontainers on loopback
     * don't fight the filter. The two filter-specific test classes
     * ({@code RestrictedHostFilterTest}, {@code WebClientUtilsTest}) flip the filter back on in
     * {@code @BeforeAll} and use {@link #resetSsrfFilterDisabledForTesting()} in
     * {@code @AfterAll} to restore the test-JVM-wide default.
     *
     * <p>When the filter is disabled, all of {@link #isHostBlocked(String)},
     * {@link #isLiteralBlocked(String)}, {@link #isDisallowedAndFail(String, Promise)},
     * {@link #resolveIfAllowed(String)}, and
     * {@link #firstAllowedResolvedAddress(String, InetAddress[])} skip their checks. The address-class predicates
     * ({@link #isBlockedIpAddressClass(String)}, {@link #matchesBlockedAddressClass(InetAddress)})
     * still return facts about the address itself; callers that want to honor the kill-switch
     * should consult the high-level "is this allowed" methods instead.
     */
    private static final boolean INITIAL_SSRF_FILTER_DISABLED = computeSsrfFilterDisabled();

    private static volatile boolean ssrfFilterDisabled = INITIAL_SSRF_FILTER_DISABLED;

    private static final InetAddressValidator inetAddressValidator = InetAddressValidator.getInstance();

    private static final Set<String> DISALLOWED_HOSTS = computeDisallowedHosts();

    /**
     * Hostnames of the internal Redis instances Appsmith runs for its own state — the session
     * store ({@code APPSMITH_REDIS_URL}) and the Git Redis used by the workspace git
     * import/sync flow ({@code APPSMITH_REDIS_GIT_URL}). Both are parsed at JVM start; the set
     * is empty if neither env var is set or both are unparseable. The Git Redis URL falls back
     * to the main URL via Spring property resolution, so in practice this set is usually a
     * single entry — but we read both env vars directly here in case they're pointed at
     * different hosts.
     *
     * <p>Used by {@link #isHostBlocked(String)} and {@link #isLiteralBlocked(String)} to
     * prevent datasource plugins from being pointed at either internal Redis via direct
     * hostname or via an IP that one of those hostnames currently resolves to.
     *
     * <p>Volatile + public setter (for tests only) instead of {@code final} so unit tests can
     * exercise the overlap-detection logic without relying on the JVM's launch environment.
     * Production code never mutates this.
     */
    private static volatile Set<String> internalRedisHosts = computeInternalRedisHosts();

    /**
     * Hostnames that identify the Appsmith instance itself — seeded at JVM start from the local
     * hostname ({@link InetAddress#getLocalHost()}) and the {@code HOSTNAME} environment variable.
     *
     * <p>Defense-in-depth: an instance's own routable address is typically an RFC 1918 / site-local
     * IP (Docker bridge {@code 172.17.x}, k8s pod {@code 10.x}, etc.), which the filter otherwise
     * intentionally allows so that legitimate customer datasources on private networks keep
     * working (see {@link #resolveIfAllowed(String)}). That carve-out means a user-defined
     * datasource could point at the Appsmith instance itself. Registering the instance's own
     * hostname(s) here lets the filter resolve and block just its own address(es) — via the
     * container hostname or the raw own IP — without blocking the rest of the private network.
     *
     * <p><b>Scope:</b> this is <em>best-effort</em> coverage of the address(es) the registered own
     * hostname(s) resolve to — deliberately not a full {@link java.net.NetworkInterface}
     * enumeration. A multi-homed container's secondary-interface IPs, or a deployment where the
     * hostname does not resolve to the address plugins actually connect over, are out of scope by
     * design. The primary/hostname-mapped address is the target this closes.
     *
     * <p>Hostnames are stored here; their IPs are resolved off the request hot path (at static init
     * and at {@link #registerOwnHost(String...)}, which the server runs at startup) and cached in
     * {@link #ownResolvedIps}, so the enforcement checks stay DNS-free. The own IP is effectively
     * static for the process lifetime, so a startup resolve suffices with no periodic refresh.
     *
     * <p>Volatile + public setter (for tests only) instead of {@code final} so unit tests can
     * exercise the overlap-detection logic without relying on the JVM's launch environment.
     * Production code mutates it only via {@link #registerOwnHost(String...)} at startup.
     */
    private static volatile Set<String> ownHosts = computeOwnHosts();

    /**
     * Cached IPs the registered own hostname(s) resolve to. Resolved off the request hot path —
     * once at static init and again whenever {@link #registerOwnHost(String...)} runs (the server
     * calls that at startup, before any datasource is served) — so the enforcement checks
     * ({@link #matchesOwnHost(String)} on the resolver EventLoop, and
     * {@link #isAnyResolvedAddressBlocked(InetAddress[])} on the datasource-save / Redis paths) are
     * pure set-membership with no DNS. The own IP is effectively static for the process lifetime (a
     * re-IP means a restart, which re-seeds this), so a startup resolve is sufficient and there is
     * no periodic refresh. Tests seed it directly via {@link #setOwnResolvedIpsForTesting(String...)}.
     */
    private static volatile Set<String> ownResolvedIps = resolveHostsToIps(ownHosts);

    /**
     * Test-only override that lets specific hosts bypass {@link #isHostBlocked(String)}. Used by
     * integration tests that spin up real services on loopback (e.g. Testcontainers-exposed
     * Redis on localhost) where the production block on loopback would otherwise prevent the
     * test from connecting. Empty in production runs; not mutated by production code.
     */
    private static volatile Set<String> alwaysAllowedHostsForTesting = Collections.emptySet();

    private RestrictedHostFilter() {}

    private static Set<String> computeDisallowedHosts() {
        final Set<String> hosts = new HashSet<>();
        addDisallowedHosts(
                hosts,
                "169.254.169.254",
                "168.63.129.16",
                "fd00:ec2::254",
                "fd20:ce::254",
                "100.100.100.200",
                "169.254.10.10",
                "169.254.170.2",
                "metadata.google.internal",
                "metadata.tencentyun.com");

        // Loopback literals — always denied. matchesBlockedAddressClass catches them via
        // isLoopbackAddress() on a resolved InetAddress, but isBlockedIpAddressClass operates
        // on the canonical *string* form, and the IPv4-compat normalization in normalizeIpAddress
        // turns "::1" into "0.0.0.1" (the embedded IPv4 bytes) which is no longer recognized as
        // loopback. Seeding both literals here closes that gap: they get stored under their
        // canonical forms, so any input that normalizes to the same form is blocked via this set.
        // (Previously gated behind IN_DOCKER=1; now unconditional — secure for every deployment
        // shape, with APPSMITH_DISABLE_SSRF_FILTER as the opt-out.)
        addDisallowedHosts(hosts, "127.0.0.1", "::1");

        return Collections.unmodifiableSet(hosts);
    }

    private static boolean computeSsrfFilterDisabled() {
        return "true".equalsIgnoreCase(System.getenv("APPSMITH_DISABLE_SSRF_FILTER"))
                || "true".equalsIgnoreCase(System.getProperty("appsmith.test.bypass.ssrf"));
    }

    /**
     * True when the restricted host policy is off for every plugin: {@code APPSMITH_DISABLE_SSRF_FILTER}
     * was {@code true} at startup, or a test turned the policy off. A plugin that refuses a destination
     * without one of this class's checks consults this, so the switch also lifts that refusal.
     */
    public static boolean isSsrfFilterDisabled() {
        return ssrfFilterDisabled;
    }

    /** Visible for testing only. Pairs with the {@code APPSMITH_DISABLE_SSRF_FILTER} env var. */
    public static void setSsrfFilterDisabledForTesting(boolean disabled) {
        ssrfFilterDisabled = disabled;
    }

    /**
     * Restores the SSRF-filter state to whatever the JVM env / system properties produced at
     * startup. Used by filter-testing classes in {@code @AfterAll} to undo a temporary enable
     * without hardcoding the expected default.
     */
    public static void resetSsrfFilterDisabledForTesting() {
        ssrfFilterDisabled = INITIAL_SSRF_FILTER_DISABLED;
    }

    private static void addDisallowedHosts(Set<String> hosts, String... hostCandidates) {
        for (String hostCandidate : hostCandidates) {
            try {
                hosts.add(normalizeHostForComparison(hostCandidate));
            } catch (UnknownHostException e) {
                throw new IllegalStateException("Invalid disallowed host configured: " + hostCandidate, e);
            }
        }
    }

    private static Set<String> computeInternalRedisHosts() {
        final Set<String> hosts = new HashSet<>();
        addInternalRedisHostFromEnv(hosts, "APPSMITH_REDIS_URL");
        addInternalRedisHostFromEnv(hosts, "APPSMITH_REDIS_GIT_URL");
        return hosts.isEmpty() ? Collections.emptySet() : Collections.unmodifiableSet(hosts);
    }

    private static void addInternalRedisHostFromEnv(Set<String> hosts, String envVar) {
        addInternalRedisHostFromUrl(hosts, System.getenv(envVar), envVar);
    }

    private static void addInternalRedisHostFromUrl(Set<String> hosts, String url, String sourceLabel) {
        if (!StringUtils.hasText(url)) {
            return;
        }
        try {
            final URI uri = URI.create(url.trim());
            final String host = uri.getHost();
            if (StringUtils.hasText(host)) {
                // Normalize through the same canonicalization that isHostBlocked /
                // isLiteralBlocked use for the compare side — strips IPv6 brackets, lowercases,
                // collapses IPv4-compat / IPv4-mapped IPv6 to the embedded IPv4. Without this,
                // a redis://[::1] env var stores "[::1]" but lookups canonicalize to "0.0.0.1"
                // and silently miss.
                hosts.add(normalizeHostForComparisonQuietly(host));
            }
        } catch (IllegalArgumentException e) {
            log.warn("Could not parse {} as a Redis URI; that internal Redis host won't be filtered.", sourceLabel);
        }
    }

    /**
     * Registers internal Appsmith Redis hosts from their connection URLs as resolved by the
     * application (Spring), not the process environment. The static initializer seeds
     * {@link #internalRedisHosts} from the {@code APPSMITH_REDIS_URL} / {@code APPSMITH_REDIS_GIT_URL}
     * environment variables, but the app actually binds {@code appsmith.redis.url} via Spring — which
     * can also come from {@code application.properties}, a {@code -D} system property, or a profile.
     * An operator who configures Redis through one of those (without the env var) would otherwise
     * leave this set empty, and the internal-Redis block fails open (loopback / cloud-metadata
     * literals are still blocked, but an in-cluster Redis on an RFC1918 address or service hostname
     * would be reachable). The server calls this at startup with the resolved property values so the
     * filter reflects the Redis the app truly uses, regardless of how it was configured.
     *
     * <p>Unions with — does not replace — the env-seeded set, so configuring Redis through both
     * channels blocks both. Safe to call before/after the static seed; null/blank URLs are ignored.
     */
    public static void registerInternalRedisHosts(String... redisUrls) {
        if (redisUrls == null || redisUrls.length == 0) {
            return;
        }
        final Set<String> merged = new HashSet<>(internalRedisHosts);
        for (String url : redisUrls) {
            addInternalRedisHostFromUrl(merged, url, "configured Redis URL");
        }
        internalRedisHosts = merged.isEmpty() ? Collections.emptySet() : Collections.unmodifiableSet(merged);
    }

    private static Set<String> computeOwnHosts() {
        final Set<String> hosts = new HashSet<>();
        try {
            addOwnHostname(hosts, InetAddress.getLocalHost().getHostName());
        } catch (UnknownHostException e) {
            log.debug("Could not determine local hostname for the SSRF own-host filter; skipping the seed.");
        }
        addOwnHostname(hosts, System.getenv("HOSTNAME"));
        return hosts.isEmpty() ? Collections.emptySet() : Collections.unmodifiableSet(hosts);
    }

    private static void addOwnHostname(Set<String> hosts, String hostname) {
        if (StringUtils.hasText(hostname)) {
            // Same canonicalization as the compare side — see addInternalRedisHostFromEnv.
            hosts.add(normalizeHostForComparisonQuietly(hostname));
        }
    }

    /**
     * Registers additional hostnames that identify the Appsmith instance itself, unioning with the
     * set seeded at static init from {@link InetAddress#getLocalHost()} and the {@code HOSTNAME}
     * env var. The server calls this at startup (see {@code RedisConfig}) so the own-host block
     * reflects the running container even if the static seed missed a name (e.g. local hostname
     * resolution failed at class-load but succeeds later). Mirrors
     * {@link #registerInternalRedisHosts(String...)}: unions with — does not replace — the seed,
     * ignores null/blank entries, and is safe to call before or after the static seed.
     *
     * <p>Resolves the own hostname(s) to IPs once here — off the request hot path — and caches them
     * in {@link #ownResolvedIps}. The server calls this at startup (@PostConstruct) before any
     * datasource is served, so the resolver hooks never do DNS for the own-host check.
     */
    public static void registerOwnHost(String... hostnames) {
        if (hostnames == null || hostnames.length == 0) {
            return;
        }
        final Set<String> merged = new HashSet<>(ownHosts);
        for (String hostname : hostnames) {
            addOwnHostname(merged, hostname);
        }
        ownHosts = merged.isEmpty() ? Collections.emptySet() : Collections.unmodifiableSet(merged);
        refreshOwnResolvedIps();
    }

    /** Resolves the registered own hostnames to their current IPs and caches them. Off the hot path. */
    private static void refreshOwnResolvedIps() {
        ownResolvedIps = resolveHostsToIps(ownHosts);
    }

    /** Visible for testing only. Production code sets the own-host set via {@link #registerOwnHost}. */
    public static void setOwnHostsForTesting(String... hosts) {
        if (hosts == null || hosts.length == 0) {
            ownHosts = Collections.emptySet();
            return;
        }
        final Set<String> normalized = new HashSet<>(hosts.length);
        for (String host : hosts) {
            if (StringUtils.hasText(host)) {
                // Same canonicalization as the compare side — see addInternalRedisHostFromEnv.
                normalized.add(normalizeHostForComparisonQuietly(host));
            }
        }
        ownHosts = normalized.isEmpty() ? Collections.emptySet() : Collections.unmodifiableSet(normalized);
    }

    /**
     * Visible for testing only. Seeds the cached own-IP set directly, so the own-IP overlap can be
     * tested deterministically without DNS. Pairs with {@link #clearOwnResolvedIpsForTesting()}.
     * Production seeds this cache via {@link #registerOwnHost(String...)} at startup instead.
     */
    public static void setOwnResolvedIpsForTesting(String... ips) {
        if (ips == null || ips.length == 0) {
            ownResolvedIps = Collections.emptySet();
            return;
        }
        final Set<String> normalized = new HashSet<>(ips.length);
        for (String ip : ips) {
            if (StringUtils.hasText(ip)) {
                normalized.add(normalizeHostForComparisonQuietly(ip));
            }
        }
        ownResolvedIps = Collections.unmodifiableSet(normalized);
    }

    /** Visible for testing only. Empties the cached own-IP set. */
    public static void clearOwnResolvedIpsForTesting() {
        ownResolvedIps = Collections.emptySet();
    }

    /** Visible for testing only. Production code never mutates the internal Redis hosts set. */
    public static void setInternalRedisHostsForTesting(String... hosts) {
        if (hosts == null || hosts.length == 0) {
            internalRedisHosts = Collections.emptySet();
            return;
        }
        final Set<String> normalized = new HashSet<>(hosts.length);
        for (String host : hosts) {
            if (StringUtils.hasText(host)) {
                // Same canonicalization as the compare side — see addInternalRedisHostFromEnv.
                normalized.add(normalizeHostForComparisonQuietly(host));
            }
        }
        internalRedisHosts = normalized.isEmpty() ? Collections.emptySet() : Collections.unmodifiableSet(normalized);
    }

    /**
     * Visible for testing only. Adds hosts that should be exempt from {@link #isHostBlocked(String)}
     * for the duration of a test run. Tests that drive Testcontainers-exposed services on loopback
     * should call this in {@code @BeforeAll} with the container's host string, then clear it with
     * {@link #clearAlwaysAllowedHostsForTesting()} in {@code @AfterAll}.
     */
    public static void setAlwaysAllowedHostsForTesting(String... hosts) {
        if (hosts == null || hosts.length == 0) {
            alwaysAllowedHostsForTesting = Collections.emptySet();
            return;
        }
        final Set<String> normalized = new HashSet<>(hosts.length);
        for (String host : hosts) {
            if (StringUtils.hasText(host)) {
                normalized.add(normalizeHostForComparisonQuietly(host));
            }
        }
        alwaysAllowedHostsForTesting = Collections.unmodifiableSet(normalized);
    }

    /** Visible for testing only. Pairs with {@link #setAlwaysAllowedHostsForTesting(String...)}. */
    public static void clearAlwaysAllowedHostsForTesting() {
        alwaysAllowedHostsForTesting = Collections.emptySet();
    }

    /**
     * Resolves a hostname once and validates it with the shared connect-time policy
     * ({@link #firstAllowedResolvedAddress(String, InetAddress[])}): the cloud-metadata denylist,
     * loopback, link-local, any-local, multicast, IPv6 Unique Local Addresses (fc00::/7), the
     * configured internal Redis hosts, and the instance's own host. Returns the first validated
     * resolved address so callers can connect to it directly, preventing DNS-rebinding TOCTOU
     * bypasses. Used by the SMTP test-email admin path in {@code EnvManagerCEImpl}.
     *
     * <p>RFC 1918 site-local ranges (10/8, 172.16/12, 192.168/16) are intentionally
     * allowed because legitimate SMTP servers frequently reside on private networks.
     *
     * @return the resolved {@link InetAddress} if the host is allowed, or empty if blocked or
     *     unresolvable
     */
    public static Optional<InetAddress> resolveIfAllowed(String host) {
        if (!StringUtils.hasText(host)) {
            return Optional.empty();
        }

        final InetAddress[] resolved;
        try {
            resolved = InetAddress.getAllByName(host);
        } catch (UnknownHostException e) {
            return Optional.empty();
        }

        return firstAllowedResolvedAddress(host, resolved);
    }

    private static boolean isExplicitlyAllowedForTesting(String host) {
        if (alwaysAllowedHostsForTesting.isEmpty() || !StringUtils.hasText(host)) {
            return false;
        }
        return alwaysAllowedHostsForTesting.contains(normalizeHostForComparisonQuietly(host));
    }

    /**
     * Create-time check for a datasource plugin's {@code datasourceCreate}: throws when
     * {@link #isHostBlocked(String)} says the host is disallowed, with the message every
     * plugin surfaces for this case ({@link #HOST_NOT_ALLOWED}). Resolves DNS, so call it from
     * a path that tolerates blocking I/O (the plugin scheduler). The block is logged here as the
     * primary observability signal; the connect-time hooks log the rarer rebinding case.
     *
     * @throws AppsmithPluginException with {@link #HOST_NOT_ALLOWED} when the host is blocked
     */
    public static void assertHostAllowed(String host) throws AppsmithPluginException {
        if (!isHostBlocked(host)) {
            return;
        }
        log.warn(
                "Blocked a datasource pointed at disallowed host '{}' (resolves to [{}]) — restricted-host policy.",
                host,
                describeResolvedAddresses(host));
        throw new AppsmithPluginException(AppsmithPluginError.PLUGIN_DATASOURCE_ARGUMENT_ERROR, HOST_NOT_ALLOWED);
    }

    /**
     * Create-time check for a datasource plugin that connects to the given type of datastore:
     * {@link #assertHostAllowed(String)}, and a refusal of the hosts the platform runs for itself
     * for that type (see {@link PlatformDatastoreHosts}). Resolves DNS, so call it from a path
     * that tolerates blocking I/O.
     *
     * @throws AppsmithPluginException with {@link #HOST_NOT_ALLOWED} when the host is blocked
     */
    public static void assertHostAllowed(String host, PlatformDatastore datastore) throws AppsmithPluginException {
        assertHostAllowed(host);
        if (!isPlatformDatastoreHost(host, datastore)) {
            return;
        }
        log.warn(
                "Blocked a datasource pointed at the platform's own {} host '{}' — restricted-host policy.",
                datastore,
                host);
        throw new AppsmithPluginException(AppsmithPluginError.PLUGIN_DATASOURCE_ARGUMENT_ERROR, HOST_NOT_ALLOWED);
    }

    /**
     * Returns {@code true} if {@code host} is a host of the platform's own datastore of the given
     * type: the canonical host or address literal is registered, or DNS resolves it to an address
     * that a registered host resolves to. The registered hosts are resolved again for this check,
     * so the comparison uses their current addresses together with the ones the platform's own
     * client recorded. Honors the
     * {@code APPSMITH_DISABLE_SSRF_FILTER} kill-switch and the test allowlist. An unresolvable
     * host that is not registered by name returns {@code false}, as in
     * {@link #isHostBlocked(String)}. Resolves DNS.
     */
    public static boolean isPlatformDatastoreHost(String host, PlatformDatastore datastore) {
        if (!StringUtils.hasText(host) || ssrfFilterDisabled || isExplicitlyAllowedForTesting(host)) {
            return false;
        }
        if (PlatformDatastoreHosts.namesHost(datastore, normalizeHostForComparisonQuietly(host))) {
            return true;
        }
        final InetAddress[] userAddresses;
        try {
            userAddresses = InetAddress.getAllByName(host);
        } catch (UnknownHostException e) {
            return false;
        }
        PlatformDatastoreHosts.refreshAddresses(datastore);
        return PlatformDatastoreHosts.matchesAnyAddress(datastore, userAddresses);
    }

    /**
     * Returns {@code true} if {@code host} is definitively in the disallowed set: either the
     * literal/canonical host string is on the static denylist, the literal is a non-routable
     * address class (loopback, any-local, link-local, multicast, IPv6 ULA), the host matches
     * any configured internal Redis hostname (session store + git Redis), the host is the
     * Appsmith instance's own hostname, or DNS resolves it to at least one address that
     * intersects with the denylist, a blocked address class, the IPs that any configured
     * internal Redis hostname currently resolves to, or the IPs the instance's own hostname
     * currently resolves to (defense-in-depth against a datasource targeting the instance itself).
     *
     * <p>Returns {@code false} for an unresolvable hostname so a transient DNS failure
     * doesn't reject a legitimate but temporarily unreachable host. The driver's own
     * connection-time error will surface naturally in that case.
     *
     * <p>Called from the Redis and SMTP plugins' {@code datasourceCreate}, which are wrapped
     * in {@code Mono.fromCallable(...).subscribeOn(boundedElastic)} so the blocking DNS call
     * is safe. The other deny-list-aware paths use sibling methods:
     * {@link #isLiteralBlocked(String)} for the WebClient request-filter fast path,
     * {@link #isDisallowedAndFail(String, Promise)} for the Netty / Apache HttpAsyncClient
     * resolver hooks, {@link #firstAllowedResolvedAddress(String, InetAddress[])} for the Redis and
     * SMTP connect-time socket factories, and {@link #resolveIfAllowed(String)} for the SMTP
     * test-email path.
     */
    public static boolean isHostBlocked(String host) {
        if (!StringUtils.hasText(host) || ssrfFilterDisabled || isExplicitlyAllowedForTesting(host)) {
            return false;
        }

        final String canonicalHost = normalizeHostForComparisonQuietly(host);

        if (isCanonicalHostBlocked(canonicalHost)) {
            return true;
        }

        final InetAddress[] userAddresses;
        try {
            userAddresses = InetAddress.getAllByName(host);
        } catch (UnknownHostException e) {
            // Host can't be resolved right now — don't block at save time. A truly bad host will
            // fail later at connection time with a clearer driver-specific error.
            return false;
        }

        return isAnyResolvedAddressBlocked(userAddresses);
    }

    /**
     * Shared deny-logic (1 of 2): is the canonical host string itself blocked, without any DNS?
     * Covers the static denylist (cloud-metadata literals, loopback), a non-routable IP-class
     * literal, a literal match against an internal Appsmith Redis hostname, and a literal match
     * against the Appsmith instance's own hostname. Extracted so {@link #isHostBlocked(String)}
     * and {@link #firstAllowedResolvedAddress(String, InetAddress[])} evaluate the deny list
     * identically and cannot drift into an SSRF gap.
     */
    private static boolean isCanonicalHostBlocked(String canonicalHost) {
        return DISALLOWED_HOSTS.contains(canonicalHost)
                || isBlockedIpAddressClass(canonicalHost)
                || internalRedisHosts.contains(canonicalHost)
                || ownHosts.contains(canonicalHost);
    }

    /**
     * Shared deny-logic (2 of 2): does any already-resolved address fall in the denylist, a
     * blocked address class, overlap with the IPs an internal Appsmith Redis hostname currently
     * resolves to, or overlap with the cached IPs the Appsmith instance's own hostname resolves to?
     * Extracted alongside {@link #isCanonicalHostBlocked(String)} so both callers share one
     * address-level deny evaluation. The own-host overlap is what blocks a datasource pointed at
     * the instance's own routable (RFC 1918) address by raw IP literal, since that address class
     * is otherwise intentionally allowed. Internal-Redis IPs are resolved live here (this method
     * only runs on the datasource-save / Redis paths, which tolerate blocking I/O); the own IPs
     * come from the {@link #ownResolvedIps} cache, shared with the resolver-hook hot path.
     */
    private static boolean isAnyResolvedAddressBlocked(InetAddress[] resolvedAddresses) {
        final Set<String> internalRedisIps = resolveHostsToIps(internalRedisHosts);
        final Set<String> ownIps = ownResolvedIps;
        for (InetAddress addr : resolvedAddresses) {
            final String addrString = normalizeHostForComparisonQuietly(addr.getHostAddress());
            if (DISALLOWED_HOSTS.contains(addrString)
                    || matchesBlockedAddressClass(addr)
                    || internalRedisIps.contains(addrString)
                    || ownIps.contains(addrString)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Address-level own-host policy shared by every enforcement entry point that works from an
     * already-canonicalized host string rather than an {@link InetAddress} array — i.e. the
     * WebClient (Netty) and Elasticsearch resolver hooks via {@link #isDisallowedAndFail(String,
     * Promise)}. Returns {@code true} when {@code canonicalHost} is a registered own hostname, or
     * equals one of the cached own IPs. Centralizing it here (alongside
     * {@link #isAnyResolvedAddressBlocked(InetAddress[])}, which applies the same own-IP overlap to
     * the datasource-save and connect-time socket-factory paths) keeps the resolver paths from
     * drifting back into an own-IP gap.
     *
     * <p>Pure set-membership — no DNS. The own IPs are resolved off this path (at startup /
     * {@link #registerOwnHost(String...)}) and cached in {@link #ownResolvedIps}, so this can run on
     * the Netty / Elasticsearch resolver EventLoop without blocking it. It never resolves the
     * caller's user host, so it cannot reintroduce the DNS-rebinding TOCTOU the resolver hooks exist
     * to prevent — callers hand in the address (pre- or post-DNS) they are about to use.
     */
    private static boolean matchesOwnHost(String canonicalHost) {
        return ownHosts.contains(canonicalHost) || ownResolvedIps.contains(canonicalHost);
    }

    /**
     * Resolves a set of registered hostnames (internal Redis, or — off the hot path — the instance's
     * own host) to their current IPs. Unresolvable names are skipped; a literal hostname match still
     * applies via {@link #isCanonicalHostBlocked(String)}.
     */
    private static Set<String> resolveHostsToIps(Set<String> hostsToResolve) {
        if (hostsToResolve.isEmpty()) {
            return Collections.emptySet();
        }
        final Set<String> ips = new HashSet<>();
        for (String host : hostsToResolve) {
            try {
                for (InetAddress addr : InetAddress.getAllByName(host)) {
                    ips.add(normalizeHostForComparisonQuietly(addr.getHostAddress()));
                }
            } catch (UnknownHostException e) {
                // Hostname doesn't currently resolve — skip it in the overlap check; literal
                // match still applies for the same hostname string.
                log.debug("Registered host {} could not be resolved; skipping in IP overlap check.", host);
            }
        }
        return ips;
    }

    /**
     * Connection-time policy check for a plugin socket factory. Given a host and the addresses it
     * has ALREADY been resolved to (by the caller, in a single DNS lookup), returns the first
     * address that is safe to connect to, or empty if the host or any resolved address is blocked —
     * static denylist (cloud-metadata literals), non-routable address class (loopback, any-local,
     * link-local, multicast, IPv6 ULA), a literal match against an internal Appsmith Redis hostname
     * or the instance's own hostname, or overlap with the IPs those hostnames currently resolve to.
     *
     * <p>This is the half of a plugin fix that closes the DNS-rebinding TOCTOU. {@link
     * #isHostBlocked(String)} resolves at datasource-create time, but a driver would resolve the
     * hostname again when it opens a socket. A connect-time socket factory
     * ({@code RestrictedHostJedisSocketFactory} in the redisPlugin module,
     * {@code RestrictedHostSmtpSocketFactory} in the smtpPlugin module) resolves exactly once at
     * connect time and passes those addresses here, then connects directly to the returned
     * {@link InetAddress} — so the check and the connect share one resolution and the driver never
     * re-resolves the hostname.
     *
     * <p>The caller owns DNS resolution deliberately: passing addresses in (rather than resolving
     * here) lets the caller distinguish an unresolvable host (a genuine connection error) from a
     * policy block (this method returning empty), and guarantees the validated address is the one
     * connected to. Honors the {@code APPSMITH_DISABLE_SSRF_FILTER} kill-switch and the test
     * allowlist, in which case the first resolved address is returned without policy checks.
     */
    public static Optional<InetAddress> firstAllowedResolvedAddress(String host, InetAddress[] resolvedAddresses) {
        if (resolvedAddresses == null || resolvedAddresses.length == 0) {
            return Optional.empty();
        }

        if (ssrfFilterDisabled || isExplicitlyAllowedForTesting(host)) {
            return Optional.of(resolvedAddresses[0]);
        }

        final String canonicalHost = normalizeHostForComparisonQuietly(host);
        if (isCanonicalHostBlocked(canonicalHost) || isAnyResolvedAddressBlocked(resolvedAddresses)) {
            return Optional.empty();
        }

        return Optional.of(resolvedAddresses[0]);
    }

    /**
     * Connection-time DNS resolution for clients that take a resolver, such as the Apache HTTP
     * client of the AWS SDK and the Mongo driver. Resolves {@code host} once and returns every
     * address it resolves to, so the client can still fail over between them, when the policy of
     * {@link #firstAllowedResolvedAddress(String, InetAddress[])} allows the host and all of its
     * addresses. Honors the {@code APPSMITH_DISABLE_SSRF_FILTER} kill-switch and the test
     * allowlist the same way.
     *
     * @throws UnknownHostException when the host does not resolve, or with
     *     {@link #HOST_NOT_ALLOWED} when the policy blocks the host or any of its addresses
     */
    public static InetAddress[] resolveAllIfAllowed(String host) throws UnknownHostException {
        final InetAddress[] resolvedAddresses = InetAddress.getAllByName(host);
        if (firstAllowedResolvedAddress(host, resolvedAddresses).isEmpty()) {
            log.warn("Refused a connection to disallowed host '{}' at connect time — restricted-host policy.", host);
            throw new UnknownHostException(HOST_NOT_ALLOWED);
        }
        return resolvedAddresses;
    }

    /**
     * Connection-time resolution for a client that connects to the given type of datastore:
     * {@link #resolveAllIfAllowed(String)}, and a refusal of the hosts and addresses the platform
     * runs for itself for that type (see {@link PlatformDatastoreHosts}). The extra check reads
     * cached names and addresses and does no DNS of its own. Honors the
     * {@code APPSMITH_DISABLE_SSRF_FILTER} kill-switch and the test allowlist the same way.
     *
     * @throws UnknownHostException when the host does not resolve, or with
     *     {@link #HOST_NOT_ALLOWED} when the policy blocks the host or any of its addresses
     */
    public static InetAddress[] resolveAllIfAllowed(String host, PlatformDatastore datastore)
            throws UnknownHostException {
        final InetAddress[] resolvedAddresses = resolveAllIfAllowed(host);
        if (ssrfFilterDisabled || isExplicitlyAllowedForTesting(host)) {
            return resolvedAddresses;
        }
        if (PlatformDatastoreHosts.matchesHost(datastore, normalizeHostForComparisonQuietly(host))
                || PlatformDatastoreHosts.matchesAnyAddress(datastore, resolvedAddresses)) {
            log.warn(
                    "Refused a connection to the platform's own {} host '{}' at connect time — restricted-host policy.",
                    datastore,
                    host);
            throw new UnknownHostException(HOST_NOT_ALLOWED);
        }
        return resolvedAddresses;
    }

    /**
     * Connection-time policy check for the Redis plugin's socket factory. Same contract as
     * {@link #firstAllowedResolvedAddress(String, InetAddress[])}, which it delegates to.
     */
    public static Optional<InetAddress> firstAllowedRedisAddress(String host, InetAddress[] resolvedAddresses) {
        return firstAllowedResolvedAddress(host, resolvedAddresses);
    }

    /**
     * Best-effort, log-only description of the addresses {@code host} currently resolves to, for
     * annotating SSRF block log lines. Does its own lookup and is NOT a security decision — it only
     * explains a block, e.g. distinguishing a host typed as an internal IP literally from a hostname
     * that resolved to loopback / cloud-metadata. Returns {@code "unresolved"} when it can't be
     * resolved (the block may have fired on a literal/denylist hostname). Because it re-resolves, a
     * hostile flipping resolver could in theory report a different address than the one that
     * triggered the block; the annotation is point-in-time and diagnostic only.
     */
    public static String describeResolvedAddresses(String host) {
        try {
            return String.join(
                    ", ",
                    Arrays.stream(InetAddress.getAllByName(host))
                            .map(InetAddress::getHostAddress)
                            .toList());
        } catch (UnknownHostException e) {
            return "unresolved";
        }
    }

    /**
     * Literal/canonical-only block check — no DNS, no network I/O. Catches the static denylist
     * (cloud-metadata IPs), literal non-routable IP-class addresses, and a literal match
     * against any configured internal Redis hostname (session store + git Redis) or the Appsmith
     * instance's own hostname.
     *
     * <p>Returns {@code false} for unparseable input and for anything that requires DNS to
     * decide. Callers that need the DNS-resolved check (IP overlap with the internal Redis or the
     * instance's own IP, hostname-resolves-to-loopback, etc.) should use {@link
     * #isHostBlocked(String)} from an async path that tolerates blocking I/O, or the resolver-hook
     * path {@link #isDisallowedAndFail(String, Promise)} which applies the own-IP overlap post-DNS.
     *
     * <p>Used by {@link WebClientUtils} request filter as the pre-resolver fast path — the
     * Netty resolver runs the DNS-aware check separately via
     * {@link #isDisallowedAndFail(String, Promise)}.
     */
    public static boolean isLiteralBlocked(String host) {
        if (!StringUtils.hasText(host) || ssrfFilterDisabled || isExplicitlyAllowedForTesting(host)) {
            return false;
        }
        final String canonicalHost;
        try {
            canonicalHost = normalizeHostForComparison(host);
        } catch (UnknownHostException e) {
            return false;
        }
        if (DISALLOWED_HOSTS.contains(canonicalHost) || isBlockedIpAddressClass(canonicalHost)) {
            return true;
        }
        // Literal (no-DNS) block for a URL that literally names an internal Redis or the instance's
        // own host. The own-IP overlap — a hostname or raw IP that resolves to the own address — is
        // enforced by the DNS-aware resolver hook via isDisallowedAndFail, so it's intentionally not
        // resolved on this fast path (which is contractually free of DNS / network I/O).
        return internalRedisHosts.contains(canonicalHost) || ownHosts.contains(canonicalHost);
    }

    public static boolean isDisallowedAndFail(String host, Promise<?> promise) {
        if (ssrfFilterDisabled || isExplicitlyAllowedForTesting(host)) {
            return false;
        }
        final String canonicalHost = normalizeHostForComparisonQuietly(host);
        // matchesOwnHost adds the own-host literal + own-IP overlap so the WebClient (Netty) and
        // Elasticsearch resolver hooks — which call this both pre-DNS (host) and post-DNS (resolved
        // address string) — block a datasource pointed at the instance's own routable address by
        // hostname or raw IP, the same address-level policy firstAllowedRedisAddress applies. It is
        // pure set-membership against the cached own IPs (no DNS), safe to run on the resolver
        // EventLoop; the own hostnames are resolved off this path at startup (see registerOwnHost).
        if (DISALLOWED_HOSTS.contains(canonicalHost)
                || isBlockedIpAddressClass(canonicalHost)
                || matchesOwnHost(canonicalHost)) {
            log.warn("Host {} is disallowed. Failing the request.", host);
            if (promise != null) {
                promise.setFailure(new UnknownHostException(HOST_NOT_ALLOWED));
            }
            return true;
        }
        return false;
    }

    public static boolean isBlockedIpAddressClass(String canonicalHost) {
        if (!isValidIpAddress(canonicalHost)) {
            return false;
        }
        try {
            return matchesBlockedAddressClass(parseIpLiteral(stripHostDecorators(canonicalHost)));
        } catch (UnknownHostException e) {
            return false;
        }
    }

    public static boolean matchesBlockedAddressClass(InetAddress address) {
        if (address.isLoopbackAddress()
                || address.isAnyLocalAddress()
                || address.isLinkLocalAddress()
                || address.isMulticastAddress()) {
            return true;
        }
        if (address instanceof Inet6Address) {
            final byte[] addressBytes = address.getAddress();
            // The RFC 8215 local-use NAT64 prefix (64:ff9b:1::/48) is registered Globally Reachable
            // = False, and RFC 8215 §5 forbids assuming where the IPv4 is embedded within it (a
            // §6 checksum-neutral encoding can place it in the low 32 bits while the /48-position
            // bytes hold an unrelated routable-looking value). There is no legitimate external
            // target under it, so block the whole prefix rather than trust any single position.
            if (isNat64LocalUse(addressBytes)) {
                return true;
            }
            // Transition addresses tunnel an IPv4 destination inside an IPv6 wrapper. The wrapper
            // is itself neither loopback nor link-local, so classify what the address actually
            // reaches: 64:ff9b::7f00:1 and 2002:7f00:1:: both arrive at 127.0.0.1.
            for (byte[] embeddedIpv4 : embeddedIpv4Candidates(addressBytes)) {
                try {
                    if (matchesBlockedAddressClass(InetAddress.getByAddress(embeddedIpv4))) {
                        return true;
                    }
                } catch (UnknownHostException e) {
                    // Every candidate is 4 bytes, so this cannot happen; block rather than fall
                    // through if it ever does.
                    return true;
                }
            }
            // fc00::/7 — IPv6 Unique Local Addresses
            return (addressBytes[0] & (byte) 0xFE) == (byte) 0xFC;
        }
        return false;
    }

    private static boolean isValidIpAddress(String host) {
        if (!StringUtils.hasText(host)) {
            return false;
        }
        final String sanitizedHost = stripHostDecorators(host);
        // Apache Commons rejects non-canonical octet forms such as leading zeros, while Netty's
        // parser — the one reactor-netty uses to build the remote address — accepts them and dials
        // the canonical address. Recognizing the union of both keeps the set of literals this
        // filter classifies a superset of the ones the HTTP client is willing to connect to.
        return inetAddressValidator.isValid(sanitizedHost)
                || NetUtil.createByteArrayFromIpAddressString(sanitizedHost) != null;
    }

    static String normalizeHostForComparison(String host) throws UnknownHostException {
        if (!StringUtils.hasText(host)) {
            return host;
        }

        final String normalizedHost = stripHostDecorators(host.trim().toLowerCase(Locale.ROOT));
        return isValidIpAddress(normalizedHost) ? normalizeIpAddress(normalizedHost) : normalizedHost;
    }

    static String normalizeHostForComparisonQuietly(String host) {
        try {
            return normalizeHostForComparison(host);
        } catch (UnknownHostException e) {
            return StringUtils.hasText(host) ? stripHostDecorators(host.trim().toLowerCase(Locale.ROOT)) : host;
        }
    }

    private static String stripHostDecorators(String host) {
        String sanitizedHost = host;
        while (sanitizedHost.endsWith(".")) {
            sanitizedHost = sanitizedHost.substring(0, sanitizedHost.length() - 1);
        }
        if (sanitizedHost.startsWith("[") && sanitizedHost.endsWith("]")) {
            sanitizedHost = sanitizedHost.substring(1, sanitizedHost.length() - 1);
        }
        return sanitizedHost;
    }

    private static String normalizeIpAddress(String host) throws UnknownHostException {
        final InetAddress address = parseIpLiteral(host);

        if (address instanceof Inet6Address) {
            // Collapse every IPv4-in-IPv6 embedding to the address it actually reaches, so one
            // denylist entry covers all of its literal spellings — `100.100.100.200`,
            // `[::100.100.100.200]`, and the NAT64 / 6to4 encodings alike.
            final byte[] embeddedIpv4 = extractEmbeddedIpv4(address.getAddress());
            if (embeddedIpv4 != null) {
                return InetAddress.getByAddress(embeddedIpv4).getHostAddress();
            }
        }

        return address.getHostAddress();
    }

    /**
     * Parses an IP literal with Netty's parser first, so the canonical form this filter compares
     * against is the one reactor-netty would hand the HTTP client. Falls back to the JDK for
     * literals Netty declines but {@link #isValidIpAddress(String)} accepted.
     */
    private static InetAddress parseIpLiteral(String host) throws UnknownHostException {
        final byte[] addressBytes = NetUtil.createByteArrayFromIpAddressString(host);
        return addressBytes != null ? InetAddress.getByAddress(addressBytes) : InetAddress.getByName(host);
    }

    /**
     * The IPv4 address an IPv6 literal canonically represents, or {@code null} if it represents
     * none. Covers the embeddings where the IPv6 address is purely an encoding of an IPv4 one, so
     * collapsing to that IPv4 is a faithful canonical form: IPv4-compatible ({@code ::d.d.d.d}),
     * IPv4-mapped ({@code ::ffff:d.d.d.d}), IPv4-translated ({@code ::ffff:0:d.d.d.d}, RFC 2765),
     * the RFC 6052 well-known NAT64 prefix {@code 64:ff9b::/96} (low 32 bits), and 6to4 (RFC 3056
     * {@code 2002::/16}). The RFC 8215 local-use NAT64 prefix {@code 64:ff9b:1::/48} is not here:
     * it has no fixed embedded-IPv4 position to canonicalize to and is blocked wholesale in
     * {@link #matchesBlockedAddressClass(InetAddress)}.
     */
    private static byte[] extractEmbeddedIpv4(byte[] addressBytes) {
        if (addressBytes.length != 16) {
            return null;
        }
        if (isIpv4CompatibleOrMapped(addressBytes)
                || isIpv4Translated(addressBytes)
                || isNat64WellKnown(addressBytes)) {
            return Arrays.copyOfRange(addressBytes, 12, 16);
        }
        if (isSixToFour(addressBytes)) {
            return Arrays.copyOfRange(addressBytes, 2, 6);
        }
        // The RFC 8215 local-use prefix (64:ff9b:1::/48) is deliberately absent: it has no fixed
        // embedded-IPv4 position to canonicalize to (RFC 8215 §5), so it is not normalized here.
        // matchesBlockedAddressClass blocks the whole prefix instead.
        return null;
    }

    /**
     * Every IPv4 destination an IPv6 literal could deliver to, for classification only. Wider than
     * {@link #extractEmbeddedIpv4(byte[])}: Teredo carries two addresses (its relay server, and a
     * client address obfuscated by ones-complement) and ISATAP's is an interface identifier, so
     * none of them is a canonical form of the address and none may be used to normalize it — but
     * each is somewhere the packet can end up, so each is classified.
     *
     * <p>Together with {@link #extractEmbeddedIpv4(byte[])} this covers the standardized set of
     * IPv4-in-IPv6 embeddings. 6rd (RFC 5969) is deliberately absent: it uses an operator-chosen
     * prefix that cannot be recognized from the address alone.
     */
    private static List<byte[]> embeddedIpv4Candidates(byte[] addressBytes) {
        if (addressBytes.length != 16) {
            return List.of();
        }
        final byte[] canonical = extractEmbeddedIpv4(addressBytes);
        if (canonical != null) {
            return List.of(canonical);
        }
        if (isIsatap(addressBytes)) {
            return List.of(Arrays.copyOfRange(addressBytes, 12, 16));
        }
        if (isTeredo(addressBytes)) {
            final byte[] client = Arrays.copyOfRange(addressBytes, 12, 16);
            for (int i = 0; i < client.length; i++) {
                client[i] ^= (byte) 0xff;
            }
            return List.of(Arrays.copyOfRange(addressBytes, 4, 8), client);
        }
        return List.of();
    }

    /**
     * {@code 64:ff9b::/96} — the RFC 6052 well-known NAT64 prefix. Mandated to use the /96 layout,
     * so the embedded IPv4 is the low 32 bits (bytes 12-15). Requires bytes 4-11 to be zero;
     * without that, a {@code 64:ff9b:1::/48} local-use address would also match and be misread.
     */
    private static boolean isNat64WellKnown(byte[] addressBytes) {
        if (addressBytes[0] != 0x00
                || addressBytes[1] != 0x64
                || addressBytes[2] != (byte) 0xff
                || addressBytes[3] != (byte) 0x9b) {
            return false;
        }
        for (int i = 4; i < 12; i++) {
            if (addressBytes[i] != 0) {
                return false;
            }
        }
        return true;
    }

    /**
     * {@code 64:ff9b:1::/48} — the RFC 8215 local-use NAT64 prefix (registered Globally Reachable
     * = False). RFC 8215 §5 forbids assuming where the IPv4 is embedded within it, so the filter
     * blocks the whole prefix in {@link #matchesBlockedAddressClass(InetAddress)} rather than
     * extract a single position. Other NAT64 prefix lengths use a Network-Specific Prefix that
     * cannot be recognized from the address alone, so — like 6rd — they are out of scope.
     */
    private static boolean isNat64LocalUse(byte[] addressBytes) {
        return addressBytes[0] == 0x00
                && addressBytes[1] == 0x64
                && addressBytes[2] == (byte) 0xff
                && addressBytes[3] == (byte) 0x9b
                && addressBytes[4] == 0x00
                && addressBytes[5] == 0x01;
    }

    /** {@code 2002::/16} — 6to4 carries its IPv4 in bytes 2-5 rather than the low 32 bits. */
    private static boolean isSixToFour(byte[] addressBytes) {
        return addressBytes[0] == 0x20 && addressBytes[1] == 0x02;
    }

    /** {@code ::ffff:0:0:0/96} — the RFC 2765 IPv4-translated form, distinct from IPv4-mapped. */
    private static boolean isIpv4Translated(byte[] addressBytes) {
        for (int i = 0; i < 8; i++) {
            if (addressBytes[i] != 0) {
                return false;
            }
        }
        return addressBytes[8] == (byte) 0xff
                && addressBytes[9] == (byte) 0xff
                && addressBytes[10] == 0
                && addressBytes[11] == 0;
    }

    /** {@code 2001:0::/32} — Teredo (RFC 4380). */
    private static boolean isTeredo(byte[] addressBytes) {
        return addressBytes[0] == 0x20 && addressBytes[1] == 0x01 && addressBytes[2] == 0 && addressBytes[3] == 0;
    }

    /** ISATAP (RFC 5214) — the {@code 0000:5efe} / {@code 0200:5efe} interface identifier. */
    private static boolean isIsatap(byte[] addressBytes) {
        return (addressBytes[8] == 0x00 || addressBytes[8] == 0x02)
                && addressBytes[9] == 0x00
                && addressBytes[10] == 0x5e
                && addressBytes[11] == (byte) 0xfe;
    }

    private static boolean isIpv4CompatibleOrMapped(byte[] addressBytes) {
        if (addressBytes.length != 16) {
            return false;
        }

        for (int i = 0; i < 10; i++) {
            if (addressBytes[i] != 0) {
                return false;
            }
        }

        return (addressBytes[10] == 0 && addressBytes[11] == 0)
                || (addressBytes[10] == (byte) 0xff && addressBytes[11] == (byte) 0xff);
    }
}
