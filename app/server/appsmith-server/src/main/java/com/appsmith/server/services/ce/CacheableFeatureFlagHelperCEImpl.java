package com.appsmith.server.services.ce;

import com.appsmith.caching.annotations.Cache;
import com.appsmith.caching.annotations.CacheEvict;
import com.appsmith.server.configurations.CloudServicesConfig;
import com.appsmith.server.configurations.CommonConfig;
import com.appsmith.server.configurations.DeploymentProperties;
import com.appsmith.server.configurations.DeploymentPropertiesCE;
import com.appsmith.server.domains.Organization;
import com.appsmith.server.domains.User;
import com.appsmith.server.dtos.FeaturesRequestDTO;
import com.appsmith.server.dtos.FeaturesResponseDTO;
import com.appsmith.server.dtos.ResponseDTO;
import com.appsmith.server.exceptions.AppsmithError;
import com.appsmith.server.exceptions.AppsmithException;
import com.appsmith.server.featureflags.CachedFeatures;
import com.appsmith.server.featureflags.CachedFlags;
import com.appsmith.server.featureflags.FeatureFlagIdentityTraits;
import com.appsmith.server.helpers.CollectionUtils;
import com.appsmith.server.helpers.SignatureVerifier;
import com.appsmith.server.helpers.UserUtils;
import com.appsmith.server.repositories.OrganizationRepository;
import com.appsmith.server.repositories.UserRepository;
import com.appsmith.server.services.ConfigService;
import com.appsmith.server.services.UserIdentifierService;
import com.appsmith.server.solutions.ReleaseNotesService;
import com.appsmith.util.WebClientUtils;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.ObjectUtils;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.reactive.function.BodyInserters;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static com.appsmith.server.constants.ApiConstants.CLOUD_SERVICES_SIGNATURE;
import static com.appsmith.server.constants.ce.FieldNameCE.DEFAULT;

@Slf4j
public class CacheableFeatureFlagHelperCEImpl implements CacheableFeatureFlagHelperCE {

    static final Duration ADMIN_EMAILS_INTERVAL = Duration.ofDays(1);

    static final Duration ADMIN_EMAILS_READ_TIMEOUT = Duration.ofSeconds(5);

    /** Cloud Services keeps no more than this many. */
    static final int MAX_ADMIN_EMAILS = 20;

    // Dedicated WebClient for Cloud Services calls with optimized connection pool
    private final WebClient cloudServicesWebClient;

    private final OrganizationRepository organizationRepository;
    private final ConfigService configService;
    private final CloudServicesConfig cloudServicesConfig;
    private final CommonConfig commonConfig;
    private final UserIdentifierService userIdentifierService;
    private final ReleaseNotesService releaseNotesService;
    private final DeploymentProperties deploymentProperties;
    private final UserUtils userUtils;
    private final UserRepository userRepository;

    // Kept in memory, so a restart sends the emails once more.
    private final AtomicReference<Instant> adminEmailsSentAt = new AtomicReference<>(Instant.EPOCH);

    public CacheableFeatureFlagHelperCEImpl(
            OrganizationRepository organizationRepository,
            ConfigService configService,
            CloudServicesConfig cloudServicesConfig,
            CommonConfig commonConfig,
            UserIdentifierService userIdentifierService,
            ReleaseNotesService releaseNotesService,
            DeploymentProperties deploymentProperties,
            UserUtils userUtils,
            UserRepository userRepository) {
        this.organizationRepository = organizationRepository;
        this.configService = configService;
        this.cloudServicesConfig = cloudServicesConfig;
        this.commonConfig = commonConfig;
        this.userIdentifierService = userIdentifierService;
        this.releaseNotesService = releaseNotesService;
        this.deploymentProperties = deploymentProperties;
        this.userUtils = userUtils;
        this.userRepository = userRepository;

        // Initialize dedicated WebClient for Cloud Services with optimized connection pool
        this.cloudServicesWebClient = WebClientUtils.createForCloudServices();
    }

