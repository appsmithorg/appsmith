package com.appsmith.server.services.ce;

import com.appsmith.caching.components.CacheManager;
import com.appsmith.server.configurations.CommonConfig;
import com.appsmith.server.constants.FeatureMigrationType;
import com.appsmith.server.constants.LicensePlan;
import com.appsmith.server.domains.McpConfig;
import com.appsmith.server.domains.Organization;
import com.appsmith.server.domains.OrganizationConfiguration;
import com.appsmith.server.exceptions.AppsmithException;
import com.appsmith.server.helpers.FeatureFlagMigrationHelper;
import com.appsmith.server.helpers.UserUtils;
import com.appsmith.server.helpers.ce.bridge.Bridge;
import com.appsmith.server.repositories.CacheableRepositoryHelper;
import com.appsmith.server.repositories.OrganizationRepository;
import com.appsmith.server.repositories.UserRepository;
import com.appsmith.server.services.ConfigService;
import com.appsmith.server.services.FeatureFlagService;
import com.appsmith.server.services.OrganizationService;
import com.appsmith.server.solutions.EnvManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.ReactiveRedisTemplate;
import org.springframework.security.test.context.support.WithUserDetails;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.appsmith.external.enums.FeatureFlagEnum.ORGANIZATION_TEST_FEATURE;
import static com.appsmith.external.enums.FeatureFlagEnum.TEST_FEATURE_2;
import static com.appsmith.server.constants.MigrationStatus.COMPLETED;
import static com.appsmith.server.constants.MigrationStatus.IN_PROGRESS;
import static com.appsmith.server.exceptions.AppsmithErrorCode.FEATURE_FLAG_MIGRATION_FAILURE;
import static java.lang.Boolean.FALSE;
import static java.lang.Boolean.TRUE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

@SpringBootTest
class OrganizationServiceCETest {

    @Autowired
    OrganizationService organizationService;

    @MockitoBean
    EnvManager envManager;

    @Autowired
    UserRepository userRepository;

    @Autowired
    OrganizationRepository organizationRepository;

    @Autowired
    UserUtils userUtils;

    @MockitoSpyBean
    FeatureFlagService featureFlagService;

    @Autowired
    ReactiveRedisTemplate<String, Object> reactiveRedisTemplate;

    @MockitoSpyBean
    CacheManager cacheManager;

    @MockitoSpyBean
    CacheableRepositoryHelper cacheableRepositoryHelper;

    @MockitoBean
    FeatureFlagMigrationHelper featureFlagMigrationHelper;

    @Autowired
    ConfigService configService;

    @Autowired
    CommonConfig commonConfig;

    OrganizationConfiguration originalOrganizationConfiguration;

    String originalMcpInternalSecret;

    @BeforeEach
    public void setup() throws IOException {
        final Organization organization =
                organizationService.getCurrentUserOrganization().block();
        assert organization != null;
        originalOrganizationConfiguration = organization.getOrganizationConfiguration();

        organizationRepository
                .updateAndReturn(
                        organization.getId(),
                        Bridge.update().set(Organization.Fields.organizationConfiguration, null),
                        null)
                .block();

        configService.updateInstanceVariables(new HashMap<>()).block();
        // Make api_user super-user to test organization admin functionality
        // Todo change this to organization admin once we introduce multitenancy
        userRepository
                .findByEmail("api_user")
                .flatMap(user -> userUtils.makeInstanceAdministrator(List.of(user)))
                .block();
        originalMcpInternalSecret = commonConfig.getMcpInternalSecret();
        Mockito.when(envManager.persistMcpInternalSecret(anyString())).thenReturn(Mono.empty());
        Mockito.when(envManager.getOrCreateMcpInternalSecretOnFile()).thenReturn(Mono.just("secret-on-file"));
        doReturn(Mono.empty()).when(cacheManager).get(anyString(), anyString());
    }

