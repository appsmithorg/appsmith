package com.appsmith.server.services.ce;

import com.appsmith.server.configurations.CloudServicesConfig;
import com.appsmith.server.configurations.CommonConfig;
import com.appsmith.server.configurations.DeploymentProperties;
import com.appsmith.server.domains.User;
import com.appsmith.server.dtos.FeaturesRequestDTO;
import com.appsmith.server.dtos.FeaturesResponseDTO;
import com.appsmith.server.helpers.UserUtils;
import com.appsmith.server.repositories.OrganizationRepository;
import com.appsmith.server.repositories.UserRepository;
import com.appsmith.server.services.ConfigService;
import com.appsmith.server.services.OrganizationService;
import com.appsmith.server.services.UserIdentifierService;
import com.appsmith.server.solutions.ReleaseNotesService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.test.context.support.WithUserDetails;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Reads the instance admins from a real database, to prove that other users' emails are never picked up. */
@SpringBootTest
class CacheableFeatureFlagHelperAdminEmailsTest {

    @Autowired
    OrganizationRepository organizationRepository;

    @Autowired
    OrganizationService organizationService;

    @Autowired
    ConfigService configService;

    @Autowired
    CommonConfig commonConfig;

    @Autowired
    CloudServicesConfig cloudServicesConfig;

    @Autowired
    UserIdentifierService userIdentifierService;

    @Autowired
    ReleaseNotesService releaseNotesService;

    @Autowired
    UserUtils userUtils;

    @Autowired
    UserRepository userRepository;

    private String organizationId;
    private User admin;
    private User otherUser;

    @BeforeEach
    void setUp() {
        organizationId = organizationService.getCurrentUserOrganizationId().block();
        admin = createUser("admin");
        otherUser = createUser("other");
        userUtils.makeInstanceAdministrator(List.of(admin)).block();
    }

    @AfterEach
    void tearDown() {
        userUtils.removeInstanceAdmin(List.of(admin)).block();
        userRepository.deleteAll(List.of(admin, otherUser)).block();
    }

    @Test
    @WithUserDetails("api_user")
    void should_sendInstanceAdminsOnly_when_otherUsersExist() {
        // Given
        List<FeaturesRequestDTO> requests = new ArrayList<>();
        CacheableFeatureFlagHelperCEImpl helper = ceHelperThatRecordsRequests(requests);

        // When
        StepVerifier.create(helper.fetchCachedOrganizationFeatures(organizationId))
                .expectNextCount(1)
                .verifyComplete();

        // Then
        assertThat(requests).hasSize(1);
        assertThat(requests.get(0).getInstanceAdminEmails())
                .contains(admin.getEmail())
                .doesNotContain(otherUser.getEmail());
    }

    @Test
    void should_shareAdminEmails_when_nothingIsConfigured() {
        // When
        boolean isSharingEnabled = commonConfig.getIsAdminEmailSharingEnabled();

        // Then
        assertThat(isSharingEnabled).isTrue();
    }

    private User createUser(String prefix) {
        User user = new User();
        user.setEmail(prefix + "-" + UUID.randomUUID() + "@example.com");
        user.setOrganizationId(organizationId);
        return userRepository.save(user).block();
    }

    private CacheableFeatureFlagHelperCEImpl ceHelperThatRecordsRequests(List<FeaturesRequestDTO> requests) {
        CommonConfig sharingOn = mock(CommonConfig.class);
        when(sharingOn.getIsAdminEmailSharingEnabled()).thenReturn(true);
        when(sharingOn.getIsTelemetryDisabled()).thenReturn(false);
        when(sharingOn.getIsCloudHosting()).thenReturn(false);
        DeploymentProperties ceEdition = mock(DeploymentProperties.class);
        when(ceEdition.getEdition()).thenReturn("CE");

        return new CacheableFeatureFlagHelperCEImpl(
                organizationRepository,
                configService,
                cloudServicesConfig,
                sharingOn,
                userIdentifierService,
                releaseNotesService,
                ceEdition,
                userUtils,
                userRepository) {
            @Override
            public Mono<FeaturesResponseDTO> getRemoteFeaturesForOrganization(FeaturesRequestDTO featuresRequestDTO) {
                requests.add(featuresRequestDTO);
                return Mono.just(new FeaturesResponseDTO());
            }
        };
    }
}
