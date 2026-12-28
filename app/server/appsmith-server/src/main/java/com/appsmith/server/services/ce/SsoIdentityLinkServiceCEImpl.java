package com.appsmith.server.services.ce;

import com.appsmith.external.constants.AnalyticsEvents;
import com.appsmith.server.configurations.CommonConfig;
import com.appsmith.server.domains.LoginSource;
import com.appsmith.server.domains.SsoIdentityLink;
import com.appsmith.server.domains.SsoIdentityLink.LinkedVia;
import com.appsmith.server.domains.User;
import com.appsmith.server.dtos.SsoSignIn;
import com.appsmith.server.exceptions.AppsmithError;
import com.appsmith.server.exceptions.AppsmithException;
import com.appsmith.server.helpers.UserOrganizationHelper;
import com.appsmith.server.helpers.UserUtils;
import com.appsmith.server.helpers.ce.bridge.Bridge;
import com.appsmith.server.helpers.ce.bridge.BridgeUpdate;
import com.appsmith.server.repositories.UserRepository;
import com.appsmith.server.services.AnalyticsService;
import com.appsmith.server.services.McpTokenService;
import com.appsmith.server.services.SessionUserService;
import com.mongodb.MongoException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.mongodb.core.ReactiveMongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.transaction.reactive.TransactionalOperator;
import org.springframework.util.StringUtils;
import org.springframework.web.filter.reactive.ServerWebExchangeContextFilter;
import org.springframework.web.server.WebSession;
import reactor.core.publisher.Mono;
import reactor.util.retry.Retry;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;

import static org.springframework.security.web.server.context.WebSessionServerSecurityContextRepository.DEFAULT_SPRING_SECURITY_CONTEXT_ATTR_NAME;

/**
 * Decides which account an SSO sign-in reaches (GHSA-gm5p-mxj2-wgxp).
 *
 * <ol>
 *   <li>A provider user with an identity link signs in to the linked account; the email is not read.
 *   <li>Without a link, a sign-in whose email no account has creates the account, under the sign-up rules, and links
 *       it. An email in {@code APPSMITH_ADMIN_EMAILS} creates an account only when the provider verified it.
 *   <li>Without a link, a sign-in whose email an account has links that account only when that is trusted
 *       ({@link #trustFor}); otherwise it is refused with {@link AppsmithError#SSO_ACCOUNT_LINK_REFUSED} and nothing
 *       is written to the account.
 * </ol>
 *
 * <p>What a sign-in writes to its account and its link are one database transaction ({@link #inTransaction}): a
 * new account, or the write to an existing one ({@link #writeAccount}), is kept only together with the link. A
 * sign-in that is refused or fails therefore leaves the account and the links as they were.
 *
 * <p>A link that removes an account's unproven password also ends what was signed in to the account before. Its MCP
 * tokens stop being accepted with the removal itself, which raises the account's token generation in the same
 * write. Its sessions are in the session store, so the removal marks an access reset as pending, and
 * {@link #resetAccessIfPending} ends them after the transaction is committed, and again at every later sign-in until
 * it is done.
 */
@Slf4j
public class SsoIdentityLinkServiceCEImpl implements SsoIdentityLinkServiceCE {

    /** The analytics and audit properties of {@link AnalyticsEvents#SSO_ACCOUNT_LINKED}. */
    public static final String PROPERTY_PROVIDER = "ssoProvider";

    public static final String PROPERTY_LINKED_VIA = "ssoLinkedVia";

    protected final ReactiveMongoTemplate mongoTemplate;
    protected final UserRepository userRepository;
    protected final UserOrganizationHelper userOrganizationHelper;
    protected final UserUtils userUtils;
    protected final CommonConfig commonConfig;
    protected final AnalyticsService analyticsService;
    protected final SessionUserService sessionUserService;
    protected final McpTokenService mcpTokenService;

    /** How often a sign-in is decided again after another sign-in wrote the same account or link first. */
    private static final int CONCURRENT_WRITE_RETRIES = 4;

    private static final Duration CONCURRENT_WRITE_BACKOFF = Duration.ofMillis(100);

