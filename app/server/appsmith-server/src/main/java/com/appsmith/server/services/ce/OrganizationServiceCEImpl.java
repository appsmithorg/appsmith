package com.appsmith.server.services.ce;

import com.appsmith.external.enums.FeatureFlagEnum;
import com.appsmith.external.helpers.AppsmithBeanUtils;
import com.appsmith.server.acl.AclPermission;
import com.appsmith.server.configurations.CommonConfig;
import com.appsmith.server.constants.FeatureMigrationType;
import com.appsmith.server.constants.FieldName;
import com.appsmith.server.constants.MigrationStatus;
import com.appsmith.server.constants.ce.FieldNameCE;
import com.appsmith.server.domains.AIAssistantConfig;
import com.appsmith.server.domains.McpConfig;
import com.appsmith.server.domains.Organization;
import com.appsmith.server.domains.OrganizationConfiguration;
import com.appsmith.server.domains.User;
import com.appsmith.server.exceptions.AppsmithError;
import com.appsmith.server.exceptions.AppsmithException;
import com.appsmith.server.helpers.CollectionUtils;
import com.appsmith.server.helpers.FeatureFlagMigrationHelper;
import com.appsmith.server.helpers.McpTokenUtils;
import com.appsmith.server.helpers.UserOrganizationHelper;
import com.appsmith.server.helpers.ce.AIConfigSecretsCE;
import com.appsmith.server.helpers.ce.McpOrganizationConfigurationHelper;
import com.appsmith.server.instanceconfigs.helpers.InstanceVariablesHelper;
import com.appsmith.server.repositories.CacheableRepositoryHelper;
import com.appsmith.server.repositories.OrganizationRepository;
import com.appsmith.server.services.AnalyticsService;
import com.appsmith.server.services.BaseService;
import com.appsmith.server.services.ConfigService;
import com.appsmith.server.solutions.EnvManager;
import io.micrometer.observation.ObservationRegistry;
import jakarta.validation.Validator;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Lazy;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.util.StringUtils;
import reactor.core.observability.micrometer.Micrometer;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.appsmith.external.constants.spans.OrganizationSpan.FETCH_DEFAULT_ORGANIZATION_SPAN;
import static com.appsmith.external.constants.spans.OrganizationSpan.FETCH_ORGANIZATION_CACHE_POST_DESERIALIZATION_ERROR_SPAN;
import static com.appsmith.server.acl.AclPermission.MANAGE_ORGANIZATION;
import static java.lang.Boolean.TRUE;

