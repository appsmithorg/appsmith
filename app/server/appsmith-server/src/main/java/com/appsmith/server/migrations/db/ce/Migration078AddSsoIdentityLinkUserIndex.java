package com.appsmith.server.migrations.db.ce;

import com.appsmith.server.domains.SsoIdentityLink;
import io.mongock.api.annotations.ChangeUnit;
import io.mongock.api.annotations.Execution;
import io.mongock.api.annotations.RollbackExecution;
import org.bson.Document;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.index.Index;

import static com.appsmith.server.migrations.DatabaseChangelog1.ensureIndexes;
import static com.appsmith.server.migrations.DatabaseChangelog1.makeIndex;

/**
 * The indexes of identity links ({@code SsoIdentityLinkService}):
 *
 * <ul>
 *   <li>{@value #USER_PROVIDER_INDEX}: whether a provider user is linked to an account. A sign-in reads its own link by
 *       id, which is unique on its own.
 *   <li>{@value #GITHUB_ACCOUNT_INDEX}: an account has at most one GitHub link. A GitHub sign-in finds an unlinked
 *       account by its GitHub login, which GitHub lets another user take over, so two sign-ins at once cannot both
 *       link one.
 *   <li>{@value #PROVISIONED_ACCOUNT_INDEX}: an account has at most one link made by the first SSO sign-in of an
 *       account SCIM created ({@code PROVISIONED_ACCOUNT}), so two first sign-ins at once cannot both link it.
 * </ul>
 *
 * <p>Not released yet: its id changes with each index added, so a database where an earlier version ran gets them.
 *
 * <p>No exception is caught: a failure propagates, so Mongock records this ChangeUnit as failed and retries it.
 */
@ChangeUnit(order = "078", id = "add-sso-identity-link-account-indexes", author = " ")
public class Migration078AddSsoIdentityLinkUserIndex {

    public static final String USER_PROVIDER_INDEX = "userId_provider";
    public static final String GITHUB_ACCOUNT_INDEX = "github_provider_userId_unique";
    public static final String PROVISIONED_ACCOUNT_INDEX = "provisioned_account_userId_unique";

    private static final String GITHUB = "github";

    private final MongoTemplate mongoTemplate;

    public Migration078AddSsoIdentityLinkUserIndex(MongoTemplate mongoTemplate) {
        this.mongoTemplate = mongoTemplate;
    }

    @RollbackExecution
    public void rollbackExecution() {}

    @Execution
    public void addIndexes() {
        // The GitHub key leads with the provider, so it never has the same key pattern as the lookup index.
        Index oneGithubLinkPerAccount = makeIndex(SsoIdentityLink.Fields.provider, SsoIdentityLink.Fields.userId)
                .named(GITHUB_ACCOUNT_INDEX)
                .unique()
                .partial(() -> new Document(SsoIdentityLink.Fields.provider, GITHUB));
        Index oneFirstSignInLinkPerScimAccount = makeIndex(
                        SsoIdentityLink.Fields.linkedVia, SsoIdentityLink.Fields.userId)
                .named(PROVISIONED_ACCOUNT_INDEX)
                .unique()
                .partial(() -> new Document(
                        SsoIdentityLink.Fields.linkedVia, SsoIdentityLink.LinkedVia.PROVISIONED_ACCOUNT.name()));
        ensureIndexes(
                mongoTemplate,
                SsoIdentityLink.class,
                makeIndex(SsoIdentityLink.Fields.userId, SsoIdentityLink.Fields.provider)
                        .named(USER_PROVIDER_INDEX),
                oneGithubLinkPerAccount,
                oneFirstSignInLinkPerScimAccount);
    }
}