    /** Null only where the class is built without Spring; an account and its link are then separate writes. */
    private TransactionalOperator transactionalOperator;

    public SsoIdentityLinkServiceCEImpl(
            ReactiveMongoTemplate mongoTemplate,
            UserRepository userRepository,
            UserOrganizationHelper userOrganizationHelper,
            UserUtils userUtils,
            CommonConfig commonConfig,
            AnalyticsService analyticsService,
            SessionUserService sessionUserService,
            McpTokenService mcpTokenService) {
        this.mongoTemplate = mongoTemplate;
        this.userRepository = userRepository;
        this.userOrganizationHelper = userOrganizationHelper;
        this.userUtils = userUtils;
        this.commonConfig = commonConfig;
        this.analyticsService = analyticsService;
        this.sessionUserService = sessionUserService;
        this.mcpTokenService = mcpTokenService;
    }

    @Autowired
    public void setTransactionalOperator(TransactionalOperator transactionalOperator) {
        this.transactionalOperator = transactionalOperator;
    }

    @Override
    public Mono<User> findOrCreateUser(
            SsoSignIn signIn, Function<User, Mono<User>> admit, Supplier<Mono<User>> create) {
        if (!namesProviderUser(signIn)) {
            // Without the provider's ID for the user nothing can be linked, and the email alone is not enough.
            log.warn("SSO sign-in through {} refused: the provider named no user ID", signIn.provider());
            return Mono.error(new AppsmithException(AppsmithError.SSO_ACCOUNT_LINK_REFUSED));
        }
        // The setup is read once, so the link lookup and the link write name the same one.
        return setupOf(signIn).map(signIn::withSetup).flatMap(scoped -> Mono.defer(() -> decide(scoped, admit, create))
                // Another sign-in wrote the same account or link first, and this one's writes were rolled back. It is
                // decided again from the start, so it finds the link or the account the other one wrote.
                .retryWhen(Retry.backoff(CONCURRENT_WRITE_RETRIES, CONCURRENT_WRITE_BACKOFF)
                        .filter(SsoIdentityLinkServiceCEImpl::wroteAtTheSameTime)
                        .onRetryExhaustedThrow((retries, last) -> last.failure()))
                .onErrorMap(DuplicateKeyException.class, taken -> {
                    log.warn(
                            "SSO sign-in through {} refused: another sign-in wrote its account or link first",
                            scoped.provider());
                    return new AppsmithException(AppsmithError.SSO_ACCOUNT_LINK_REFUSED);
                }));
    }

    private Mono<User> decide(SsoSignIn signIn, Function<User, Mono<User>> admit, Supplier<Mono<User>> create) {
        return findLinkedAccount(signIn)
                .map(Optional::of)
                .switchIfEmpty(Mono.just(Optional.empty()))
                .flatMap(linked -> linked.isPresent() ? admit.apply(linked.get()) : unlinked(signIn, admit, create));
    }

