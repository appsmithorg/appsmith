package com.appsmith.server.services.ce;

import com.appsmith.server.configurations.CloudServicesConfig;
import com.appsmith.server.domains.User;
import com.appsmith.server.dtos.PylonEmailHashRequestDTO;
import com.appsmith.server.dtos.PylonEmailHashResponseDTO;
import com.appsmith.server.dtos.ResponseDTO;
import com.appsmith.server.exceptions.AppsmithError;
import com.appsmith.server.exceptions.AppsmithException;
import com.appsmith.server.helpers.SignatureVerifier;
import com.appsmith.server.services.ConfigService;
import com.appsmith.server.solutions.ReleaseNotesService;
import com.appsmith.util.WebClientUtils;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.data.redis.core.ReactiveRedisOperations;
import org.springframework.http.HttpHeaders;
import org.springframework.util.StringUtils;
import org.springframework.web.reactive.function.BodyInserters;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

import java.time.Duration;

import static com.appsmith.server.constants.ApiConstants.CLOUD_SERVICES_SIGNATURE;

/**
 * Fetches the Pylon chat identity-verification hash for a user from Cloud Services and caches it.
 *
 * <p>The HMAC secret used to compute the hash lives only in Cloud Services; the self-hosted instance no longer holds
 * it. The hash changes when that secret is rotated, so it is cached per user (keyed by the user id) for a limited time.
 * On any Cloud Services failure we emit an empty result, which is never cached: the next profile load retries, while
 * the user simply gets an unverified Pylon session in the meantime. A Redis failure is treated as a cache miss.
 */
@Slf4j
public class CacheablePylonHelperCEImpl implements CacheablePylonHelperCE {

    // Entries under "pylonEmailHash:<user id>" have no expiry and can hold a hash made with an old secret. The "v2"
    // segment keeps them from being read.
    private static final String CACHE_KEY_PREFIX = "pylonEmailHash:v2:";

    // Pylon accepts the previous secret for 24 hours after a rotation, so a hash must be replaced sooner than that.
    private static final Duration CACHE_TTL = Duration.ofHours(12);

    // Dedicated WebClient for Cloud Services calls with optimized connection pool
    private final WebClient cloudServicesWebClient;

    private final ConfigService configService;
    private final CloudServicesConfig cloudServicesConfig;
    private final ReleaseNotesService releaseNotesService;
    private final ReactiveRedisOperations<String, String> redisOperations;

    public CacheablePylonHelperCEImpl(
            ConfigService configService,
            CloudServicesConfig cloudServicesConfig,
            ReleaseNotesService releaseNotesService,
            ReactiveRedisOperations<String, String> redisOperations) {
        this.configService = configService;
        this.cloudServicesConfig = cloudServicesConfig;
        this.releaseNotesService = releaseNotesService;
        this.redisOperations = redisOperations;
        this.cloudServicesWebClient = WebClientUtils.createForCloudServices();
    }

    @Override
    public Mono<String> getEmailHash(User user) {
        // Anonymous users still carry a non-empty placeholder email (e.g. "anonymousUser"), so the email
        // check alone would let them through and trigger a pointless CS round-trip on every profile load.
        if (user.isAnonymous() || !StringUtils.hasText(user.getEmail())) {
            return Mono.empty();
        }

        String cacheKey = CACHE_KEY_PREFIX + user.getId();
        return redisOperations
                .opsForValue()
                .get(cacheKey)
                .onErrorResume(error -> {
                    log.warn("Failed to read the Pylon email hash from the cache", error);
                    return Mono.empty();
                })
                .switchIfEmpty(Mono.defer(() -> fetchEmailHash(user).flatMap(hash -> cacheHash(cacheKey, hash))));
    }

    private Mono<String> cacheHash(String cacheKey, String hash) {
        return redisOperations
                .opsForValue()
                .set(cacheKey, hash, CACHE_TTL)
                .onErrorResume(error -> {
                    log.warn("Failed to save the Pylon email hash to the cache", error);
                    return Mono.empty();
                })
                .thenReturn(hash);
    }

    protected Mono<String> fetchEmailHash(User user) {
        return configService
                .getInstanceId()
                .flatMap(instanceId -> {
                    PylonEmailHashRequestDTO requestDTO = new PylonEmailHashRequestDTO(
                            user.getEmail(),
                            new PylonEmailHashRequestDTO.InstanceMetadata(
                                    instanceId, user.getOrganizationId(), releaseNotesService.getRunningVersion()));
                    return cloudServicesWebClient
                            .post()
                            .uri(cloudServicesConfig.getBaseUrlWithSignatureVerification() + "/api/v1/pylon/email-hash")
                            .body(BodyInserters.fromValue(requestDTO))
                            .exchangeToMono(clientResponse -> {
                                if (clientResponse.statusCode().is2xxSuccessful()) {
                                    HttpHeaders headers =
                                            clientResponse.headers().asHttpHeaders();
                                    if (!SignatureVerifier.isSignatureValid(headers)) {
                                        return Mono.error(new AppsmithException(
                                                AppsmithError.INVALID_PARAMETER, CLOUD_SERVICES_SIGNATURE));
                                    }
                                    return clientResponse.bodyToMono(
                                            new ParameterizedTypeReference<
                                                    ResponseDTO<PylonEmailHashResponseDTO>>() {});
                                } else {
                                    return clientResponse.createError();
                                }
                            })
                            // mapNotNull (rather than map) so a CS response with a null `data` or null
                            // `emailHash` completes empty instead of NPE-ing inside the reactor pipeline
                            // and falling through to the noisy onErrorResume warn log below.
                            .mapNotNull(ResponseDTO::getData)
                            .mapNotNull(PylonEmailHashResponseDTO::getEmailHash)
                            .timeout(WebClientUtils.CLOUD_SERVICES_API_TIMEOUT);
                })
                .onErrorResume(error -> {
                    // Chat identity verification is best-effort: if CS is unreachable we degrade to an unverified
                    // Pylon session rather than failing the user profile request.
                    log.warn("Failed to fetch Pylon email hash from Cloud Services: {}", error.getMessage());
                    return Mono.empty();
                });
    }
}