    @Cache(cacheName = "featureFlag", key = "{#userIdentifier}")
    @Override
    public Mono<CachedFlags> fetchUserCachedFlags(String userIdentifier, User user) {
        return this.forceAllRemoteFeatureFlagsForUser(userIdentifier, user).flatMap(flags -> {
            CachedFlags cachedFlags = new CachedFlags();
            cachedFlags.setRefreshedAt(Instant.now());
            cachedFlags.setFlags(flags);
            // if cs is down, returning the empty flags, so the request doesn't error out.
            // setting the refreshed at to an older time, so that the next call reaches to CS
            if (flags.isEmpty()) {
                cachedFlags.setRefreshedAt(Instant.now().minus(1, ChronoUnit.DAYS));
            }
            return Mono.just(cachedFlags);
        });
    }

    @Cache(cacheName = "featureFlag", key = "{#userIdentifier}")
    @Override
    public Mono<CachedFlags> updateUserCachedFlags(String userIdentifier, CachedFlags cachedFlags) {
        return Mono.just(cachedFlags);
    }

    private Mono<Map<String, Object>> getUserDefaultTraits(User user) {
        return configService.getInstanceId().map(instanceId -> {
            Map<String, Object> userTraits = new HashMap<>();
            String emailTrait;
            String emailDomain = userIdentifierService.getEmailDomain(user.getEmail());
            if (!commonConfig.getIsCloudHosting()) {
                emailTrait = userIdentifierService.hash(user.getEmail());
                if (emailDomain != null) {
                    emailDomain = userIdentifierService.hash(emailDomain);
                }
            } else {
                emailTrait = user.getEmail();
            }
            userTraits.put("email", emailTrait);
            userTraits.put("instanceId", instanceId);
            userTraits.put("organizationId", user.getOrganizationId());
            userTraits.put("emailDomain", emailDomain);
            userTraits.put("isTelemetryOn", !commonConfig.getIsTelemetryDisabled());
            // for anonymous user, user.getCreatedAt() is null
            if (user.getCreatedAt() != null) {
                userTraits.put("createdAt", user.getCreatedAt().getEpochSecond());
            }
            userTraits.put("defaultTraitsUpdatedAt", Instant.now().getEpochSecond());
            userTraits.put("type", "user");
            return userTraits;
        });
    }

    @CacheEvict(cacheName = "featureFlag", key = "{#userIdentifier}")
    @Override
    public Mono<Void> evictUserCachedFlags(String userIdentifier) {
        return Mono.empty();
    }

    private Mono<Map<String, Boolean>> forceAllRemoteFeatureFlagsForUser(String userIdentifier, User user) {
        Mono<String> instanceIdMono = configService.getInstanceId();
        // TODO: Convert to current organization when the feature is enabled
        Mono<Organization> organizationMono = organizationRepository.findBySlug(DEFAULT);
        return Mono.zip(instanceIdMono, organizationMono, getUserDefaultTraits(user))
                .flatMap(objects -> {
                    String organizationId = objects.getT2().getId();
                    String appsmithVersion = releaseNotesService.getRunningVersion();
                    FeatureFlagIdentityTraits featureFlagIdentityTraits = new FeatureFlagIdentityTraits(
                            objects.getT1(), organizationId, Set.of(userIdentifier), objects.getT3(), appsmithVersion);
                    return this.getRemoteFeatureFlagsByIdentity(featureFlagIdentityTraits);
                })
                .map(newValue -> ObjectUtils.defaultIfNull(newValue.get(userIdentifier), Map.of()));
    }