    @AfterEach
    public void cleanup() {
        Organization updatedOrganization = new Organization();
        updatedOrganization.setOrganizationConfiguration(originalOrganizationConfiguration);
        organizationService
                .getCurrentUserOrganizationId()
                .flatMap(organizationId -> organizationService.update(organizationId, updatedOrganization))
                .doOnError(error -> {
                    System.err.println("Error during cleanup: " + error.getMessage());
                })
                .block();
        commonConfig.setMcpInternalSecret(originalMcpInternalSecret);
    }

    @Test
    @WithUserDetails("api_user")
    void setMapsKeyAndGetItBack() {
        final OrganizationConfiguration changes = new OrganizationConfiguration();
        changes.setGoogleMapsKey("test-key");

        final Mono<OrganizationConfiguration> resultMono = organizationService
                .updateOrganizationConfiguration(changes)
                .map(Organization::getOrganizationConfiguration);

        StepVerifier.create(resultMono)
                .assertNext(organizationConfiguration -> {
                    assertThat(organizationConfiguration.getGoogleMapsKey()).isEqualTo("test-key");
                })
                .verifyComplete();
    }

    @ParameterizedTest(name = "form signup disabled before: {0}")
    @ValueSource(booleans = {true, false})
    @WithUserDetails("api_user")
    void should_keepSsoSignupAsItWas_when_adminChangesOnlyFormSignup(boolean formSignupDisabled) {
        // Given: single sign-on signup was never set, so it follows form signup
        OrganizationConfiguration update = new OrganizationConfiguration();
        update.setIsSignupDisabled(!formSignupDisabled);

        // When: the settings from before the test are put back at the end, also after an error
        Mono<OrganizationConfiguration> stored = Mono.usingWhen(
                organizationService.getCurrentUserOrganization().map(this::copySignupSettings),
                before -> saveSignupSettings(formSignupDisabled, null)
                        .flatMap(organization -> organizationService
                                .updateOrganizationConfiguration(organization.getId(), update)
                                .then(organizationRepository.findById(organization.getId())))
                        .map(Organization::getOrganizationConfiguration),
                before -> saveSignupSettings(before.getIsSignupDisabled(), before.getIsSsoSignupDisabled()));

        // Then
        StepVerifier.create(stored)
                .assertNext(configuration -> {
                    assertThat(configuration.getIsSignupDisabled()).isEqualTo(!formSignupDisabled);
                    assertThat(configuration.getIsSsoSignupDisabled()).isEqualTo(formSignupDisabled);
                })
                .verifyComplete();
    }

    private OrganizationConfiguration copySignupSettings(Organization organization) {
        OrganizationConfiguration copy = new OrganizationConfiguration();
        copy.setIsSignupDisabled(organization.getOrganizationConfiguration().getIsSignupDisabled());
        copy.setIsSsoSignupDisabled(organization.getOrganizationConfiguration().getIsSsoSignupDisabled());
        return copy;
    }

    private Mono<Organization> saveSignupSettings(Boolean formSignupDisabled, Boolean ssoSignupDisabled) {
        return organizationService.getCurrentUserOrganization().flatMap(organization -> {
            organization.getOrganizationConfiguration().setIsSignupDisabled(formSignupDisabled);
            organization.getOrganizationConfiguration().setIsSsoSignupDisabled(ssoSignupDisabled);
            return organizationService.save(organization);
        });
    }

    @Test
    void setMapsKeyWithoutAuthentication() {
        final OrganizationConfiguration changes = new OrganizationConfiguration();
        changes.setGoogleMapsKey("test-key");

        final Mono<?> resultMono = organizationService.updateOrganizationConfiguration(changes);

        StepVerifier.create(resultMono)
                .expectErrorMatches(error -> {
                    assertThat(error.getMessage()).startsWith("Unable to find organization ");
                    return true;
                })
                .verify();
    }

