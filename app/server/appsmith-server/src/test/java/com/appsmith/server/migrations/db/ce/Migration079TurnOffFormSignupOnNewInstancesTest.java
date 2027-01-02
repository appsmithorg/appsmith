package com.appsmith.server.migrations.db.ce;

import com.appsmith.server.configurations.CommonConfig;
import com.appsmith.server.domains.LoginSource;
import com.appsmith.server.domains.Organization;
import com.appsmith.server.domains.OrganizationConfiguration;
import com.appsmith.server.domains.User;
import com.appsmith.server.repositories.CacheableRepositoryHelper;
import com.mongodb.client.MongoClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.SimpleMongoClientDatabaseFactory;
import org.springframework.data.mongodb.core.query.Query;
import reactor.core.publisher.Mono;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Runs the migration against a database of its own. The shared test database always has users, so it can never stand for
 * a new instance.
 */
@SpringBootTest
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class Migration079TurnOffFormSignupOnNewInstancesTest {

    private static final String DATABASE = "signup_defaults_migration_test";

    @Autowired
    MongoClient mongoClient;

    @Autowired
    MongoTemplate sharedMongoTemplate;

    private MongoTemplate mongoTemplate;

    @Mock
    private CommonConfig commonConfig;

    @Mock
    private CacheableRepositoryHelper cacheableRepositoryHelper;

    @BeforeEach
    void createDatabase() {
        mongoTemplate = new MongoTemplate(
                new SimpleMongoClientDatabaseFactory(mongoClient, DATABASE), sharedMongoTemplate.getConverter());
        mongoTemplate.getDb().drop();
        when(cacheableRepositoryHelper.evictCachedOrganization(anyString())).thenReturn(Mono.empty());
        when(commonConfig.getIsCloudHosting()).thenReturn(false);
        when(commonConfig.getSignupDisabled()).thenReturn("");
    }

    @AfterEach
    void dropDatabase() {
        mongoTemplate.getDb().drop();
    }

    private static Boolean parse(String value) {
        return "unset".equals(value) ? null : Boolean.valueOf(value);
    }

    private Organization saveOrganization(Boolean formSignupDisabled) {
        OrganizationConfiguration configuration = new OrganizationConfiguration();
        configuration.setIsSignupDisabled(formSignupDisabled);
        Organization organization = new Organization();
        organization.setSlug("default");
        organization.setOrganizationConfiguration(configuration);
        return mongoTemplate.save(organization);
    }

    private void saveUser(Boolean isSystemGenerated, Boolean isEnabled) {
        User user = new User();
        user.setEmail("someone@example.com");
        user.setIsSystemGenerated(isSystemGenerated);
        user.setIsEnabled(isEnabled);
        mongoTemplate.save(user);
    }

    private void runMigration() {
        new Migration079TurnOffFormSignupOnNewInstances(mongoTemplate, commonConfig, cacheableRepositoryHelper)
                .turnOffFormSignup();
    }

    private OrganizationConfiguration storedConfiguration() {
        return mongoTemplate.findOne(new Query(), Organization.class).getOrganizationConfiguration();
    }

    private void assertSignupSettings(Boolean formSignupDisabled, Boolean ssoSignupDisabled) {
        OrganizationConfiguration configuration = storedConfiguration();
        assertThat(configuration.getIsSignupDisabled()).isEqualTo(formSignupDisabled);
        assertThat(configuration.getIsSsoSignupDisabled()).isEqualTo(ssoSignupDisabled);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(booleans = false)
    void should_turnOffFormSignupOnly_when_instanceHasOnlySystemUsers(Boolean storedFormSignupDisabled) {
        // Given
        Organization organization = saveOrganization(storedFormSignupDisabled);
        saveUser(true, true);

        // When
        runMigration();

        // Then
        assertSignupSettings(true, false);
        assertThat(storedConfiguration().refusesSignupFrom(LoginSource.FORM)).isTrue();
        assertThat(storedConfiguration().refusesSignupFrom(LoginSource.GOOGLE)).isFalse();
        verify(cacheableRepositoryHelper).evictCachedOrganization(organization.getId());
    }

    @ParameterizedTest(name = "stored form {0}, user system generated {1}, enabled {2}")
    @CsvSource({
        "false, unset, true",
        "false, false, true",
        "unset, unset, true",
        "true,  unset, true",
        // An invited account that nobody activated yet still means that the instance was set up.
        "false, unset, false",
    })
    void should_changeNothing_when_instanceHasAUser(
            String storedFormSignupDisabled, String isSystemGenerated, boolean isEnabled) {
        // Given
        saveOrganization(parse(storedFormSignupDisabled));
        saveUser(parse(isSystemGenerated), isEnabled);

        // When
        runMigration();

        // Then
        assertSignupSettings(parse(storedFormSignupDisabled), null);
        verify(cacheableRepositoryHelper, never()).evictCachedOrganization(anyString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"false", "true"})
    void should_keepTheOperatorsChoice_when_signupDisabledIsSetInTheEnvironment(String value) {
        // Given: Migration072 stored the value of the environment variable.
        when(commonConfig.getSignupDisabled()).thenReturn(value);
        saveOrganization(Boolean.valueOf(value));

        // When
        runMigration();

        // Then
        assertSignupSettings(Boolean.valueOf(value), null);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "yes", "1", " true"})
    void should_turnOffFormSignup_when_signupDisabledIsNotTrueOrFalse(String value) {
        // Given
        when(commonConfig.getSignupDisabled()).thenReturn(value);
        saveOrganization(false);

        // When
        runMigration();

        // Then
        assertSignupSettings(true, false);
    }

    @Test
    void should_evictTheOrganization_when_migrationRunsAgainAfterAFailedEviction() {
        // Given
        Organization organization = saveOrganization(false);
        when(cacheableRepositoryHelper.evictCachedOrganization(organization.getId()))
                .thenReturn(Mono.error(new IllegalStateException("Redis is down")))
                .thenReturn(Mono.empty());
        assertThatThrownBy(this::runMigration)
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Redis is down");

        // When
        runMigration();

        // Then
        assertSignupSettings(true, false);
        verify(cacheableRepositoryHelper, times(2)).evictCachedOrganization(organization.getId());
    }

    @Test
    void should_keepSignupOffForEverySource_when_signupIsAlreadyOff() {
        // Given
        saveOrganization(true);

        // When
        runMigration();

        // Then
        assertSignupSettings(true, null);
        assertThat(storedConfiguration().refusesSignupFrom(LoginSource.GOOGLE)).isTrue();
    }

    @Test
    void should_changeNothing_when_instanceIsAppsmithCloud() {
        // Given
        when(commonConfig.getIsCloudHosting()).thenReturn(true);
        saveOrganization(false);

        // When
        runMigration();

        // Then
        assertSignupSettings(false, null);
    }
}
