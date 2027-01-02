package com.appsmith.server.services.ce;

import com.appsmith.server.configurations.CloudServicesConfig;
import com.appsmith.server.configurations.CommonConfig;
import com.appsmith.server.configurations.DeploymentProperties;
import com.appsmith.server.domains.PermissionGroup;
import com.appsmith.server.domains.User;
import com.appsmith.server.dtos.FeaturesRequestDTO;
import com.appsmith.server.dtos.FeaturesResponseDTO;
import com.appsmith.server.helpers.UserUtils;
import com.appsmith.server.repositories.OrganizationRepository;
import com.appsmith.server.repositories.UserRepository;
import com.appsmith.server.services.ConfigService;
import com.appsmith.server.services.UserIdentifierService;
import com.appsmith.server.solutions.ReleaseNotesService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.test.StepVerifier;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** When the business-features call carries the instance admin emails, and when it must not. */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class CacheableFeatureFlagHelperCEImplTest {

    private static final Map<String, Boolean> FEATURES = Map.of("some_feature", true);

    @Mock
    OrganizationRepository organizationRepository;

    @Mock
    ConfigService configService;

    @Mock
    CloudServicesConfig cloudServicesConfig;

    @Mock
    CommonConfig commonConfig;

    @Mock
    UserIdentifierService userIdentifierService;

    @Mock
    ReleaseNotesService releaseNotesService;

    @Mock
    DeploymentProperties deploymentProperties;

    @Mock
    UserUtils userUtils;

    @Mock
    UserRepository userRepository;

    /** Requests that would have gone to Cloud Services. */
    private final List<FeaturesRequestDTO> requests = new ArrayList<>();

    /** Null stands for a failed call, as in the real method. */
    private Map<String, Boolean> featuresFromCloudServices = FEATURES;

    /** Cloud Services answers when this completes. */
    private Mono<Void> cloudServicesAnswers = Mono.empty();

    private CacheableFeatureFlagHelperCEImpl helper;

    @BeforeEach
    void setUp() {
        when(configService.getInstanceId()).thenReturn(Mono.just("instance-1"));
        when(releaseNotesService.getRunningVersion()).thenReturn("v1.90");
        when(deploymentProperties.getEdition()).thenReturn("CE");
        when(commonConfig.getIsAdminEmailSharingEnabled()).thenReturn(true);
        when(commonConfig.getIsTelemetryDisabled()).thenReturn(false);
        when(commonConfig.getIsCloudHosting()).thenReturn(false);
        givenAdmins("admin@example.com");

        helper =
                new CacheableFeatureFlagHelperCEImpl(
                        organizationRepository,
                        configService,
                        cloudServicesConfig,
                        commonConfig,
                        userIdentifierService,
                        releaseNotesService,
                        deploymentProperties,
                        userUtils,
                        userRepository) {
                    @Override
                    public Mono<FeaturesResponseDTO> getRemoteFeaturesForOrganization(
                            FeaturesRequestDTO featuresRequestDTO) {
                        requests.add(featuresRequestDTO);
                        FeaturesResponseDTO response = new FeaturesResponseDTO();
                        response.setFeatures(featuresFromCloudServices);
                        return Mono.just(response).delaySubscription(cloudServicesAnswers);
                    }
                };
    }

    @Test
    void should_sendAdminEmails_when_selfHostedCeWithSharingAndTelemetryOn() {
        // Given
        givenAdmins("admin@example.com", "second@example.com");

        // When
        fetchFeatures();

        // Then
        assertThat(requests).hasSize(1);
        assertThat(requests.get(0).getInstanceAdminEmails()).containsExactly("admin@example.com", "second@example.com");
        assertThat(requests.get(0).getInstanceId()).isEqualTo("instance-1");
        assertThat(requests.get(0).getOrganizationId()).isEqualTo("org-1");
        assertThat(requests.get(0).getAppsmithVersion()).isEqualTo("v1.90");
    }

    @ParameterizedTest
    @CsvSource({"CE, false, false, false", "CE, true, true, false", "CE, true, false, true", "EE, true, false, false"})
    void should_neitherReadNorSendEmails_when_notAllowed(
            String edition, boolean sharingEnabled, boolean telemetryDisabled, boolean cloudHosting)
            throws JsonProcessingException {
        // Given
        when(deploymentProperties.getEdition()).thenReturn(edition);
        when(commonConfig.getIsAdminEmailSharingEnabled()).thenReturn(sharingEnabled);
        when(commonConfig.getIsTelemetryDisabled()).thenReturn(telemetryDisabled);
        when(commonConfig.getIsCloudHosting()).thenReturn(cloudHosting);

        // When
        fetchFeatures();

        // Then
        assertThat(requests).hasSize(1);
        assertThat(new ObjectMapper().writeValueAsString(requests.get(0))).doesNotContain("instanceAdminEmails");
        verifyNoInteractions(userUtils, userRepository);
    }

    @Test
    void should_sendEmailsOnce_when_calledAgainWithinADay() {
        // When
        fetchFeatures();
        fetchFeatures();

        // Then
        assertThat(requests)
                .extracting(FeaturesRequestDTO::getInstanceAdminEmails)
                .containsExactly(List.of("admin@example.com"), List.of());
    }

    @Test
    void should_sendEmailsAgain_when_aDayHasPassed() {
        // Given
        fetchFeatures();
        ReflectionTestUtils.setField(
                helper,
                "adminEmailsSentAt",
                new AtomicReference<>(Instant.now().minus(CacheableFeatureFlagHelperCEImpl.ADMIN_EMAILS_INTERVAL)));

        // When
        fetchFeatures();

        // Then
        assertThat(requests)
                .extracting(FeaturesRequestDTO::getInstanceAdminEmails)
                .containsExactly(List.of("admin@example.com"), List.of("admin@example.com"));
    }

    @Test
    void should_sendEmailsAgain_when_thePreviousCallFailed() {
        // Given
        featuresFromCloudServices = null;
        StepVerifier.create(helper.fetchCachedOrganizationFeatures("org-1"))
                .assertNext(cached -> assertThat(cached.getFeatures()).isEmpty())
                .verifyComplete();
        featuresFromCloudServices = FEATURES;

        // When
        fetchFeatures();

        // Then
        assertThat(requests)
                .extracting(FeaturesRequestDTO::getInstanceAdminEmails)
                .containsExactly(List.of("admin@example.com"), List.of("admin@example.com"));
    }

    @Test
    void should_sendEmailsOnce_when_twoCallsRunAtTheSameTime() {
        // Given
        Sinks.Empty<Void> answer = Sinks.empty();
        cloudServicesAnswers = answer.asMono();

        // When
        StepVerifier.create(Mono.zip(
                        helper.fetchCachedOrganizationFeatures("org-1"),
                        helper.fetchCachedOrganizationFeatures("org-1")))
                .then(answer::tryEmitEmpty)
                .expectNextCount(1)
                .verifyComplete();

        // Then
        assertThat(requests)
                .extracting(FeaturesRequestDTO::getInstanceAdminEmails)
                .containsExactly(List.of("admin@example.com"), List.of());
    }

    @Test
    void should_sendEmailsAgain_when_thePreviousCallWasCancelled() {
        // Given
        cloudServicesAnswers = Mono.never();
        Disposable runningCall = helper.fetchCachedOrganizationFeatures("org-1").subscribe();
        runningCall.dispose();
        cloudServicesAnswers = Mono.empty();

        // When
        fetchFeatures();

        // Then
        assertThat(requests)
                .extracting(FeaturesRequestDTO::getInstanceAdminEmails)
                .containsExactly(List.of("admin@example.com"), List.of("admin@example.com"));
    }

    @Test
    void should_stillFetchFeaturesAndRetryEmails_when_emailsCannotBeRead() {
        // Given
        when(userUtils.getInstanceAdminPermissionGroup())
                .thenReturn(Mono.error(new IllegalStateException("database down")));
        fetchFeatures();
        givenAdmins("admin@example.com");

        // When
        fetchFeatures();

        // Then
        assertThat(requests)
                .extracting(FeaturesRequestDTO::getInstanceAdminEmails)
                .containsExactly(List.of(), List.of("admin@example.com"));
    }

    @Test
    void should_stillFetchFeatures_when_readingTheEmailsHangs() {
        // Given
        when(userUtils.getInstanceAdminPermissionGroup()).thenReturn(Mono.never());

        // When
        StepVerifier.withVirtualTime(() -> helper.fetchCachedOrganizationFeatures("org-1"))
                .thenAwait(CacheableFeatureFlagHelperCEImpl.ADMIN_EMAILS_READ_TIMEOUT)
                .assertNext(cached -> assertThat(cached.getFeatures()).isEqualTo(FEATURES))
                .expectComplete()
                .verify(Duration.ofSeconds(10));

        // Then
        assertThat(requests)
                .extracting(FeaturesRequestDTO::getInstanceAdminEmails)
                .containsExactly(List.of());
    }

    @Test
    void should_sendOnlyTheLimit_when_thereAreMoreAdmins() {
        // Given
        String[] emails = IntStream.rangeClosed(0, CacheableFeatureFlagHelperCEImpl.MAX_ADMIN_EMAILS)
                .mapToObj(i -> "admin" + i + "@example.com")
                .toArray(String[]::new);
        givenAdmins(emails);

        // When
        fetchFeatures();

        // Then
        assertThat(requests.get(0).getInstanceAdminEmails()).hasSize(CacheableFeatureFlagHelperCEImpl.MAX_ADMIN_EMAILS);
    }

    private void fetchFeatures() {
        StepVerifier.create(helper.fetchCachedOrganizationFeatures("org-1"))
                .assertNext(cached -> assertThat(cached.getFeatures()).isEqualTo(FEATURES))
                .verifyComplete();
    }

    private void givenAdmins(String... emails) {
        PermissionGroup instanceAdmins = new PermissionGroup();
        instanceAdmins.setAssignedToUserIds(Set.of("admin-id"));
        when(userUtils.getInstanceAdminPermissionGroup()).thenReturn(Mono.just(instanceAdmins));
        when(userRepository.findAllById(Set.of("admin-id")))
                .thenReturn(Flux.just(emails).map(email -> {
                    User user = new User();
                    user.setEmail(email);
                    return user;
                }));
    }
}