    @Test
    @WithUserDetails("usertest@usertest.com")
    void setMapsKeyWithoutAuthorization() {
        final OrganizationConfiguration changes = new OrganizationConfiguration();
        changes.setGoogleMapsKey("test-key");

        final Mono<?> resultMono = organizationService.updateOrganizationConfiguration(changes);

        StepVerifier.create(resultMono)
                .expectErrorMatches(error -> {
                    assertThat(error.getMessage()).startsWith("Unable to find organization ");
                    return true;
                })
                .verify();
    }

    // TODO @Abhijeet: Fix the side-effect of having default fallback when form login is null and enable the test
    @Test
    @WithUserDetails("api_user")
    @Disabled
    void updateOrganizationConfiguration_updateFormLoginEnabled_success() {

        // Ensure that default value for form login is enabled
        Mono<Organization> organizationMono = organizationService.getOrganizationConfiguration();
        StepVerifier.create(organizationMono)
                .assertNext(organization -> {
                    assertThat(organization.getOrganizationConfiguration().getIsFormLoginEnabled())
                            .isTrue();
                })
                .verifyComplete();

        // Ensure that the form login is disabled after the update
        final OrganizationConfiguration changes = new OrganizationConfiguration();
        changes.setIsFormLoginEnabled(FALSE);
        Mono<OrganizationConfiguration> resultMono = organizationService
                .updateOrganizationConfiguration(changes)
                .then(organizationService.getOrganizationConfiguration())
                .map(Organization::getOrganizationConfiguration);

        StepVerifier.create(resultMono)
                .assertNext(organizationConfiguration -> {
                    assertThat(organizationConfiguration.getIsFormLoginEnabled())
                            .isFalse();
                })
                .verifyComplete();

        // Ensure that the form login is enabled after the update
        changes.setIsFormLoginEnabled(TRUE);
        resultMono = organizationService
                .updateOrganizationConfiguration(changes)
                .then(organizationService.getOrganizationConfiguration())
                .map(Organization::getOrganizationConfiguration);

        StepVerifier.create(resultMono)
                .assertNext(organizationConfiguration -> {
                    assertThat(organizationConfiguration.getIsFormLoginEnabled())
                            .isTrue();
                })
                .verifyComplete();
    }

    @Test
    @WithUserDetails("anonymousUser")
    void getOrganizationConfig_Valid_AnonymousUser() {
        StepVerifier.create(organizationService.getOrganizationConfiguration())
                .assertNext(organization -> {
                    assertThat(organization.getOrganizationConfiguration()).isNotNull();
                    assertThat(organization.getOrganizationConfiguration().getLicense())
                            .isNotNull();
                    assertThat(organization
                                    .getOrganizationConfiguration()
                                    .getLicense()
                                    .getPlan())
                            .isEqualTo(LicensePlan.FREE);
                })
                .verifyComplete();
    }

    @Test
    @WithUserDetails("anonymousUser")
    void getOrganizationConfig_AnonymousUser_DoesNotExposeInstanceMetadata() {
        // APP-14994: unauthenticated callers must not receive instanceId or adminEmailDomainHash
        StepVerifier.create(organizationService.getOrganizationConfiguration())
                .assertNext(organization -> {
                    assertThat(organization.getInstanceId())
                            .as("instanceId must not be exposed to anonymous users")
                            .isNull();
                    assertThat(organization.getAdminEmailDomainHash())
                            .as("adminEmailDomainHash must not be exposed to anonymous users")
                            .isNull();
                })
                .verifyComplete();
    }