    /**
     * This method will call the cloud services which will call the flagsmith sdk.
     * The default traits and the user identifier are passed to flagsmith sdk which internally will set the traits
     * for the user and also returns the flags in the same sdk call.
     * @param featureFlagIdentityTraits
     * @return
     */
    private Mono<Map<String, Map<String, Boolean>>> getRemoteFeatureFlagsByIdentity(
            FeatureFlagIdentityTraits featureFlagIdentityTraits) {
        return cloudServicesWebClient
                .post()
                .uri(cloudServicesConfig.getBaseUrlWithSignatureVerification() + "/api/v1/feature-flags")
                .body(BodyInserters.fromValue(featureFlagIdentityTraits))
                .exchangeToMono(clientResponse -> {
                    if (clientResponse.statusCode().is2xxSuccessful()) {
                        HttpHeaders headers = clientResponse.headers().asHttpHeaders();
                        if (!SignatureVerifier.isSignatureValid(headers)) {
                            return Mono.error(
                                    new AppsmithException(AppsmithError.INVALID_PARAMETER, CLOUD_SERVICES_SIGNATURE));
                        }
                        return clientResponse.bodyToMono(
                                new ParameterizedTypeReference<ResponseDTO<Map<String, Map<String, Boolean>>>>() {});
                    } else {
                        return clientResponse.createError();
                    }
                })
                .map(ResponseDTO::getData)
                .timeout(WebClientUtils.CLOUD_SERVICES_API_TIMEOUT)
                .onErrorMap(
                        // Only map errors if we haven't already wrapped them into an AppsmithException
                        e -> !(e instanceof AppsmithException),
                        e -> new AppsmithException(AppsmithError.CLOUD_SERVICES_ERROR, e.getMessage()))
                .onErrorResume(error -> {
                    // We're gobbling up errors here so that all feature flags are turned off by default
                    // This will be problematic if we do not maintain code to reflect validity of flags
                    log.debug("Received error from CS for feature flags: {}", error.getMessage());
                    return Mono.just(new HashMap<>());
                });
    }

    /**
     * To fetch the organization new features via cache
     * @param organizationId Id of the organization
     * @return Mono of CachedFeatures
     */
    @Cache(cacheName = "organizationNewFeatures", key = "{#organizationId}")
    @Override
    public Mono<CachedFeatures> fetchCachedOrganizationFeatures(String organizationId) {
        return this.forceAllRemoteFeaturesForOrganization(organizationId).flatMap(flags -> {
            CachedFeatures cachedFeatures = new CachedFeatures();
            cachedFeatures.setFeatures(flags);
            // If CS is down we expect the empty flags, from upstream method. Hence, setting the refreshed at to past
            // so that the next call will have the force refresh.
            if (CollectionUtils.isNullOrEmpty(flags)) {
                cachedFeatures.setRefreshedAt(Instant.now().minus(1, ChronoUnit.DAYS));
            } else {
                cachedFeatures.setRefreshedAt(Instant.now());
            }
            return Mono.just(cachedFeatures);
        });
    }

    @Cache(cacheName = "organizationNewFeatures", key = "{#organizationId}")
    @Override
    public Mono<CachedFeatures> updateCachedOrganizationFeatures(String organizationId, CachedFeatures cachedFeatures) {
        log.debug("Updating cached organization features for organization: {}", organizationId);
        return Mono.just(cachedFeatures);
    }

    /**
     * To evict the organization new features cache
     * @param organizationId Id of the organization
     * @return Mono of Void
     */
    @CacheEvict(cacheName = "organizationNewFeatures", key = "{#organizationId}")
    @Override
    public Mono<Void> evictCachedOrganizationFeatures(String organizationId) {
        return Mono.empty();
    }

    /**
     * To force fetch all organization features from Cloud Services
     * @param organizationId Id of the organization
     * @return Mono of Map
     */
    private Mono<Map<String, Boolean>> forceAllRemoteFeaturesForOrganization(String organizationId) {
        return Mono.defer(() -> {
                    Instant lastSentAt = adminEmailsSentAt.get();
                    Instant now = Instant.now();
                    // Claimed before the call, so that two calls at the same time do not both send the emails.
                    boolean isClaimed = isAdminEmailSharingAllowed()
                            && !lastSentAt.isAfter(now.minus(ADMIN_EMAILS_INTERVAL))
                            && adminEmailsSentAt.compareAndSet(lastSentAt, now);
                    if (!isClaimed) {
                        return fetchRemoteFeatures(organizationId, List.of());
                    }
                    AtomicBoolean isSent = new AtomicBoolean();
                    return getAdminEmails()
                            .flatMap(emails -> fetchRemoteFeatures(organizationId, emails)
                                    // A failed call has no features map.
                                    .doOnNext(responseDTO ->
                                            isSent.set(responseDTO.getFeatures() != null && !emails.isEmpty())))
                            // Not sent, for whatever reason: the emails stay due for the next call.
                            .doFinally(signal -> {
                                if (!isSent.get()) {
                                    adminEmailsSentAt.compareAndSet(now, lastSentAt);
                                }
                            });
                })
                .map(responseDTO -> CollectionUtils.isNullOrEmpty(responseDTO.getFeatures())
                        ? new HashMap<>()
                        : responseDTO.getFeatures());
    }