@Slf4j
public class OrganizationServiceCEImpl extends BaseService<OrganizationRepository, Organization, String>
        implements OrganizationServiceCE {

    private final ConfigService configService;

    private final EnvManager envManager;

    private final FeatureFlagMigrationHelper featureFlagMigrationHelper;

    private final CacheableRepositoryHelper cacheableRepositoryHelper;

    private final CommonConfig commonConfig;
    private final ObservationRegistry observationRegistry;

    private final UserOrganizationHelper userOrganizationHelper;

    private final InstanceVariablesHelper instanceVariablesHelper;

    public OrganizationServiceCEImpl(
            Validator validator,
            OrganizationRepository repository,
            AnalyticsService analyticsService,
            ConfigService configService,
            @Lazy EnvManager envManager,
            FeatureFlagMigrationHelper featureFlagMigrationHelper,
            CacheableRepositoryHelper cacheableRepositoryHelper,
            CommonConfig commonConfig,
            ObservationRegistry observationRegistry,
            UserOrganizationHelper userOrganizationHelper,
            InstanceVariablesHelper instanceVariablesHelper) {
        super(validator, repository, analyticsService);
        this.configService = configService;
        this.envManager = envManager;
        this.featureFlagMigrationHelper = featureFlagMigrationHelper;
        this.cacheableRepositoryHelper = cacheableRepositoryHelper;
        this.commonConfig = commonConfig;
        this.observationRegistry = observationRegistry;
        this.userOrganizationHelper = userOrganizationHelper;
        this.instanceVariablesHelper = instanceVariablesHelper;
    }

    @Override
    public Mono<String> getCurrentUserOrganizationId() {
        return userOrganizationHelper.getCurrentUserOrganizationId();
    }

    @Override
    public Mono<Organization> updateOrganizationConfiguration(
            String organizationId, OrganizationConfiguration organizationConfiguration) {
        Mono<Void> evictOrganizationCache = cacheableRepositoryHelper.evictCachedOrganization(organizationId);
        return repository
                .findById(organizationId, MANAGE_ORGANIZATION)
                .switchIfEmpty(Mono.error(new AppsmithException(
                        AppsmithError.ACL_NO_RESOURCE_FOUND, FieldName.ORGANIZATION, organizationId)))
                .flatMap(organization -> {
                    OrganizationConfiguration oldOrganizationConfiguration =
                            organization.getOrganizationConfiguration();
                    if (oldOrganizationConfiguration == null) {
                        oldOrganizationConfiguration = new OrganizationConfiguration();
                    }
                    Mono<Map<String, String>> envMono = Mono.empty();
                    // instance admin is setting the email verification to true but the SMTP settings are not configured
                    if (Boolean.TRUE.equals(organizationConfiguration.getEmailVerificationEnabled())) {
                        envMono = envManager.getAllNonEmpty().flatMap(properties -> {
                            String mailHost = properties.get("APPSMITH_MAIL_HOST");
                            if (mailHost == null || mailHost == "") {
                                return Mono.error(new AppsmithException(AppsmithError.INVALID_SMTP_CONFIGURATION));
                            }
                            return Mono.empty();
                        });
                    }

                    OrganizationConfiguration snapshotOldConfig = oldOrganizationConfiguration;
                    Mono<Boolean> isMultiOrgMono =
                            organizationConfiguration.getMcpConfig() == null ? Mono.just(false) : isMultiOrgInstance();
                    return envMono.then(isMultiOrgMono)
                            .flatMap(isMultiOrg -> Mono.zip(
                                    Mono.just(snapshotOldConfig), Mono.just(organization), Mono.just(isMultiOrg)));
                })
                .flatMap(tuple3 -> {
                    Organization organization = tuple3.getT2();
                    OrganizationConfiguration oldConfig = tuple3.getT1();
                    boolean isMultiOrg = tuple3.getT3();
                    List<Mono<Boolean>> sideEffectsMonos =
                            calculateOrganizationConfigurationUpdateSideEffects(oldConfig, organizationConfiguration);

                    Mono<List<Boolean>> allSideEffectsMono =
                            Flux.fromIterable(sideEffectsMonos).flatMap(x -> x).collectList();
                    // This endpoint binds the whole OrganizationConfiguration, and @JsonView does not filter a
                    // request body unless a view is active — so the AI provider credentials (Views.Internal) also
                    // deserialize here and would be persisted in cleartext by the sparse update below, bypassing the
                    // encryption that /ai-config applies. Normalise them so encryption holds no matter which endpoint
                    // wrote the value; already-encrypted values are left untouched.
                    AIConfigSecretsCE.encryptCredentialsInPlace(organizationConfiguration.getAiAssistantConfig());
                    // A provider URL arriving here would otherwise move underneath a stored key that
                    // stays put, which is the same credential redirection /ai-config already refuses.
                    // Snapshot before the merge, since it rewrites oldConfig in place.
                    AIAssistantConfig previousAiCredentials =
                            AIConfigSecretsCE.snapshotCredentials(oldConfig.getAiAssistantConfig());
                    mergeOrganizationConfiguration(organizationConfiguration, oldConfig);
                    AIConfigSecretsCE.unbindCredentialsWithChangedDestination(
                            previousAiCredentials, oldConfig.getAiAssistantConfig());
                    organization.setOrganizationConfiguration(oldConfig);
                    Mono<Organization> updatedOrganizationMono = repository
                            .updateById(organizationId, organization, MANAGE_ORGANIZATION)
                            .cache();

                    Mono<Void> mcpSecretMono =
                            syncMcpInternalSecret(isMultiOrg, organizationConfiguration.getMcpConfig());

                    // Firstly updating the Organization object in the database and then evicting the cache.
                    // returning the updatedOrganization, notice the updatedOrganizationMono is cached using .cache()
                    // hence it will not be evaluated again
                    return updatedOrganizationMono
                            .then(instanceVariablesHelper.updateInstanceVariables(organizationConfiguration))
                            .then(Mono.defer(() -> evictOrganizationCache))
                            .then(Mono.defer(() -> allSideEffectsMono))
                            .then(mcpSecretMono)
                            .then(updatedOrganizationMono);
                });
    }

    /**
     * Merges an incoming configuration update into the stored configuration. It changes {@code existing} in place.
     * The CE version copies every non-null property and recurses into nested objects, so a nested object is merged
     * field by field. EE overrides this method to replace some nested objects as a whole.
     *
     * <p>An unset {@code isSsoSignupDisabled} follows {@code isSignupDisabled}. When an update changes form signup and
     * neither side has a single sign-on value, the value in effect is stored first, so single sign-on signup stays as
     * it was. The settings page sends only changed values.
     *
     * @param incoming the partial configuration sent by the client
     * @param existing the stored configuration that receives the update
     */
    protected void mergeOrganizationConfiguration(
            OrganizationConfiguration incoming, OrganizationConfiguration existing) {
        boolean formSignupChanged = incoming.getIsSignupDisabled() != null
                && !incoming.getIsSignupDisabled().equals(TRUE.equals(existing.getIsSignupDisabled()));
        if (formSignupChanged
                && incoming.getIsSsoSignupDisabled() == null
                && existing.getIsSsoSignupDisabled() == null) {
            existing.setIsSsoSignupDisabled(existing.refusesSsoSignup());
        }
        AppsmithBeanUtils.copyNestedNonNullProperties(incoming, existing);
    }

    protected List<Mono<Boolean>> calculateOrganizationConfigurationUpdateSideEffects(
            OrganizationConfiguration oldConfig, OrganizationConfiguration organizationConfiguration) {
        return new ArrayList<>();
    }

    /**
     * CE and single-org EE manage {@code APPSMITH_MCP_INTERNAL_SECRET} with the MCP toggle. Multi-org EE leaves the
     * instance secret alone when one organization disables MCP.
     */
    protected Mono<Boolean> isMultiOrgInstance() {
        return Mono.just(false);
    }

    /**
     * Manages {@code APPSMITH_MCP_INTERNAL_SECRET} only on an explicit {@code mcpConfig.enabled} toggle. The value is
     * always generated by {@link McpTokenUtils}; the client never supplies it.
     */
    private Mono<Void> syncMcpInternalSecret(boolean isMultiOrg, McpConfig incoming) {
        if (incoming == null) {
            return Mono.empty();
        }
        if (!isMultiOrg) {
            if (McpOrganizationConfigurationHelper.isExplicitEnable(incoming)) {
                return addMcpInternalSecretIfUnset();
            }
            if (McpOrganizationConfigurationHelper.isExplicitDisable(incoming)) {
                return removeMcpInternalSecretIfSet();
            }
            return Mono.empty();
        }
        if (McpOrganizationConfigurationHelper.isExplicitEnable(incoming)) {
            return addMcpInternalSecretIfUnset();
        }
        return Mono.empty();
    }

    /**
     * Uses the same locked get-or-create as the startup repair, so a pod that starts at the same time ends up with the
     * same secret. The backend takes only the value on the env file. If the write fails, both processes stay without a
     * secret instead of holding different values. Turning MCP off clears the file, so turning it on again creates a
     * new secret.
     */
    private Mono<Void> addMcpInternalSecretIfUnset() {
        if (StringUtils.hasText(commonConfig.getMcpInternalSecret())) {
            return Mono.empty();
        }
        return Mono.defer(envManager::getOrCreateMcpInternalSecretOnFile)
                .doOnNext(secret -> {
                    if (StringUtils.hasText(secret)) {
                        commonConfig.setMcpInternalSecret(secret);
                    } else {
                        log.error("Turned MCP on, but could not write APPSMITH_MCP_INTERNAL_SECRET to the env file."
                                + " Every MCP call is refused. Make the env file writable, then turn MCP off and on.");
                    }
                })
                .then();
    }

    private Mono<Void> removeMcpInternalSecretIfSet() {
        if (!StringUtils.hasText(commonConfig.getMcpInternalSecret())) {
            return Mono.empty();
        }
        commonConfig.setMcpInternalSecret("");
        return envManager.persistMcpInternalSecret("");
    }

    /**
     * Repairs an instance where MCP is on but {@code APPSMITH_MCP_INTERNAL_SECRET} is empty. This happens when MCP was
     * turned on before the secret existed, or when writing the secret to the env file failed. Without the secret the
     * backend refuses every mcp_ bearer.
     *
     * <ul>
     *   <li>MCP off in every organization: does nothing. Turning MCP off still clears the secret.
     *   <li>No env file: logs an error. A secret held only in memory would differ from the MCP process.
     *   <li>Otherwise: {@link com.appsmith.server.solutions.ce.EnvManagerCE#getOrCreateMcpInternalSecretOnFile()}
     *       returns the secret on the env file, writing one first if there is none. It does this under a lock, so
     *       pods that share the file get the same secret. The backend uses only that value, so a failed write leaves
     *       both processes without a secret instead of holding different values.
     * </ul>
     *
     * After the repair, only the mcp supervisor program restarts, because it read the env file before the secret
     * existed.
     */
    @Override
    public Mono<Void> repairMcpInternalSecretOnStartup() {
        if (StringUtils.hasText(commonConfig.getMcpInternalSecret())) {
            return Mono.empty();
        }
        return retrieveAll()
                .any(OrganizationServiceCEImpl::isMcpEnabled)
                .flatMap(mcpEnabled -> mcpEnabled ? repairMissingMcpInternalSecret() : Mono.<Void>empty())
                .onErrorResume(error -> {
                    log.error("Could not repair the empty APPSMITH_MCP_INTERNAL_SECRET at startup", error);
                    return Mono.empty();
                });
    }

    private static boolean isMcpEnabled(Organization organization) {
        OrganizationConfiguration configuration = organization.getOrganizationConfiguration();
        return configuration != null
                && configuration.getMcpConfig() != null
                && TRUE.equals(configuration.getMcpConfig().getEnabled());
    }

    private Mono<Void> repairMissingMcpInternalSecret() {
        if (!StringUtils.hasText(commonConfig.getEnvFilePath())) {
            log.error("MCP is on but APPSMITH_MCP_INTERNAL_SECRET is empty, and there is no env file to write a new one"
                    + " to. Every MCP call is refused. Set APPSMITH_MCP_INTERNAL_SECRET to one random value for both"
                    + " the backend and the MCP process, then restart.");
            return Mono.empty();
        }
        return Mono.defer(envManager::getOrCreateMcpInternalSecretOnFile).flatMap(secret -> {
            if (!StringUtils.hasText(secret)) {
                log.error("MCP is on but APPSMITH_MCP_INTERNAL_SECRET is empty, and writing a new one to the env"
                        + " file failed. Every MCP call is refused. Make the env file writable, then restart the"
                        + " container. Startup tries again.");
                return Mono.empty();
            }
            commonConfig.setMcpInternalSecret(secret);
            log.warn("MCP is on but APPSMITH_MCP_INTERNAL_SECRET was empty. Loaded the secret from the env file,"
                    + " creating it if needed, and restarting the MCP process so it loads the same value.");
            return envManager.restartMcpWithoutAclCheck();
        });
    }

    @Override
    public Mono<Organization> findById(String organizationId, AclPermission permission) {
        return repository
                .findById(organizationId, permission)
                .switchIfEmpty(Mono.error(new AppsmithException(
                        AppsmithError.NO_RESOURCE_FOUND, FieldNameCE.ORGANIZATION_ID, organizationId)));
    }

    @Override
    public Mono<Organization> getOrganizationConfiguration(Mono<Organization> dbOrganizationMono) {
        String adminEmailDomainHash = commonConfig.getAdminEmailDomainHash();

        // Determine if the current principal is an anonymous (unauthenticated) user so we can
        // suppress instance-identifying metadata in the public response.
        Mono<Boolean> isAnonymousMono = ReactiveSecurityContextHolder.getContext()
                .flatMap(ctx -> Mono.justOrEmpty(ctx.getAuthentication()))
                .filter(authentication -> authentication.getPrincipal() instanceof User)
                .map(authentication -> ((User) authentication.getPrincipal()).isAnonymous())
                .defaultIfEmpty(true);

        Mono<Organization> clientOrganizationMono = Mono.zip(isAnonymousMono, configService.getInstanceId())
                .flatMap(tuple -> {
                    boolean isAnonymous = tuple.getT1();
                    String instanceId = tuple.getT2();
                    final Organization organization = new Organization();

                    // Only expose instance-identifying metadata to authenticated users
                    if (!isAnonymous) {
                        organization.setInstanceId(instanceId);
                        organization.setAdminEmailDomainHash(adminEmailDomainHash);
                    }

                    final OrganizationConfiguration config = new OrganizationConfiguration();
                    organization.setOrganizationConfiguration(config);

                    if (StringUtils.hasText(System.getenv("APPSMITH_OAUTH2_GOOGLE_CLIENT_ID"))) {
                        config.addThirdPartyAuth("google");
                    }

                    if (StringUtils.hasText(System.getenv("APPSMITH_OAUTH2_GITHUB_CLIENT_ID"))) {
                        config.addThirdPartyAuth("github");
                    }

                    return configService
                            .getInstanceVariables()
                            .map(instanceVariables -> instanceVariablesHelper.populateOrgConfigWithInstanceVariables(
                                    instanceVariables, config))
                            .map(organizationConfiguration -> {
                                organization.setOrganizationConfiguration(organizationConfiguration);
                                return organization;
                            });
                });

        return Mono.zip(dbOrganizationMono, clientOrganizationMono).flatMap(tuple -> {
            Organization dbOrganization = tuple.getT1();
            Organization clientOrganization = tuple.getT2();
            return getClientPertinentOrganization(dbOrganization, clientOrganization);
        });
    }

    /*
     * For now, returning just the instance-id, with an empty organizationConfiguration object in this class. Will enhance
     * this function once we start saving other pertinent environment variables in the organization collection.
     */
    @Override
    public Mono<Organization> getOrganizationConfiguration() {
        Mono<Organization> dbOrganizationMono = getCurrentUserOrganization();
        return getOrganizationConfiguration(dbOrganizationMono).flatMap(this::suppressFieldsForAnonymousUser);
    }

    /**
     * Checks if the current user is anonymous and, if so, strips fields from the Organization
     * response that are not required for the login/signup page. This prevents information
     * disclosure of internal configuration to unauthenticated users (APP-15344).
     */
    protected Mono<Organization> suppressFieldsForAnonymousUser(Organization organization) {
        return ReactiveSecurityContextHolder.getContext()
                .flatMap(ctx -> Mono.justOrEmpty(ctx.getAuthentication()))
                .filter(authentication -> authentication.getPrincipal() instanceof User)
                .map(authentication -> ((User) authentication.getPrincipal()).isAnonymous())
                .defaultIfEmpty(true)
                .map(isAnonymous -> {
                    if (isAnonymous) {
                        stripOrganizationFieldsForAnonymousUser(organization);
                    }
                    return organization;
                });
    }

    /**
     * Strips Organization-level and configuration fields not needed by anonymous users.
     * EE overrides this to strip additional EE-specific fields.
     */
    protected void stripOrganizationFieldsForAnonymousUser(Organization organization) {
        if (organization.getOrganizationConfiguration() != null) {
            organization.getOrganizationConfiguration().stripFieldsForAnonymousUser();
        }
        organization.setPricingPlan(null);
    }

    @Override
    public Mono<Organization> getCurrentUserOrganization() {
        Mono<String> organizationIdMono = getCurrentUserOrganizationId().cache();
        // Fetching Organization from redis cache
        return organizationIdMono
                .flatMap(organizationId -> cacheableRepositoryHelper.getOrganizationById(organizationId))
                .name(FETCH_DEFAULT_ORGANIZATION_SPAN)
                .tap(Micrometer.observation(observationRegistry))
                .flatMap(organization -> {
                    log.info(
                            "Organization fetched from cache — id: {}, policiesCount: {}, policiesNull: {}, policyMapNull: {}, policyMapSize: {}",
                            organization.getId(),
                            organization.getPolicies() != null
                                    ? organization.getPolicies().size()
                                    : "null",
                            organization.getPolicies() == null,
                            organization.getPolicyMap() == null,
                            organization.getPolicyMap() != null
                                    ? organization.getPolicyMap().size()
                                    : "null");
                    if (organization.getPolicies() != null) {
                        organization
                                .getPolicies()
                                .forEach(policy -> log.info(
                                        "Policy — permission: {}, permissionGroups: {}",
                                        policy.getPermission(),
                                        policy.getPermissionGroups()));
                    }
                    return repository
                            .setUserPermissionsInObject(organization)
                            .doOnNext(org -> log.info(
                                    "After -> setUserPermissionsInObject — userPermissions: {}, permissionsCount: {}",
                                    org.getUserPermissions(),
                                    org.getUserPermissions() != null
                                            ? org.getUserPermissions().size()
                                            : "null"))
                            .switchIfEmpty(Mono.defer(() -> {
                                log.warn(
                                        "setUserPermissionsInObject returned empty Mono for org: {}",
                                        organization.getId());
                                return Mono.just(organization);
                            }));
                })
                .onErrorResume(e -> {
                    log.error("Error fetching default organization from redis : {}", e.getMessage());
                    // If there is an error fetching the organization from the cache, then evict the cache and fetching
                    // from the db. This handles the case for deserialization errors. This prevents the entire instance
                    // to go down if organization cache is corrupted.
                    // More info - https://github.com/appsmithorg/appsmith/issues/33504
                    Mono<Void> evictOrganizationCache = organizationIdMono.flatMap(organizationId -> {
                        log.info("Evicting the organization {} from cache.", organizationId);
                        return cacheableRepositoryHelper.evictCachedOrganization(organizationId);
                    });
                    Mono<Organization> populateOrganizationCache = organizationIdMono.flatMap(organizationId -> {
                        log.info("Fetching the organization {} from the database.", organizationId);
                        return cacheableRepositoryHelper.getOrganizationById(organizationId);
                    });
                    return evictOrganizationCache
                            // Adding a cold publisher to make sure the cache is evicted before fetching the
                            // organization from the db
                            .then(Mono.defer(() -> populateOrganizationCache))
                            .name(FETCH_ORGANIZATION_CACHE_POST_DESERIALIZATION_ERROR_SPAN)
                            .tap(Micrometer.observation(observationRegistry))
                            .flatMap(organization -> repository
                                    .setUserPermissionsInObject(organization)
                                    .switchIfEmpty(Mono.just(organization)));
                });
    }

    @Override
    public Mono<Organization> updateOrganizationConfiguration(OrganizationConfiguration organizationConfiguration) {
        return getCurrentUserOrganizationId()
                .flatMap(organizationId -> updateOrganizationConfiguration(organizationId, organizationConfiguration))
                .flatMap(updatedOrganization -> getOrganizationConfiguration());
    }

    /**
     * To get the Organization with values that are pertinent to the client
     * @param dbOrganization Original organization from the database
     * @param clientOrganization Organization object that is sent to the client, can be null
     * @return Mono<Organization>
     */
    protected Mono<Organization> getClientPertinentOrganization(
            Organization dbOrganization, Organization clientOrganization) {
        if (clientOrganization == null) {
            clientOrganization = new Organization();
            clientOrganization.setOrganizationConfiguration(new OrganizationConfiguration());
        }

        final OrganizationConfiguration organizationConfiguration = clientOrganization.getOrganizationConfiguration();

        // Only copy the values that are pertinent to the client
        organizationConfiguration.copyNonSensitiveValues(dbOrganization.getOrganizationConfiguration());
        clientOrganization.setId(dbOrganization.getId());
        clientOrganization.setUserPermissions(dbOrganization.getUserPermissions());

        return Mono.just(clientOrganization);
    }

    // This function is used to save the organization object in the database and evict the cache
    @Override
    public Mono<Organization> save(Organization organization) {
        String orgId = organization.getId();
        Mono<Void> evictCachedOrganization =
                StringUtils.hasText(orgId) ? cacheableRepositoryHelper.evictCachedOrganization(orgId) : Mono.empty();
        Mono<Organization> savedOrganizationMono = repository.save(organization).cache();
        return savedOrganizationMono
                .then(Mono.defer(() -> evictCachedOrganization))
                .then(savedOrganizationMono);
    }

    /**
     * This function checks if there are any pending migrations for feature flags and execute them.
     * @param organization    organization for which the migrations need to be executed
     * @return          organization with migrations executed
     */
    @Override
    public Mono<Organization> checkAndExecuteMigrationsForOrganizationFeatureFlags(Organization organization) {
        if (!isMigrationRequired(organization)) {
            return Mono.just(organization);
        }
        Map<String, FeatureMigrationType> featureMigrationTypeMap =
                organization.getOrganizationConfiguration().getFeaturesWithPendingMigration();

        final String featureFlagKey =
                featureMigrationTypeMap.keySet().stream().findFirst().orElse(null);

        FeatureFlagEnum featureFlagEnum = null;
        if (featureFlagKey != null) {
            try {
                featureFlagEnum = FeatureFlagEnum.valueOf(featureFlagKey);
            } catch (IllegalArgumentException e) {
                log.warn("Unknown feature flag: {}", featureFlagKey);
            }
        }

        final FeatureFlagEnum finalFeatureFlagEnum = featureFlagEnum;
        return featureFlagMigrationHelper
                .checkAndExecuteMigrationsForFeatureFlag(organization, finalFeatureFlagEnum)
                .flatMap(isSuccessful -> {
                    if (TRUE.equals(isSuccessful)) {
                        featureMigrationTypeMap.remove(featureFlagKey);
                        if (CollectionUtils.isNullOrEmpty(featureMigrationTypeMap)) {
                            organization.getOrganizationConfiguration().setMigrationStatus(MigrationStatus.COMPLETED);
                        } else {
                            organization.getOrganizationConfiguration().setMigrationStatus(MigrationStatus.IN_PROGRESS);
                        }
                        return this.save(organization)
                                // Fetch the organization again from DB to make sure the downstream chain is consuming
                                // the latest DB object and not the modified one because of the client pertinent changes
                                .then(repository.findById(organization.getId()))
                                .flatMap(this::checkAndExecuteMigrationsForOrganizationFeatureFlags);
                    }
                    return Mono.error(
                            new AppsmithException(AppsmithError.FeatureFlagMigrationFailure, finalFeatureFlagEnum, ""));
                });
    }

    @Override
    public Mono<Organization> retrieveById(String id) {
        if (!StringUtils.hasLength(id)) {
            return Mono.error(new AppsmithException(AppsmithError.INVALID_PARAMETER, FieldName.ID));
        }
        return repository.findById(id);
    }

    /**
     * This function updates the organization object in the database and evicts the cache
     * @param organizationId
     * @param organization
     * @return
     */
    @Override
    public Mono<Organization> update(String organizationId, Organization organization) {
        Mono<Void> evictCachedOrganization = cacheableRepositoryHelper.evictCachedOrganization(organizationId);
        Mono<Organization> updatedOrganizationMono =
                super.update(organizationId, organization).cache();
        return updatedOrganizationMono
                .then(Mono.defer(() -> evictCachedOrganization))
                .then(updatedOrganizationMono);
    }

    private boolean isMigrationRequired(Organization organization) {
        return organization.getOrganizationConfiguration() != null
                && (!CollectionUtils.isNullOrEmpty(
                                organization.getOrganizationConfiguration().getFeaturesWithPendingMigration())
                        || (CollectionUtils.isNullOrEmpty(organization
                                        .getOrganizationConfiguration()
                                        .getFeaturesWithPendingMigration())
                                && !MigrationStatus.COMPLETED.equals(organization
                                        .getOrganizationConfiguration()
                                        .getMigrationStatus())));
    }

    @Override
    public Flux<Organization> retrieveAll() {
        return repository.retrieveAll();
    }
}