    @Test
    @WithUserDetails("anonymousUser")
    void getOrganizationConfig_AnonymousUser_StripsInternalConfiguration() {
        // APP-15344: unauthenticated callers must not receive internal configuration fields
        StepVerifier.create(organizationService.getOrganizationConfiguration())
                .assertNext(organization -> {
                    OrganizationConfiguration config = organization.getOrganizationConfiguration();
                    assertThat(config)
                            .as("organizationConfiguration must be present")
                            .isNotNull();

                    // Fields that must be stripped for anonymous users.
                    // googleMapsKey is intentionally NOT stripped — public apps need it for
                    // the Map widget. Positive preservation is verified in
                    // should_preserveGoogleMapsKey_when_strippingForAnonymousUser.
                    assertThat(config.getIsStrongPasswordPolicyEnabled())
                            .as("isStrongPasswordPolicyEnabled must not be exposed")
                            .isNull();
                    assertThat(config.getIsAtomicPushAllowed())
                            .as("isAtomicPushAllowed must not be exposed")
                            .isNull();
                    assertThat(config.getFeaturesWithPendingMigration())
                            .as("featuresWithPendingMigration must not be exposed")
                            .isNull();
                    assertThat(config.getIsSignupDisabled())
                            .as("isSignupDisabled must not be exposed")
                            .isNull();
                    assertThat(config.getIsSsoSignupDisabled())
                            .as("isSsoSignupDisabled must not be exposed")
                            .isNull();
                    assertThat(config.getMcpConfig())
                            .as("mcpConfig must not be exposed")
                            .isNull();
                    assertThat(config.getEmailVerificationEnabled())
                            .as("emailVerificationEnabled must not be exposed")
                            .isNull();

                    // License should be minimal (plan=FREE only)
                    assertThat(config.getLicense())
                            .as("license must be present")
                            .isNotNull();
                    assertThat(config.getLicense().getPlan())
                            .as("license.plan should be FREE for anonymous users")
                            .isEqualTo(LicensePlan.FREE);

                    // Organization-level fields that must be stripped
                    assertThat(organization.getPricingPlan())
                            .as("pricingPlan must not be exposed")
                            .isNull();
                })
                .verifyComplete();
    }

    @Test
    void should_preserveGoogleMapsKey_when_strippingForAnonymousUser() {
        // Given
        OrganizationConfiguration config = new OrganizationConfiguration();
        config.setGoogleMapsKey("test-maps-key");
        config.setIsStrongPasswordPolicyEnabled(TRUE);

        // When
        config.stripFieldsForAnonymousUser();

        // Then
        assertThat(config.getGoogleMapsKey())
                .as("googleMapsKey must survive stripping — public Map widget needs it")
                .isEqualTo("test-maps-key");
        assertThat(config.getIsStrongPasswordPolicyEnabled())
                .as("isStrongPasswordPolicyEnabled must be stripped")
                .isNull();
    }

    @Test
    @WithUserDetails("anonymousUser")
    void getOrganizationConfig_AnonymousUser_PreservesLoginPageFields() {
        // APP-15344: login-page fields must still be present for anonymous users
        StepVerifier.create(organizationService.getOrganizationConfiguration())
                .assertNext(organization -> {
                    assertThat(organization.getId())
                            .as("id must be present for anonymous users")
                            .isNotNull();
                    assertThat(organization.getOrganizationConfiguration())
                            .as("organizationConfiguration must be present")
                            .isNotNull();

                    // License should still be present (minimal)
                    assertThat(organization.getOrganizationConfiguration().getLicense())
                            .as("license must be present (minimal)")
                            .isNotNull();
                    assertThat(organization
                                    .getOrganizationConfiguration()
                                    .getLicense()
                                    .getPlan())
                            .as("license plan must be FREE")
                            .isEqualTo(LicensePlan.FREE);
                })
                .verifyComplete();
    }

    @Test
    @WithUserDetails("api_user")
    void getOrganizationConfig_AuthenticatedUser_ExposesInstanceMetadata() {
        // APP-14994: authenticated users should still receive instanceId and adminEmailDomainHash
        StepVerifier.create(organizationService.getOrganizationConfiguration())
                .assertNext(organization -> {
                    assertThat(organization.getInstanceId())
                            .as("instanceId should be present for authenticated users")
                            .isNotNull();
                    assertThat(organization.getAdminEmailDomainHash())
                            .as("adminEmailDomainHash should be present for authenticated users")
                            .isNotNull();
                })
                .verifyComplete();
    }

