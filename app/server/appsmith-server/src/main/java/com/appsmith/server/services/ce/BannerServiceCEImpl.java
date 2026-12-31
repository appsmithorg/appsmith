package com.appsmith.server.services.ce;

import com.appsmith.server.configurations.CloudServicesConfig;
import com.appsmith.server.configurations.ProjectProperties;
import com.appsmith.server.domains.User;
import com.appsmith.server.dtos.BannerDTO;
import com.appsmith.server.dtos.BannerRequestDTO;
import com.appsmith.server.dtos.ResponseDTO;
import com.appsmith.server.helpers.UserUtils;
import com.appsmith.server.services.ConfigService;
import com.appsmith.server.services.SessionUserService;
import com.appsmith.util.WebClientUtils;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.util.StringUtils;
import org.springframework.web.reactive.function.BodyInserters;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.net.URISyntaxException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Fetches in-app banners from Cloud Services.
 *
 * <ul>
 *   <li>Lists are cached per organization ID, lower-cased email and role. The organization ID is the one the request
 *       is sent for, from {@link #resolveOrganizationId}. A list is fresh for 15 minutes.
 *   <li>When Cloud Services fails, the cached list is served for up to 1 hour after it was fetched.
 *   <li>A Cloud Services failure pauses banner calls from this server pod for 5 minutes.
 *   <li>These failures do not pause: a 400 or 422 answer, and a local failure before the call (user, role or
 *       organization ID lookup, or request build).
 *   <li>A pause or a rejection that starts while a request is being built stops that request's call. So does a fresh
 *       list for the same key cached meanwhile, which is served instead.
 *   <li>After a 400 or 422 answer, Cloud Services is not called for that organization ID, email and role for 15
 *       minutes, and the cached list keeps its original fetch time.
 *   <li>A banner's {@code ctaUrl} is set to {@code null} unless it is an absolute http or https URL with a host.
 * </ul>
 */
@Slf4j
public class BannerServiceCEImpl implements BannerServiceCE {

    static final Duration CACHE_TTL = Duration.ofMinutes(15);
    static final Duration STALE_LIMIT = Duration.ofHours(1);
    static final Duration FAILURE_PAUSE = Duration.ofMinutes(5);
    static final Duration CLOUD_SERVICES_TIMEOUT = Duration.ofSeconds(3);
    static final int MAX_CACHE_ENTRIES = 10_000;

    private static final String ROLE_ADMIN = "ADMIN";
    private static final String ROLE_USER = "USER";

    private final CloudServicesConfig cloudServicesConfig;
    private final ConfigService configService;
    private final SessionUserService sessionUserService;
    private final UserUtils userUtils;
    private final ProjectProperties projectProperties;
    private final Clock clock;
    private final Duration cloudServicesTimeout;

    /**
     * Freshness and staleness come from {@link CachedBanners#fetchedAt()} and {@link #clock}. Guava's expiry only
     * bounds memory.
     */
    private final Cache<BannerCacheKey, CachedBanners> cache = CacheBuilder.newBuilder()
            .expireAfterWrite(STALE_LIMIT)
            .maximumSize(MAX_CACHE_ENTRIES)
            .build();

    /**
     * Time of the last 400 or 422 answer per key. The rejection window comes from {@link #clock}. Guava's expiry only
     * bounds memory.
     */
    private final Cache<BannerCacheKey, Instant> rejections = CacheBuilder.newBuilder()
            .expireAfterWrite(CACHE_TTL)
            .maximumSize(MAX_CACHE_ENTRIES)
            .build();

    /**
     * Cloud Services is not called while the current time is before this instant. Shared by every user of the pod.
     */
    private volatile Instant pausedUntil = Instant.MIN;

    public BannerServiceCEImpl(
            CloudServicesConfig cloudServicesConfig,
            ConfigService configService,
            SessionUserService sessionUserService,
            UserUtils userUtils,
            ProjectProperties projectProperties) {
        this(
                cloudServicesConfig,
                configService,
                sessionUserService,
                userUtils,
                projectProperties,
                Clock.systemUTC(),
                CLOUD_SERVICES_TIMEOUT);
    }

    /** Test seam: tests pass their own clock and Cloud Services timeout. */
    protected BannerServiceCEImpl(
            CloudServicesConfig cloudServicesConfig,
            ConfigService configService,
            SessionUserService sessionUserService,
            UserUtils userUtils,
            ProjectProperties projectProperties,
            Clock clock,
            Duration cloudServicesTimeout) {
        this.cloudServicesConfig = cloudServicesConfig;
        this.configService = configService;
        this.sessionUserService = sessionUserService;
        this.userUtils = userUtils;
        this.projectProperties = projectProperties;
        this.clock = clock;
        this.cloudServicesTimeout = cloudServicesTimeout;
    }

    @Override
    public Mono<List<BannerDTO>> getBanners() {
        // Mono.defer sends a synchronous throw to onErrorResume. bannersFor handles its own errors once it has a
        // cache key, so this handler sees only failures before that point.
        return Mono.defer(sessionUserService::getCurrentUser)
                .flatMap(user -> {
                    if (user.isAnonymous()) {
                        return Mono.just(List.<BannerDTO>of());
                    }
                    return Mono.defer(() -> userUtils.isSuperUser(user))
                            .map(isSuperUser -> isSuperUser ? ROLE_ADMIN : ROLE_USER)
                            .switchIfEmpty(Mono.error(new IllegalStateException("Could not resolve the user's role")))
                            .flatMap(role -> bannersFor(user, role));
                })
                .onErrorResume(error -> Mono.just(onLocalFailure(error, null)))
                .defaultIfEmpty(List.of());
    }

    /**
     * Returns the ID of the organization the banner request is sent for. The cache key uses the same ID.
     */
    protected Mono<String> resolveOrganizationId(User user) {
        return Mono.justOrEmpty(user.getOrganizationId());
    }

    protected Mono<BannerRequestDTO> buildRequest(User user, String role, String organizationId) {
        return configService.getInstanceId().map(instanceId -> {
            BannerRequestDTO.RequestUser requestUser = new BannerRequestDTO.RequestUser();
            requestUser.setEmail(user.getEmail());
            requestUser.setRole(role);

            BannerRequestDTO request = new BannerRequestDTO();
            request.setInstanceId(instanceId);
            request.setOrganizationId(organizationId);
            request.setAppsmithVersion(projectProperties.getVersion());
            request.setUser(requestUser);
            return request;
        });
    }

    /**
     * Resolves the organization ID, then serves the banners for that organization, the user's email and the role. A
     * blank organization ID is a local failure.
     */
    private Mono<List<BannerDTO>> bannersFor(User user, String role) {
        // Mono.defer sends a synchronous throw to the onErrorResume in getBanners.
        return Mono.defer(() -> resolveOrganizationId(user))
                .filter(StringUtils::hasText)
                .switchIfEmpty(Mono.error(new IllegalStateException("Could not resolve the organization ID")))
                .flatMap(organizationId -> bannersFor(user, role, organizationId));
    }

    /**
     * Returns the fresh cached list, else the stale list or an empty list while calls are paused or the key was
     * rejected recently, else fetches from Cloud Services. A failure returns the stale list or an empty list.
     */
    private Mono<List<BannerDTO>> bannersFor(User user, String role, String organizationId) {
        BannerCacheKey key = BannerCacheKey.of(organizationId, user.getEmail(), role);
        CachedBanners cached = cache.getIfPresent(key);
        Instant now = clock.instant();

        if (isYoungerThan(cached, CACHE_TTL, now)) {
            return Mono.just(cached.banners());
        }
        if (isBlocked(key, now)) {
            return Mono.just(staleOrEmpty(key, now));
        }

        // Mono.defer sends a synchronous throw to onErrorResume. fetchAndCache handles its own errors, so this
        // handler sees only request-build failures.
        return Mono.defer(() -> buildRequest(user, role, organizationId))
                .switchIfEmpty(Mono.error(new IllegalStateException("Could not build the banner request")))
                .flatMap(request -> fetchAndCache(request, key))
                .onErrorResume(error -> Mono.just(onLocalFailure(error, key)));
    }

    /**
     * Calls Cloud Services and caches the result. Runs when the request build completes. A list for this key that
     * became fresh during the build is returned without a call. A pause or a rejection for this key that started
     * during the build returns the stale list or an empty list without a call.
     */
    private Mono<List<BannerDTO>> fetchAndCache(BannerRequestDTO request, BannerCacheKey key) {
        Instant now = clock.instant();
        CachedBanners cached = cache.getIfPresent(key);
        if (isYoungerThan(cached, CACHE_TTL, now)) {
            return Mono.just(cached.banners());
        }
        if (isBlocked(key, now)) {
            return Mono.just(staleOrEmpty(key, now));
        }
        return Mono.defer(() -> fetchBanners(request))
                .map(banners -> {
                    cache.put(key, new CachedBanners(banners, clock.instant()));
                    rejections.invalidate(key);
                    return banners;
                })
                .onErrorResume(error -> Mono.just(onFailure(error, key)));
    }

    /** Returns true while calls are paused or Cloud Services rejected this key recently. */
    private boolean isBlocked(BannerCacheKey key, Instant now) {
        return now.isBefore(pausedUntil) || isRecentRejection(rejections.getIfPresent(key), now);
    }

    private Mono<List<BannerDTO>> fetchBanners(BannerRequestDTO request) {
        log.debug("Fetching banners from Cloud Services");
        return WebClientUtils.create(cloudServicesConfig.getBaseUrl())
                .post()
                .uri("/api/v1/banners")
                .body(BodyInserters.fromValue(request))
                .exchangeToMono(clientResponse -> {
                    if (clientResponse.statusCode().is2xxSuccessful()) {
                        return clientResponse.bodyToMono(
                                new ParameterizedTypeReference<ResponseDTO<List<BannerDTO>>>() {});
                    }
                    return clientResponse.createError();
                })
                .switchIfEmpty(Mono.error(new IllegalStateException("Cloud Services returned an empty body")))
                .timeout(cloudServicesTimeout)
                .flatMap(response -> {
                    if (response.getData() == null) {
                        return Mono.error(new IllegalStateException("Cloud Services returned no banner data"));
                    }
                    return Mono.just(response.getData().stream()
                            .filter(Objects::nonNull)
                            .filter(banner -> StringUtils.hasText(banner.getKey()))
                            .map(banner -> {
                                if (!isSafeCtaUrl(banner.getCtaUrl())) {
                                    banner.setCtaUrl(null);
                                }
                                return banner;
                            })
                            .toList());
                });
    }

    /**
     * Handles a failed Cloud Services call. A 400 or 422 is recorded for this key only, so it does not pause. Any other
     * failure starts a pause.
     */
    private List<BannerDTO> onFailure(Throwable error, BannerCacheKey key) {
        Instant now = clock.instant();
        Integer status = error instanceof WebClientResponseException responseError
                ? responseError.getStatusCode().value()
                : null;
        if (status != null && (status == 400 || status == 422)) {
            // A concurrent call that already recorded a rejection for this key has logged it.
            Instant previous = rejections.asMap().put(key, now);
            if (!isRecentRejection(previous, now)) {
                log.warn("Cloud Services rejected the banner request with status {}", status);
            }
            return staleOrEmpty(key, now);
        }
        // The message and the Throwable can carry text from the response, so neither is logged.
        if (startPause(now)) {
            String errorClass = error.getClass().getSimpleName();
            String rootCauseClass =
                    NestedExceptionUtils.getMostSpecificCause(error).getClass().getSimpleName();
            if (status != null) {
                log.warn(
                        "Banner calls to Cloud Services are paused for 5 minutes after {} (root cause {}) with status {}",
                        errorClass,
                        rootCauseClass,
                        status);
            } else {
                log.warn(
                        "Banner calls to Cloud Services are paused for 5 minutes after {} (root cause {})",
                        errorClass,
                        rootCauseClass);
            }
        }
        return staleOrEmpty(key, now);
    }

    /**
     * Handles a failure before the Cloud Services call. It does not pause. Without a key, as when the user, role or
     * organization ID cannot be resolved, it returns an empty list.
     */
    private List<BannerDTO> onLocalFailure(Throwable error, BannerCacheKey key) {
        log.warn("Could not prepare the banner request", error);
        return key == null ? List.of() : staleOrEmpty(key, clock.instant());
    }

    /**
     * Starts a pause unless one is already running, so that concurrent failures log one warning.
     */
    private synchronized boolean startPause(Instant now) {
        if (now.isBefore(pausedUntil)) {
            return false;
        }
        pausedUntil = now.plus(FAILURE_PAUSE);
        return true;
    }

    /** Keeps only an absolute http or https URL with a host. */
    private static boolean isSafeCtaUrl(String ctaUrl) {
        if (!StringUtils.hasText(ctaUrl)) {
            return false;
        }
        URI uri;
        try {
            uri = new URI(ctaUrl);
        } catch (URISyntaxException e) {
            return false;
        }
        String scheme = uri.getScheme();
        return ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))
                && StringUtils.hasText(uri.getHost());
    }

    /**
     * Reads the cache when called, so that a list cached by a concurrent call counts. Returns that list when it is
     * under 1 hour old, else an empty list.
     */
    private List<BannerDTO> staleOrEmpty(BannerCacheKey key, Instant now) {
        CachedBanners cached = cache.getIfPresent(key);
        return isYoungerThan(cached, STALE_LIMIT, now) ? cached.banners() : List.of();
    }

    private static boolean isRecentRejection(Instant rejectedAt, Instant now) {
        return rejectedAt != null && Duration.between(rejectedAt, now).compareTo(CACHE_TTL) < 0;
    }

    private static boolean isYoungerThan(CachedBanners cached, Duration limit, Instant now) {
        return cached != null && Duration.between(cached.fetchedAt(), now).compareTo(limit) < 0;
    }

    private record BannerCacheKey(String organizationId, String email, String role) {

        static BannerCacheKey of(String organizationId, String email, String role) {
            return new BannerCacheKey(organizationId, email == null ? null : email.toLowerCase(Locale.ROOT), role);
        }
    }

    private record CachedBanners(List<BannerDTO> banners, Instant fetchedAt) {}
}