    /** A duplicate key, or a write conflict between two transactions, which MongoDB labels as transient. */
    private static boolean wroteAtTheSameTime(Throwable error) {
        if (error instanceof DuplicateKeyException) {
            return true;
        }
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof MongoException mongoError
                    && mongoError.hasErrorLabel(MongoException.TRANSIENT_TRANSACTION_ERROR_LABEL)) {
                return true;
            }
        }
        return false;
    }

    /** Runs the writes in one database transaction: all of them are kept, or none. */
    private <T> Mono<T> inTransaction(Mono<T> writes) {
        return transactionalOperator == null ? writes : writes.as(transactionalOperator::transactional);
    }

    @Override
    public Mono<User> findLinkedAccount(SsoSignIn signIn) {
        if (!namesProviderUser(signIn)) {
            return Mono.empty();
        }
        return linkIdOf(signIn)
                .flatMap(linkId -> mongoTemplate.findById(linkId, SsoIdentityLink.class))
                .flatMap(this::linkedAccount)
                .flatMap(Mono::justOrEmpty)
                // An access reset that an earlier sign-in left pending is done before this one goes on.
                .flatMap(this::resetAccessIfPending);
    }

    @Override
    public Mono<LinkedVia> trustToLink(SsoSignIn signIn, User account) {
        return trustFor(signIn, account);
    }

    @Override
    public Mono<User> link(SsoSignIn signIn, User account, LinkedVia linkedVia, boolean existingAccount) {
        return link(signIn, account, linkedVia, existingAccount, false);
    }

    /**
     * @param enable whether an account that is not enabled yet, such as an invited one, is enabled with the link. Only
     *     a sign-in that this service decides ({@link #findOrCreateUser}) asks for it.
     */
    private Mono<User> link(
            SsoSignIn signIn, User account, LinkedVia linkedVia, boolean existingAccount, boolean enable) {
        return inTransaction(Mono.defer(() -> writeAccountAndLink(signIn, account, linkedVia, existingAccount, enable)))
                // Recorded after the commit, and only by the sign-in that wrote the link.
                .flatMap(linked ->
                        existingAccount ? recordLinkToExistingAccount(linked, signIn, linkedVia) : Mono.just(linked))
                // A duplicate key ends the transaction, so the link that was there first is read after the rollback.
                .onErrorResume(DuplicateKeyException.class, taken -> linkedMeanwhile(signIn, account))
                // After the commit. A sign-in whose writes were rolled back does not get here.
                .flatMap(this::resetAccessIfPending);
    }

    /**
     * Ends what was signed in to the account before its unproven password was removed ({@link #writeAccount}): every
     * session of the account, then its MCP tokens. Runs only while the account has that marked as pending
     * ({@link User#getAccessResetPendingSince()}), and clears the mark last. The password holder's sessions and
     * tokens would otherwise outlive the password.
     *
     * <p>It runs after the transaction that removed the password is committed, never inside it: ending a session
     * cannot be rolled back. When any step fails, the sign-in fails and the mark stays, and the next SSO sign-in to
     * the account runs this again ({@link #findLinkedAccount}). Every step is safe to repeat. The MCP tokens issued
     * before the removal are not accepted in the meantime, whatever happens here: the removal raised the account's
     * token generation. Revoking them here makes the keys read as revoked. No token is issued while the mark is set.
     *
     * <p>The session of the request in progress is kept, because the sign-in stores its result in it, but it is
     * signed out of the account first ({@link #sessionInProgress}): the browser may hold it from a sign-in with the
     * removed password, and a sign-in that fails after this must not leave it signed in.
     */
    private Mono<User> resetAccessIfPending(User account) {
        Instant pendingSince = account.getAccessResetPendingSince();
        if (pendingSince == null) {
            return Mono.just(account);
        }
        return sessionInProgress(account)
                .flatMap(kept -> sessionUserService.logoutSessionsOfUser(account.getId(), kept.orElse(null)))
                // Sessions first: the token service gives a session that is no longer stored no new token.
                .then(Mono.defer(() -> mcpTokenService.revokeAllOfUser(account.getId())))
                .then(Mono.defer(() -> clearPendingAccessReset(account, pendingSince)))
                .onErrorMap(error -> {
                    log.error("Could not end the earlier sessions and MCP tokens of user {}", account.getId(), error);
                    return new AppsmithException(AppsmithError.INTERNAL_SERVER_ERROR);
                })
                .thenReturn(account);
    }

    /**
     * The ID of the session of the request this sign-in runs in, after that session is signed out of the account;
     * empty outside a request.
     */
    private static Mono<Optional<String>> sessionInProgress(User account) {
        return Mono.deferContextual(context -> ServerWebExchangeContextFilter.getExchange(context)
                .map(exchange -> exchange.getSession()
                        .flatMap(session -> signedOut(session, account))
                        .map(Optional::of)
                        .defaultIfEmpty(Optional.empty()))
                .orElseGet(() -> Mono.just(Optional.empty())));
    }

    /**
     * Removes the account's sign-in from the session, when it holds one, and stores that. The session stays, as a
     * session that is not signed in, until the sign-in in progress stores its own result in it.
     */
    private static Mono<String> signedOut(WebSession session, User account) {
        Object stored = session.getAttribute(DEFAULT_SPRING_SECURITY_CONTEXT_ATTR_NAME);
        boolean signedInToAccount = stored instanceof SecurityContext securityContext
                && securityContext.getAuthentication() != null
                && securityContext.getAuthentication().getPrincipal() instanceof User signedIn
                && account.getId().equals(signedIn.getId());
        if (!signedInToAccount) {
            return Mono.just(session.getId());
        }
        session.getAttributes().remove(DEFAULT_SPRING_SECURITY_CONTEXT_ATTR_NAME);
        return session.save().thenReturn(session.getId());
    }

    /** Clears the mark only while it is the one this access reset ran for, so a later removal keeps its own. */
    private Mono<Void> clearPendingAccessReset(User account, Instant pendingSince) {
        Query sameReset = Query.query(Criteria.where(User.Fields.id)
                .is(account.getId())
                .and(User.Fields.accessResetPendingSince)
                .is(pendingSince));
        return mongoTemplate
                .updateFirst(sameReset, new Update().unset(User.Fields.accessResetPendingSince), User.class)
                .doOnNext(cleared -> account.setAccessResetPendingSince(null))
                .then();
    }

    /**
     * What linking writes: for an account that existed before the sign-in, one write to the account
     * ({@link #writeAccount}), then the link. The caller runs both in one transaction, so a link that is not written
     * leaves the account as it was. The account is read again inside it, so the write goes by what the account holds
     * now.
     */
    private Mono<User> writeAccountAndLink(
            SsoSignIn signIn, User account, LinkedVia linkedVia, boolean existingAccount, boolean enable) {
        if (!existingAccount) {
            return writeLinkIfNamed(signIn, account, linkedVia).thenReturn(account);
        }
        return stored(account)
                .flatMap(current -> writeAccount(current, signIn, linkedVia, enable))
                .flatMap(written -> writeLinkIfNamed(signIn, written, linkedVia).thenReturn(written));
    }

    /** The account as it is stored now. Refused when it is no longer there. */
    private Mono<User> stored(User account) {
        return userRepository
                .findById(account.getId())
                .switchIfEmpty(Mono.error(new AppsmithException(AppsmithError.SSO_ACCOUNT_LINK_REFUSED)));
    }

    /** The account as it is stored now. Refused when it is blocked, or no longer there. */
    private Mono<User> currentUnlessBlocked(User account, SsoSignIn signIn) {
        return stored(account).flatMap(current -> current.isBlocked() ? blocked(current, signIn) : Mono.just(current));
    }

    private static Mono<User> blocked(User account, SsoSignIn signIn) {
        log.warn("SSO sign-in through {} refused: user {} is blocked", signIn.provider(), account.getId());
        return Mono.error(new AppsmithException(AppsmithError.UNAUTHORIZED_ACCESS));
    }

    /**
     * After a link write met a duplicate key and was rolled back. A concurrent sign-in of the same provider user wrote
     * the link first: that one stands when it names the same account, and this sign-in is refused when it names
     * another. It is refused too when the account already has the one link of this kind it may have.
     */
    private Mono<User> linkedMeanwhile(SsoSignIn signIn, User account) {
        return linkIdOf(signIn)
                .flatMap(linkId -> mongoTemplate.findById(linkId, SsoIdentityLink.class))
                .filter(existing -> account.getId().equals(existing.getUserId()))
                .switchIfEmpty(Mono.error(new AppsmithException(AppsmithError.SSO_ACCOUNT_LINK_REFUSED)))
                .flatMap(existing -> currentUnlessBlocked(account, signIn));
    }

    /** Writes the link when the sign-in names its provider user; one that names none links nothing. */
    private Mono<Void> writeLinkIfNamed(SsoSignIn signIn, User account, LinkedVia linkedVia) {
        if (!namesProviderUser(signIn)) {
            return Mono.empty();
        }
        return userOrganizationHelper
                .getCurrentUserOrganizationId()
                .zipWith(setupOf(signIn))
                .flatMap(scope -> writeLink(scope.getT1(), scope.getT2(), signIn, account, linkedVia));
    }

    private static boolean namesProviderUser(SsoSignIn signIn) {
        return StringUtils.hasText(signIn.subject()) && StringUtils.hasText(signIn.issuer());
    }

    private Mono<String> linkIdOf(SsoSignIn signIn) {
        return userOrganizationHelper
                .getCurrentUserOrganizationId()
                .zipWith(setupOf(signIn))
                .map(scope -> SsoIdentityLink.idOf(
                        scope.getT1(), signIn.provider(), signIn.issuer(), signIn.subject(), scope.getT2()));
    }

    /**
     * The SAML setup a link of this sign-in belongs to ({@link SsoIdentityLink#getSetup}): the one the sign-in names,
     * else empty, for a provider whose links outlive its setup, which is every provider in this edition.
     */
    protected Mono<String> setupOf(SsoSignIn signIn) {
        return Mono.just(signIn.setup() == null ? "" : signIn.setup());
    }

    /**
     * The account a link names; empty when the link names an account that no longer exists, after the link is
     * deleted, so the sign-in continues as for a provider user with no link.
     */
    private Mono<Optional<User>> linkedAccount(SsoIdentityLink link) {
        return userRepository.findById(link.getUserId()).map(Optional::of).switchIfEmpty(Mono.defer(() -> mongoTemplate
                .remove(
                        Query.query(Criteria.where(SsoIdentityLink.Fields.id)
                                .is(link.getId())
                                .and(SsoIdentityLink.Fields.userId)
                                .is(link.getUserId())),
                        SsoIdentityLink.class)
                .thenReturn(Optional.empty())));
    }

    private Mono<User> unlinked(SsoSignIn signIn, Function<User, Mono<User>> admit, Supplier<Mono<User>> create) {
        return userOrganizationHelper
                .getCurrentUserOrganizationId()
                .flatMap(organizationId -> findByEmail(signIn.email(), organizationId)
                        .map(Optional::of)
                        .switchIfEmpty(Mono.just(Optional.empty())))
                .flatMap(found ->
                        found.isPresent() ? existingAccount(signIn, found.get(), admit) : newAccount(signIn, create));
    }

    private Mono<User> existingAccount(SsoSignIn signIn, User account, Function<User, Mono<User>> admit) {
        return trustFor(signIn, account)
                .switchIfEmpty(Mono.defer(() -> {
                    log.warn(
                            "SSO sign-in through {} refused: it is not linked to the account with its email, and"
                                    + " that email is not trusted for linking",
                            signIn.provider());
                    return Mono.error(new AppsmithException(AppsmithError.SSO_ACCOUNT_LINK_REFUSED));
                }))
                .flatMap(linkedVia ->
                        admit.apply(account).flatMap(admitted -> link(signIn, admitted, linkedVia, true, true)));
    }

    private Mono<User> newAccount(SsoSignIn signIn, Supplier<Mono<User>> create) {
        if (isAdminEmail(signIn.email())
                && !(Boolean.TRUE.equals(signIn.emailVerified())
                        && verifiedEmailVouchesForInstanceAdmins(signIn.provider()))) {
            log.warn(
                    "SSO sign-in through {} refused: a new account for an instance admin email needs an email the"
                            + " provider verified",
                    signIn.provider());
            return Mono.error(new AppsmithException(AppsmithError.SSO_ACCOUNT_LINK_REFUSED));
        }
        // The account and its link are both written, or neither is. An account kept without its link might not be
        // reachable by the next sign-in of the same provider user.
        return inTransaction(Mono.defer(() -> create.get()
                .flatMap(created -> writeAccountAndLink(signIn, created, LinkedVia.NEW_ACCOUNT, false, false))));
    }

    /**
     * Whether a sign-in with no link may link the account that has its email, and why; empty when it may not. An
     * instance admin's account is linked only by a prior sign-in of the same provider user or an email the provider
     * verified, never by a rule that trusts the email without either.
     */
    protected Mono<LinkedVia> trustFor(SsoSignIn signIn, User account) {
        return isInstanceAdmin(account).flatMap(instanceAdmin -> priorSignIn(signIn, account)
                .switchIfEmpty(Mono.defer(() -> verifiedEmail(signIn, instanceAdmin)))
                .switchIfEmpty(Mono.defer(() -> instanceAdmin ? Mono.empty() : trustedWithoutProof(signIn, account))));
    }

    /** The same provider user signed in to this account before identity links existed. None in this edition. */
    protected Mono<LinkedVia> priorSignIn(SsoSignIn signIn, User account) {
        return Mono.empty();
    }

    private Mono<LinkedVia> verifiedEmail(SsoSignIn signIn, boolean instanceAdmin) {
        boolean verified = Boolean.TRUE.equals(signIn.emailVerified())
                && (!instanceAdmin || verifiedEmailVouchesForInstanceAdmins(signIn.provider()));
        return verified ? Mono.just(LinkedVia.VERIFIED_EMAIL) : Mono.empty();
    }

    /** Whether the provider's {@code email_verified} is enough to link an instance admin's account. */
    protected boolean verifiedEmailVouchesForInstanceAdmins(String provider) {
        return true;
    }

    /**
     * Rules that link an account that is not an instance admin's without a verified email. A GitHub sign-in names a
     * GitHub login, which has no {@code @}, so it can only match an account GitHub created; such an account is linked
     * to the first GitHub user who signs in to it.
     */
    protected Mono<LinkedVia> trustedWithoutProof(SsoSignIn signIn, User account) {
        if (LoginSource.GITHUB.equals(signIn.loginSource()) && LoginSource.GITHUB.equals(account.getSource())) {
            return hasLink(account.getId(), signIn.provider())
                    .flatMap(linked -> linked ? Mono.empty() : Mono.just(LinkedVia.GITHUB_ACCOUNT));
        }
        return Mono.empty();
    }

    /** Whether any provider user of {@code provider} is linked to the account; any provider when it is null. */
    protected Mono<Boolean> hasLink(String userId, String provider) {
        Criteria criteria = Criteria.where(SsoIdentityLink.Fields.userId).is(userId);
        if (provider != null) {
            criteria = criteria.and(SsoIdentityLink.Fields.provider).is(provider);
        }
        return mongoTemplate.exists(Query.query(criteria), SsoIdentityLink.class);
    }

    protected Mono<Boolean> isInstanceAdmin(User account) {
        if (isAdminEmail(account.getEmail())) {
            return Mono.just(true);
        }
        return userUtils.isSuperUser(account).defaultIfEmpty(false);
    }

    protected boolean isAdminEmail(String email) {
        return StringUtils.hasText(email)
                && commonConfig.getAdminEmails() != null
                && commonConfig.getAdminEmails().stream().anyMatch(admin -> admin.equalsIgnoreCase(email.trim()));
    }

    /** Writes the link. A duplicate key is left to the caller, which handles it after its transaction ended. */
    private Mono<Void> writeLink(
            String organizationId, String setup, SsoSignIn signIn, User user, LinkedVia linkedVia) {
        String linkId =
                SsoIdentityLink.idOf(organizationId, signIn.provider(), signIn.issuer(), signIn.subject(), setup);
        SsoIdentityLink link = new SsoIdentityLink();
        link.setId(linkId);
        link.setOrganizationId(organizationId);
        link.setProvider(signIn.provider());
        link.setIssuer(signIn.issuer());
        link.setSubject(signIn.subject());
        link.setSetup(StringUtils.hasText(setup) ? setup : null);
        link.setUserId(user.getId());
        link.setLinkedVia(linkedVia);
        link.setCreatedAt(Instant.now());
        return mongoTemplate.insert(link).then();
    }

    /** Links that only record a provider user who signed in to the account before identity links existed. */
    private static final Set<LinkedVia> SIGNED_IN_BEFORE = Set.of(LinkedVia.PRIOR_SIGN_IN);

    /**
     * The one write to an account that existed before the sign-in, made before its link is written. It applies only
     * while the account is not blocked: a blocked account is refused, and is not enabled, changed or linked. It is
     * made for every such link, also when it changes nothing but the time of the last change, so a block or a password
     * that another request writes during the sign-in meets this write, and the sign-in is decided again.
     *
     * <ul>
     *   <li>A password the account holder never proved the email of (the account's email is not verified) is removed,
     *       so whoever created the account with that email cannot sign in to it any more; the account then signs in
     *       through the provider. A link kept without that removal would send every later sign-in down the linked
     *       path, which never removes it. A verified account keeps its password and its login source, and so does an
     *       account the same provider user signed in to before, whose password was set since.
     *   <li>The same write that removes the password raises the account's MCP token generation
     *       ({@link User#getMcpTokenGeneration()}), so no token issued before it is accepted once the transaction is
     *       committed, and marks an access reset as pending ({@link User#getAccessResetPendingSince()}), which
     *       {@link #resetAccessIfPending} runs then. The write is rolled back with the link, so a sign-in that is
     *       refused ends nothing.
     *   <li>With {@code enable}, an account that is not enabled yet is enabled.
     * </ul>
     */
    protected Mono<User> writeAccount(User user, SsoSignIn signIn, LinkedVia linkedVia, boolean enable) {
        boolean removePassword = user.getPassword() != null
                && !Boolean.TRUE.equals(user.getEmailVerified())
                && !SIGNED_IN_BEFORE.contains(linkedVia);
        boolean enableNow = enable && !Boolean.TRUE.equals(user.getIsEnabled());
        LoginSource source = signIn.loginSource();
        // Stored with millisecond precision, so the value read back equals the one written.
        Instant resetPendingSince = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        // The repository adds the time of the change to every update, so this write is never empty.
        BridgeUpdate update = Bridge.update();
        if (removePassword) {
            update.set(User.Fields.password, null);
            update.set(User.Fields.accessResetPendingSince, resetPendingSince);
            update.inc(User.Fields.mcpTokenGeneration);
            if (source != null) {
                update.set(User.Fields.source, source);
            }
        }
        if (enableNow) {
            update.set(User.Fields.isEnabled, true);
        }
        return userRepository.updateUnlessBlocked(user.getId(), update).flatMap(updated -> {
            if (!Boolean.TRUE.equals(updated)) {
                return blocked(user, signIn);
            }
            if (removePassword) {
                user.setPassword(null);
                user.setAccessResetPendingSince(resetPendingSince);
                user.setMcpTokenGeneration(user.getMcpTokenGeneration() == null ? 1 : user.getMcpTokenGeneration() + 1);
                if (source != null) {
                    user.setSource(source);
                }
            }
            if (enableNow) {
                user.setIsEnabled(true);
            }
            return Mono.just(user);
        });
    }

    /** After a sign-in is linked to an account that existed before it: the link goes to analytics and the audit log. */
    protected Mono<User> recordLinkToExistingAccount(User user, SsoSignIn signIn, LinkedVia linkedVia) {
        log.info(
                "SSO sign-in through {} linked to an existing account (userId={}, via={})",
                signIn.provider(),
                user.getId(),
                linkedVia);
        Map<String, Object> properties =
                Map.of(PROPERTY_PROVIDER, signIn.provider(), PROPERTY_LINKED_VIA, linkedVia.name());
        return analyticsService
                .sendObjectEvent(AnalyticsEvents.SSO_ACCOUNT_LINKED, user, properties)
                .onErrorResume(error -> {
                    log.error("Could not record the SSO account link for userId={}", user.getId(), error);
                    return Mono.just(user);
                })
                .thenReturn(user);
    }

    private Mono<User> findByEmail(String email, String organizationId) {
        if (!StringUtils.hasText(email)) {
            return Mono.empty();
        }
        return userRepository
                .findByEmailAndOrganizationId(email, organizationId)
                .switchIfEmpty(
                        Mono.defer(() -> userRepository.findFirstByEmailIgnoreCaseAndOrganizationIdOrderByCreatedAtDesc(
                                email, organizationId)));
    }
}