    @Test
    @WithUserDetails("api_user")
    void getOrganizationConfig_AuthenticatedUser_ExposesFullConfiguration() {
        // APP-15344: authenticated users must still receive all configuration fields (no regression)
        final OrganizationConfiguration changes = new OrganizationConfiguration();
        changes.setGoogleMapsKey("test-maps-key");
        changes.setIsStrongPasswordPolicyEnabled(TRUE);
        changes.setIsAtomicPushAllowed(TRUE);

        StepVerifier.create(organizationService
                        .updateOrganizationConfiguration(changes)
                        .then(organizationService.getOrganizationConfiguration()))
                .assertNext(organization -> {
                    OrganizationConfiguration config = organization.getOrganizationConfiguration();
                    assertThat(config.getGoogleMapsKey())
                            .as("googleMapsKey must be visible to authenticated users")
                            .isEqualTo("test-maps-key");
                    assertThat(config.getIsStrongPasswordPolicyEnabled())
                            .as("isStrongPasswordPolicyEnabled must be visible to authenticated users")
                            .isTrue();
                    assertThat(config.getIsAtomicPushAllowed())
                            .as("isAtomicPushAllowed must be visible to authenticated users")
                            .isTrue();
                    assertThat(config.getLicense())
                            .as("license must be present for authenticated users")
                            .isNotNull();
                })
                .verifyComplete();
    }

    @Test
    @WithUserDetails("api_user")
    void setEmailVerificationEnabled_WithInvalidSMTPHost_ReturnsError() {
        final OrganizationConfiguration changes = new OrganizationConfiguration();
        changes.setEmailVerificationEnabled(TRUE);

        Map<String, String> envVars = new HashMap<>();
        // adding invalid mail host
        envVars.put("APPSMITH_MAIL_HOST", "");

        // mocking env vars file
        Mockito.when(envManager.getAllNonEmpty()).thenReturn(Mono.just(envVars));

        final Mono<OrganizationConfiguration> resultMono = organizationService
                .updateOrganizationConfiguration(changes)
                .then(organizationService.getOrganizationConfiguration())
                .map(Organization::getOrganizationConfiguration);

        StepVerifier.create(resultMono)
                .expectErrorMatches(error -> {
                    assertThat(error.getMessage()).startsWith("Your SMTP configuration is invalid");
                    return true;
                })
                .verify();
    }

    @Test
    @WithUserDetails("api_user")
    void setEmailVerificationEnabled_WithValidSMTPHost_Success() {
        final OrganizationConfiguration changes = new OrganizationConfiguration();
        changes.setEmailVerificationEnabled(TRUE);

        Map<String, String> envVars = new HashMap<>();
        // adding valid mail host
        envVars.put("APPSMITH_MAIL_HOST", "smtp.sendgrid.net");

        // mocking env vars file
        Mockito.when(envManager.getAllNonEmpty()).thenReturn(Mono.just(envVars));

        final Mono<OrganizationConfiguration> resultMono = organizationService
                .updateOrganizationConfiguration(changes)
                .then(organizationService.getOrganizationConfiguration())
                .map(Organization::getOrganizationConfiguration);

        StepVerifier.create(resultMono)
                .assertNext(organizationConfiguration -> {
                    assertThat(organizationConfiguration.getEmailVerificationEnabled())
                            .isTrue();
                })
                .verifyComplete();
    }

    @Test
    @WithUserDetails("api_user")
    void setEmailVerificationEnabledFalseAndGetItBack() {
        final OrganizationConfiguration changes = new OrganizationConfiguration();
        changes.setEmailVerificationEnabled(Boolean.FALSE);

        final Mono<OrganizationConfiguration> resultMono = organizationService
                .updateOrganizationConfiguration(changes)
                .then(organizationService.getOrganizationConfiguration())
                .map(Organization::getOrganizationConfiguration);

        StepVerifier.create(resultMono)
                .assertNext(organizationConfiguration -> {
                    assertThat(organizationConfiguration.getEmailVerificationEnabled())
                            .isFalse();
                })
                .verifyComplete();
    }