    private Mono<FeaturesResponseDTO> fetchRemoteFeatures(String organizationId, List<String> instanceAdminEmails) {
        String appsmithVersion = releaseNotesService.getRunningVersion();
        return configService
                .getInstanceId()
                .map(instanceId -> {
                    FeaturesRequestDTO featuresRequestDTO = new FeaturesRequestDTO();
                    featuresRequestDTO.setOrganizationId(organizationId);
                    featuresRequestDTO.setInstanceId(instanceId);
                    featuresRequestDTO.setInstanceAdminEmails(instanceAdminEmails);
                    featuresRequestDTO.setAppsmithVersion(appsmithVersion);
                    featuresRequestDTO.setIsCloudHosting(commonConfig.getIsCloudHosting());
                    return featuresRequestDTO;
                })
                .flatMap(this::getRemoteFeaturesForOrganization);
    }

    /** Only a self-hosted Community Edition instance with telemetry and admin email sharing on may send them. */
    private boolean isAdminEmailSharingAllowed() {
        return DeploymentPropertiesCE.EDITION_CE.equals(deploymentProperties.getEdition())
                && commonConfig.getIsAdminEmailSharingEnabled()
                && !commonConfig.getIsTelemetryDisabled()
                && !commonConfig.getIsCloudHosting();
    }

    /** Emails of the instance admins. An error or a slow read gives an empty list and must not stop the features call. */
    private Mono<List<String>> getAdminEmails() {
        return Mono.defer(userUtils::getInstanceAdminPermissionGroup)
                .flatMapMany(permissionGroup -> userRepository.findAllById(permissionGroup.getAssignedToUserIds()))
                .mapNotNull(User::getEmail)
                .take(MAX_ADMIN_EMAILS)
                .collectList()
                .timeout(ADMIN_EMAILS_READ_TIMEOUT)
                .onErrorResume(error -> {
                    log.warn("Could not read the instance admin emails for Cloud Services", error);
                    return Mono.just(List.of());
                });
    }

    /**
     * To get all organization features from Cloud Services.
     * @param featuresRequestDTO FeaturesRequestDTO
     * @return Mono of Map
     */
    @Override
    public Mono<FeaturesResponseDTO> getRemoteFeaturesForOrganization(FeaturesRequestDTO featuresRequestDTO) {
        Mono<ResponseEntity<ResponseDTO<FeaturesResponseDTO>>> responseEntityMono = cloudServicesWebClient
                .post()
                .uri(cloudServicesConfig.getBaseUrlWithSignatureVerification() + "/api/v1/business-features")
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .body(BodyInserters.fromValue(featuresRequestDTO))
                .retrieve()
                .toEntity(new ParameterizedTypeReference<>() {});

        return responseEntityMono
                .flatMap(entity -> {
                    HttpHeaders headers = entity.getHeaders();
                    if (!SignatureVerifier.isSignatureValid(headers)) {
                        return Mono.error(
                                new AppsmithException(AppsmithError.INVALID_PARAMETER, CLOUD_SERVICES_SIGNATURE));
                    }
                    return Mono.just(Objects.requireNonNull(entity.getBody()));
                })
                .map(ResponseDTO::getData)
                .timeout(WebClientUtils.CLOUD_SERVICES_API_TIMEOUT)
                .onErrorMap(
                        // Only map errors if we haven't already wrapped them into an AppsmithException
                        e -> !(e instanceof AppsmithException),
                        e -> new AppsmithException(AppsmithError.CLOUD_SERVICES_ERROR, e.getMessage()))
                .onErrorResume(error -> {
                    log.error("Received error from CS while fetching features: {}", error.getMessage(), error);
                    // Don't throw the exception as the downstream method expects a valid response even if API fails
                    return Mono.just(new FeaturesResponseDTO());
                });
    }
}
