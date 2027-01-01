package com.appsmith.server.migrations.db.ce;

import com.appsmith.server.configurations.CommonConfig;
import com.appsmith.server.domains.Organization;
import com.appsmith.server.domains.OrganizationConfiguration;
import com.appsmith.server.domains.User;
import com.appsmith.server.repositories.CacheableRepositoryHelper;
import io.mongock.api.annotations.ChangeUnit;
import io.mongock.api.annotations.Execution;
import io.mongock.api.annotations.RollbackExecution;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;

import static com.appsmith.external.helpers.StringUtils.dotted;

/**
 * A new instance starts with form signup off and single sign-on signup on. The first admin creates their account on the
 * setup page, which works while signup is off.
 *
 * <p>Changes nothing when:
 *
 * <ul>
 *   <li>the instance has a user. An existing instance keeps its settings when it upgrades;</li>
 *   <li>the operator set {@code APPSMITH_SIGNUP_DISABLED} to {@code true} or {@code false}.
 *       {@link Migration072MoveSignupDisabledToOrganizationConfiguration} stored that value;</li>
 *   <li>signup is already off. The setting then keeps covering single sign-on too;</li>
 *   <li>the instance is Appsmith Cloud.</li>
 * </ul>
 *
 * <p>The stored value alone cannot tell a new instance from an existing one, because Migration072 stores {@code false}
 * on both. This runs before {@code Migration10000_UpdateSuperUser}, which adds accounts for {@code APPSMITH_ADMIN_EMAILS}
 * on a new instance.
 */
@Slf4j
@ChangeUnit(order = "079", id = "turn-off-form-signup-on-new-instances", author = " ")
public class Migration079TurnOffFormSignupOnNewInstances {

    static final String IS_SIGNUP_DISABLED =
            dotted(Organization.Fields.organizationConfiguration, OrganizationConfiguration.Fields.isSignupDisabled);
    static final String IS_SSO_SIGNUP_DISABLED =
            dotted(Organization.Fields.organizationConfiguration, OrganizationConfiguration.Fields.isSsoSignupDisabled);

    private final MongoTemplate mongoTemplate;
    private final CommonConfig commonConfig;
    private final CacheableRepositoryHelper cacheableRepositoryHelper;

    public Migration079TurnOffFormSignupOnNewInstances(
            MongoTemplate mongoTemplate,
            CommonConfig commonConfig,
            CacheableRepositoryHelper cacheableRepositoryHelper) {
        this.mongoTemplate = mongoTemplate;
        this.commonConfig = commonConfig;
        this.cacheableRepositoryHelper = cacheableRepositoryHelper;
    }

    @RollbackExecution
    public void rollbackExecution() {}

    @Execution
    public void turnOffFormSignup() {
        if (commonConfig.getIsCloudHosting() || isSetByOperator() || hasUsers()) {
            log.info("Not a new instance with default settings. Signup settings are left as they are.");
            return;
        }

        Query signupOn = new Query(Criteria.where(IS_SIGNUP_DISABLED).ne(true));
        mongoTemplate.updateMulti(
                signupOn,
                new Update().set(IS_SIGNUP_DISABLED, true).set(IS_SSO_SIGNUP_DISABLED, false),
                Organization.class);
        // Evict every organization. After a failed eviction, a rerun finds no organization with signup on.
        mongoTemplate.findAll(Organization.class).forEach(organization -> cacheableRepositoryHelper
                .evictCachedOrganization(organization.getId())
                .block());
        log.info("New instance: form signup is off and single sign-on signup is on.");
    }

    /** Only {@code true} and {@code false} are choices. With any other value, a new instance gets the default. */
    private boolean isSetByOperator() {
        String value = commonConfig.getSignupDisabled();
        return "true".equalsIgnoreCase(value) || "false".equalsIgnoreCase(value);
    }

    /** Any account counts, active or not, unless the system created it. */
    private boolean hasUsers() {
        return mongoTemplate.exists(
                new Query(Criteria.where(User.Fields.isSystemGenerated).ne(true)), User.class);
    }
}