    @Test
    void checkAndExecuteMigrationsForOrganizationFeatureFlags_emptyMigrationMap_revertSameOrganization() {
        Mockito.when(featureFlagMigrationHelper.checkAndExecuteMigrationsForFeatureFlag(any(), any()))
                .thenReturn(Mono.just(TRUE));

        Organization organization = new Organization();
        organization.setId(UUID.randomUUID().toString());
        organization.setSlug(UUID.randomUUID().toString());
        OrganizationConfiguration config = new OrganizationConfiguration();
        config.setFeaturesWithPendingMigration(new HashMap<>());
        organization.setOrganizationConfiguration(config);
        final Mono<Organization> resultMono =
                organizationService.checkAndExecuteMigrationsForOrganizationFeatureFlags(organization);
        StepVerifier.create(resultMono)
                .assertNext(organization1 -> {
                    assertThat(organization1).isEqualTo(organization);
                    assertThat(organization1.getOrganizationConfiguration().getFeaturesWithPendingMigration())
                            .isEmpty();
                    assertThat(organization1.getOrganizationConfiguration().getMigrationStatus())
                            .isEqualTo(COMPLETED);
                })
                .verifyComplete();
    }

    @Test
    void checkAndExecuteMigrationsForOrganizationFeatureFlags_withPendingMigration_getUpdatedOrganization() {
        Mockito.when(featureFlagMigrationHelper.checkAndExecuteMigrationsForFeatureFlag(any(), any()))
                .thenReturn(Mono.just(TRUE));

        Organization organization = new Organization();
        organization.setId(UUID.randomUUID().toString());
        organization.setSlug(UUID.randomUUID().toString());
        OrganizationConfiguration config = new OrganizationConfiguration();
        Map<String, FeatureMigrationType> featureMigrationTypeMap = new HashMap<>();
        config.setFeaturesWithPendingMigration(featureMigrationTypeMap);
        featureMigrationTypeMap.put(ORGANIZATION_TEST_FEATURE.name(), FeatureMigrationType.ENABLE);
        featureMigrationTypeMap.put(TEST_FEATURE_2.name(), FeatureMigrationType.DISABLE);
        organization.setOrganizationConfiguration(config);
        final Mono<Organization> resultMono =
                organizationService.checkAndExecuteMigrationsForOrganizationFeatureFlags(organization);
        StepVerifier.create(resultMono)
                .assertNext(organization1 -> {
                    assertThat(organization1.getOrganizationConfiguration().getFeaturesWithPendingMigration())
                            .isEmpty();
                    assertThat(organization1.getOrganizationConfiguration().getMigrationStatus())
                            .isEqualTo(COMPLETED);
                })
                .verifyComplete();
    }

    @Test
    @WithUserDetails("api_user")
    void
            checkAndExecuteMigrationsForOrganizationFeatureFlags_withPendingMigration_exceptionWhileRunningMigration_getUpdatedOrganization() {
        Mockito.when(featureFlagMigrationHelper.checkAndExecuteMigrationsForFeatureFlag(any(), any()))
                .thenReturn(Mono.just(TRUE))
                .thenReturn(Mono.just(FALSE));

        Organization organization = new Organization();
        organization.setId(UUID.randomUUID().toString());
        organization.setSlug(UUID.randomUUID().toString());
        OrganizationConfiguration config = new OrganizationConfiguration();
        Map<String, FeatureMigrationType> featureMigrationTypeMap = new HashMap<>();
        config.setFeaturesWithPendingMigration(featureMigrationTypeMap);
        featureMigrationTypeMap.put(ORGANIZATION_TEST_FEATURE.name(), FeatureMigrationType.DISABLE);
        featureMigrationTypeMap.put(TEST_FEATURE_2.name(), FeatureMigrationType.ENABLE);
        organization.setOrganizationConfiguration(config);
        final Mono<Organization> resultMono =
                organizationService.checkAndExecuteMigrationsForOrganizationFeatureFlags(organization);

        // Verify that the feature flag migration failure is thrown
        StepVerifier.create(resultMono)
                .expectErrorSatisfies(throwable -> {
                    assertThat(throwable instanceof AppsmithException).isTrue();
                    assertThat(((AppsmithException) throwable).getAppErrorCode())
                            .isEqualTo(FEATURE_FLAG_MIGRATION_FAILURE.getCode());
                })
                .verify();

        // Verify that the organization is updated for the feature flag migration failure
        StepVerifier.create(organizationService.getByIdWithoutPermissionCheck(organization.getId()))
                .assertNext(organization1 -> {
                    assertThat(organization1.getOrganizationConfiguration().getFeaturesWithPendingMigration())
                            .hasSize(1);
                    assertThat(organization1.getOrganizationConfiguration().getMigrationStatus())
                            .isEqualTo(IN_PROGRESS);
                })
                .verifyComplete();
    }

    @Test
    @WithUserDetails("api_user")
    void updateOrganizationConfiguration_updateStrongPasswordPolicy_success() {

        // Ensure that the default organization does not have strong password policy setup
        Mono<Organization> organizationMono = organizationService.getCurrentUserOrganization();
        StepVerifier.create(organizationMono)
                .assertNext(organization -> {
                    assertThat(organization.getOrganizationConfiguration().getIsStrongPasswordPolicyEnabled())
                            .isNull();
                })
                .verifyComplete();

        // Ensure that the strong password policy is enabled after the update
        final OrganizationConfiguration changes = new OrganizationConfiguration();
        changes.setIsStrongPasswordPolicyEnabled(TRUE);
        Mono<OrganizationConfiguration> resultMono = organizationService
                .updateOrganizationConfiguration(changes)
                .then(organizationService.getOrganizationConfiguration())
                .map(Organization::getOrganizationConfiguration);

        StepVerifier.create(resultMono)
                .assertNext(organizationConfiguration -> {
                    assertThat(organizationConfiguration.getIsStrongPasswordPolicyEnabled())
                            .isTrue();
                })
                .verifyComplete();

        // Ensure that the strong password policy is disabled after the update
        changes.setIsStrongPasswordPolicyEnabled(FALSE);
        resultMono = organizationService
                .updateOrganizationConfiguration(changes)
                .then(organizationService.getOrganizationConfiguration())
                .map(Organization::getOrganizationConfiguration);

        StepVerifier.create(resultMono)
                .assertNext(organizationConfiguration -> {
                    assertThat(organizationConfiguration.getIsStrongPasswordPolicyEnabled())
                            .isFalse();
                })
                .verifyComplete();
    }

    @Test
    @WithUserDetails("api_user")
    void updateOrganizationConfiguration_enableMcp_setsInternalSecretWhenUnset() {
        commonConfig.setMcpInternalSecret("");
        McpConfig mcpConfig = new McpConfig();
        mcpConfig.setEnabled(TRUE);
        final OrganizationConfiguration changes = new OrganizationConfiguration();
        changes.setMcpConfig(mcpConfig);

        StepVerifier.create(organizationService
                        .updateOrganizationConfiguration(changes)
                        .map(Organization::getOrganizationConfiguration))
                .assertNext(organizationConfiguration -> {
                    assertThat(organizationConfiguration.getMcpConfig().getEnabled())
                            .isTrue();
                    // The backend takes the value that is on the env file.
                    assertThat(commonConfig.getMcpInternalSecret()).isEqualTo("secret-on-file");
                })
                .verifyComplete();

        verify(envManager).getOrCreateMcpInternalSecretOnFile();
    }

    @Test
    @WithUserDetails("api_user")
    void updateOrganizationConfiguration_enableMcp_keepsExistingInternalSecret() {
        commonConfig.setMcpInternalSecret("already-configured-secret");
        McpConfig mcpConfig = new McpConfig();
        mcpConfig.setEnabled(TRUE);
        final OrganizationConfiguration changes = new OrganizationConfiguration();
        changes.setMcpConfig(mcpConfig);

        StepVerifier.create(organizationService.updateOrganizationConfiguration(changes))
                .assertNext(organization -> {
                    assertThat(commonConfig.getMcpInternalSecret()).isEqualTo("already-configured-secret");
                })
                .verifyComplete();

        verify(envManager, never()).persistMcpInternalSecret(anyString());
        verify(envManager, never()).getOrCreateMcpInternalSecretOnFile();
    }

    @Test
    @WithUserDetails("api_user")
    void updateOrganizationConfiguration_disableMcp_unsetsInternalSecretOnSingleOrg() {
        commonConfig.setMcpInternalSecret("secret-to-clear");
        McpConfig mcpConfig = new McpConfig();
        mcpConfig.setEnabled(FALSE);
        final OrganizationConfiguration changes = new OrganizationConfiguration();
        changes.setMcpConfig(mcpConfig);

        StepVerifier.create(organizationService.updateOrganizationConfiguration(changes))
                .assertNext(organization -> {
                    assertThat(organization
                                    .getOrganizationConfiguration()
                                    .getMcpConfig()
                                    .getEnabled())
                            .isFalse();
                    assertThat(commonConfig.getMcpInternalSecret()).isEmpty();
                })
                .verifyComplete();

        verify(envManager).persistMcpInternalSecret("");
    }

    @Test
    @WithUserDetails("api_user")
    void updateOrganizationConfiguration_mcpUpdateWithoutExplicitEnabled_doesNotTouchInternalSecret() {
        commonConfig.setMcpInternalSecret("");
        McpConfig enable = new McpConfig();
        enable.setEnabled(TRUE);
        OrganizationConfiguration enableChanges = new OrganizationConfiguration();
        enableChanges.setMcpConfig(enable);

        organizationService.updateOrganizationConfiguration(enableChanges).block();
        String secretAfterEnable = commonConfig.getMcpInternalSecret();
        assertThat(secretAfterEnable).isNotBlank();
        clearInvocations(envManager);

        McpConfig unsetEnabled = new McpConfig();
        OrganizationConfiguration unsetChanges = new OrganizationConfiguration();
        unsetChanges.setMcpConfig(unsetEnabled);

        StepVerifier.create(organizationService.updateOrganizationConfiguration(unsetChanges))
                .assertNext(organization -> {
                    assertThat(organization
                                    .getOrganizationConfiguration()
                                    .getMcpConfig()
                                    .getEnabled())
                            .isTrue();
                    assertThat(commonConfig.getMcpInternalSecret()).isEqualTo(secretAfterEnable);
                })
                .verifyComplete();

        verify(envManager, never()).persistMcpInternalSecret(anyString());
        verify(envManager, never()).getOrCreateMcpInternalSecretOnFile();
    }

    /**
     * This test checks that the organization cache is created and data is fetched without any deserialization errors
     * This will ensure if any new nested user-defined classes are created in the organization object in the future, and
     * implements serializable is missed for that class, the deserialization will fail leads this test to fail.
     */
    @Test
    @WithUserDetails(value = "api_user")
    public void testDeserializationErrors() {
        String organizationId =
                organizationService.getCurrentUserOrganizationId().block();
        Mono<Void> evictCachedOrganization = cacheableRepositoryHelper.evictCachedOrganization(organizationId);
        Mono<Boolean> hasKeyMono = reactiveRedisTemplate.hasKey("organization:" + organizationId);
        Mono<Organization> organizationMono = organizationService.getCurrentUserOrganization();
        StepVerifier.create(evictCachedOrganization.then(organizationMono).then(hasKeyMono))
                .assertNext(Assertions::assertTrue)
                .verifyComplete();
    }
}
