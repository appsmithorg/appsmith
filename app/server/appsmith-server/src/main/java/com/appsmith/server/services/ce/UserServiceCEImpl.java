package com.appsmith.server.services.ce;

import com.appsmith.external.constants.AnalyticsEvents;
import com.appsmith.external.helpers.EncryptionHelper;
import com.appsmith.server.acl.AclPermission;
import com.appsmith.server.configurations.CommonConfig;
import com.appsmith.server.constants.FieldName;
import com.appsmith.server.constants.RateLimitConstants;
import com.appsmith.server.domains.AccountRecoveryLinkType;
import com.appsmith.server.domains.EmailVerificationToken;
import com.appsmith.server.domains.LoginSource;
import com.appsmith.server.domains.Organization;
import com.appsmith.server.domains.OrganizationConfiguration;
import com.appsmith.server.domains.PasswordResetToken;
import com.appsmith.server.domains.User;
import com.appsmith.server.domains.UserData;
import com.appsmith.server.domains.Workspace;
import com.appsmith.server.dtos.EmailTokenDTO;
import com.appsmith.server.dtos.InviteUsersDTO;
import com.appsmith.server.dtos.PasswordResetLink;
import com.appsmith.server.dtos.ResendEmailVerificationDTO;
import com.appsmith.server.dtos.ResetUserPasswordDTO;
import com.appsmith.server.dtos.UserProfileDTO;
import com.appsmith.server.dtos.UserSignupDTO;
import com.appsmith.server.dtos.UserUpdateDTO;
import com.appsmith.server.exceptions.AppsmithError;
import com.appsmith.server.exceptions.AppsmithException;
import com.appsmith.server.helpers.EmailNormalizer;
import com.appsmith.server.helpers.RedirectHelper;
import com.appsmith.server.helpers.SecureBaseUrlResolver;
import com.appsmith.server.helpers.UserServiceHelper;
import com.appsmith.server.helpers.UserUtils;
import com.appsmith.server.helpers.ce.bridge.Bridge;
import com.appsmith.server.instanceconfigs.helpers.InstanceVariablesHelper;
import com.appsmith.server.ratelimiting.RateLimitService;
import com.appsmith.server.repositories.EmailVerificationTokenRepository;
import com.appsmith.server.repositories.PasswordResetTokenRepository;
import com.appsmith.server.repositories.UserRepository;
import com.appsmith.server.services.AnalyticsService;
import com.appsmith.server.services.BaseService;
import com.appsmith.server.services.CacheablePylonHelper;
import com.appsmith.server.services.EmailService;
import com.appsmith.server.services.OrganizationService;
import com.appsmith.server.services.PACConfigurationService;
import com.appsmith.server.services.SessionUserService;
import com.appsmith.server.services.UserDataService;
import com.appsmith.server.services.WorkspaceService;
import jakarta.validation.Validator;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.ObjectUtils;
import org.apache.hc.core5.http.NameValuePair;
import org.apache.hc.core5.http.message.BasicNameValuePair;
import org.apache.hc.core5.net.WWWFormCodec;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.mongodb.core.query.UpdateDefinition;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.server.DefaultServerRedirectStrategy;
import org.springframework.security.web.server.ServerRedirectStrategy;
import org.springframework.security.web.server.WebFilterExchange;
import org.springframework.security.web.server.context.ServerSecurityContextRepository;
import org.springframework.security.web.server.context.WebSessionServerSecurityContextRepository;
import org.springframework.util.CollectionUtils;
import org.springframework.util.StringUtils;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilterChain;
import org.springframework.web.server.WebSession;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.util.retry.Retry;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

import static com.appsmith.server.acl.AclPermission.MANAGE_USERS;
import static com.appsmith.server.constants.FieldName.ORGANIZATION;
import static com.appsmith.server.constants.ce.FieldNameCE.USER;
import static com.appsmith.server.helpers.RedirectHelper.DEFAULT_REDIRECT_URL;
import static com.appsmith.server.helpers.ValidationUtils.LOGIN_PASSWORD_MAX_LENGTH;
import static com.appsmith.server.helpers.ValidationUtils.LOGIN_PASSWORD_MIN_LENGTH;
import static com.appsmith.server.helpers.ValidationUtils.validateUserPassword;
import static java.lang.Boolean.FALSE;
import static java.lang.Boolean.TRUE;

@Slf4j
public class UserServiceCEImpl extends BaseService<UserRepository, User, String> implements UserServiceCE {

    private final WorkspaceService workspaceService;
    private final SessionUserService sessionUserService;
    private final PasswordResetTokenRepository passwordResetTokenRepository;

    private final PasswordEncoder passwordEncoder;

    private final CommonConfig commonConfig;
    private final UserDataService userDataService;
    private final OrganizationService organizationService;
    private final UserUtils userUtils;
    private final EmailService emailService;
    private final RateLimitService rateLimitService;
    private final PACConfigurationService pacConfigurationService;

    private final UserServiceHelper userPoliciesComputeHelper;
    private final InstanceVariablesHelper instanceVariablesHelper;
    private final SecureBaseUrlResolver secureBaseUrlResolver;
    private final CacheablePylonHelper cacheablePylonHelper;

    protected static final WebFilterChain EMPTY_WEB_FILTER_CHAIN = serverWebExchange -> Mono.empty();
    private static final String FORGOT_PASSWORD_CLIENT_URL_FORMAT = "%s/user/resetPassword?token=%s";
    private static final Duration PASSWORD_RESET_TOKEN_LIFETIME = Duration.ofMinutes(15);
    private static final int CONCURRENT_TOKEN_SAVE_RETRIES = 3;
    private static final Pattern ALLOWED_ACCENTED_CHARACTERS_PATTERN = Pattern.compile("^[\\p{L} 0-9 .\'\\-]+$");

    private static final String EMAIL_VERIFICATION_CLIENT_URL_FORMAT =
            "%s/user/verify?token=%s&email=%s&organizationId=%s&redirectUrl=%s";

    private static final String EMAIL_VERIFICATION_ERROR_URL_FORMAT = "/user/verify-error?code=%s&message=%s&email=%s";
    private final EmailVerificationTokenRepository emailVerificationTokenRepository;

    private final ServerRedirectStrategy redirectStrategy = new DefaultServerRedirectStrategy();

    @Autowired
    public UserServiceCEImpl(
            Validator validator,
            UserRepository repository,
            WorkspaceService workspaceService,
            AnalyticsService analyticsService,
            SessionUserService sessionUserService,
            PasswordResetTokenRepository passwordResetTokenRepository,
            PasswordEncoder passwordEncoder,
            CommonConfig commonConfig,
            UserDataService userDataService,
            OrganizationService organizationService,
            UserUtils userUtils,
            EmailVerificationTokenRepository emailVerificationTokenRepository,
            EmailService emailService,
            RateLimitService rateLimitService,
            PACConfigurationService pacConfigurationService,
            UserServiceHelper userServiceHelper,
            InstanceVariablesHelper instanceVariablesHelper,
            SecureBaseUrlResolver secureBaseUrlResolver,
            CacheablePylonHelper cacheablePylonHelper) {

        super(validator, repository, analyticsService);
        this.workspaceService = workspaceService;
        this.sessionUserService = sessionUserService;
        this.passwordResetTokenRepository = passwordResetTokenRepository;
        this.passwordEncoder = passwordEncoder;
        this.commonConfig = commonConfig;
        this.userDataService = userDataService;
        this.organizationService = organizationService;
        this.userUtils = userUtils;
        this.rateLimitService = rateLimitService;
        this.emailVerificationTokenRepository = emailVerificationTokenRepository;
        this.emailService = emailService;
        this.userPoliciesComputeHelper = userServiceHelper;
        this.pacConfigurationService = pacConfigurationService;
        this.instanceVariablesHelper = instanceVariablesHelper;
        this.secureBaseUrlResolver = secureBaseUrlResolver;
        this.cacheablePylonHelper = cacheablePylonHelper;
    }

    @Override
    public Mono<User> findByEmail(String email) {
        return organizationService
                .getCurrentUserOrganizationId()
                .flatMap(organizationId -> findByEmailAndOrganizationId(email, organizationId));
    }

    @Override
    public Mono<User> findByEmailAndOrganizationId(String email, String organizationId) {
        return repository.findByEmailAndOrganizationId(email, organizationId);
    }

    /**
     * This function creates a one-time token for resetting the user's password. This token is stored in the `passwordResetToken`
     * collection and expires after 15 minutes. The user must provide this one-time token when updating with the new password.
     *
     * @param resetUserPasswordDTO DTO object containing the request params from form
     * @return True if email is sent successfully
     */
    @Override
    public Mono<Boolean> forgotPasswordTokenGenerate(ResetUserPasswordDTO resetUserPasswordDTO) {
        if (resetUserPasswordDTO.getEmail() == null
                || resetUserPasswordDTO.getEmail().isBlank()) {
            return Mono.error(new AppsmithException(AppsmithError.INVALID_PARAMETER, FieldName.EMAIL));
        }

        if (resetUserPasswordDTO.getBaseUrl() == null
                || resetUserPasswordDTO.getBaseUrl().isBlank()) {
            return Mono.error(new AppsmithException(AppsmithError.INVALID_PARAMETER, FieldName.ORIGIN));
        }

        // Resolve the secure base URL through the trusted resolver. When APPSMITH_BASE_URL is unset
        // (and the insecure compatibility flag is off) the resolver returns Mono.empty(), causing
        // this entire chain to complete without dispatching email — preserving the generic success
        // response that anti-enumeration relies on. See GHSA-j9gf-vw2f-9hrw.
        return secureBaseUrlResolver
                .resolveSecureBaseUrl(resetUserPasswordDTO.getBaseUrl())
                .flatMap(secureBaseUrl -> {
                    resetUserPasswordDTO.setBaseUrl(secureBaseUrl);
                    String email = resetUserPasswordDTO.getEmail();
                    return processForgotPasswordTokenGeneration(email, resetUserPasswordDTO);
                });
    }

    private Mono<Boolean> processForgotPasswordTokenGeneration(
            String email, ResetUserPasswordDTO resetUserPasswordDTO) {

        // Create a random token to be sent out.
        final String token = UUID.randomUUID().toString();

        // Check if the user exists in our DB. If not, we will not send a password reset link to the user
        return organizationService
                .getCurrentUserOrganizationId()
                .flatMap(organizationId -> {
                    return repository
                            .findByEmailAndOrganizationId(email, organizationId)
                            .switchIfEmpty(repository.findFirstByEmailIgnoreCaseAndOrganizationIdOrderByCreatedAtDesc(
                                    email, organizationId))
                            // Anti-enumeration (CWE-204, GHSA-fvrq-g89c-fgg6): do not surface a distinct
                            // NO_RESOURCE_FOUND (HTTP 404) for an unknown email. When no user matches, this inner
                            // Mono simply stays empty; the token save and email dispatch below are skipped and
                            // thenReturn(true) still emits the same generic success (HTTP 200, {"data": true}) that
                            // the valid path returns. This makes the response for an unknown email indistinguishable
                            // from a known one, so an unauthenticated caller cannot enumerate registered accounts.
                            // A system-generated account never signs in, so it gets no reset link and the same
                            // generic success.
                            .filter(user -> !TRUE.equals(user.getIsSystemGenerated()))
                            .flatMap(user -> {
                                // an user found with the provided email address
                                // Generate the password reset link for the user
                                return findOrNewPasswordResetToken(user)
                                        // A link from an instance administrator stays the only working link
                                        // of its account until it is used or expires. This request issues
                                        // nothing, sends no email and is not counted. The caller gets the same
                                        // generic success. A link of an older account with the same email does
                                        // not block this account.
                                        .filter(resetToken -> !holdsUnexpiredTokenWithIssuer(resetToken, user))
                                        .flatMap(resetToken -> {
                                            // The document can belong to an older account with the same
                                            // email. Its request counter is not this account's counter.
                                            startRequestCounterForAnotherAccount(resetToken, user);
                                            // Track this request and check the per-account reset limit.
                                            // Anti-enumeration (CWE-204, GHSA-fvrq-g89c-fgg6): when a known
                                            // account is over its limit we must NOT surface a distinct 429 —
                                            // that would tell an unauthenticated caller the account exists.
                                            // Instead we complete the chain empty (skipping the token save and
                                            // email dispatch below) so thenReturn(true) emits the same generic
                                            // success returned for the unknown-user and under-limit cases.
                                            // Anti-spam: over the limit we deliberately do not issue a fresh
                                            // reset link or send another email; the request count is still
                                            // tracked so the limit keeps functioning.
                                            if (!isWithinResetLimit(resetToken)) {
                                                return Mono.empty();
                                            }
                                            issueToken(resetToken, user, token, null, null);
                                            return Mono.just(resetToken);
                                        });
                            });
                })
                // Another request saved a token for the account after this request read the document. That token
                // stays. This request sends no email, and the caller gets the same generic success.
                .flatMap(resetToken -> passwordResetTokenRepository
                        .save(resetToken)
                        .onErrorResume(UserServiceCEImpl::isConcurrentTokenSave, error -> {
                            log.warn(
                                    "Did not save the password reset token of user {}, because another request saved one first: {}",
                                    resetToken.getUserId(),
                                    error.getClass().getSimpleName());
                            return Mono.empty();
                        }))
                .flatMap(passwordResetToken -> {
                    String resetUrl =
                            buildPasswordResetUrl(resetUserPasswordDTO.getBaseUrl(), passwordResetToken, token);

                    return emailService.sendForgotPasswordEmail(email, resetUrl, resetUserPasswordDTO.getBaseUrl());
                })
                .thenReturn(true);
    }

    /**
     * Issues a reset token for the account and returns the link, without sending an email. The caller checks that
     * the administrator may do this and that the account is eligible.
     * <ul>
     *   <li>The account decides the type of the link. An enabled account gets a
     *       {@link AccountRecoveryLinkType#RECOVERY} link. An account that is not enabled gets an
     *       {@link AccountRecoveryLinkType#ACTIVATION} link.</li>
     *   <li>The link replaces any earlier link of the account.</li>
     *   <li>The forgot-password limit does not block this link, and this link does not count against it.</li>
     *   <li>The account is checked again when the link is used. See
     *       {@code checkAccountCanBeActivatedByPasswordReset}.</li>
     * </ul>
     *
     * @param issuedBy who generates the link: the user id of an instance administrator, or the marker of the
     *                 emergency command. It is required.
     */
    @Override
    public Mono<PasswordResetLink> createPasswordResetLink(User user, String baseUrl, String issuedBy) {
        AccountRecoveryLinkType linkType =
                user.isEnabled() ? AccountRecoveryLinkType.RECOVERY : AccountRecoveryLinkType.ACTIVATION;
        return createLinkWithIssuer(user, baseUrl, issuedBy, linkType);
    }

    /**
     * Issues a {@link AccountRecoveryLinkType#SSO_LOCAL_PASSWORD} link. The other rules are those of
     * {@link #createPasswordResetLink}. The issuer is always the emergency command, so no caller can issue this
     * type in the name of a user. When the link is used, {@code checkAccountCanBeActivatedByPasswordReset} checks
     * the issuer, and that the account is still an enabled instance administrator.
     */
    @Override
    public Mono<PasswordResetLink> createSsoLocalPasswordLink(User user, String baseUrl) {
        return createLinkWithIssuer(
                user,
                baseUrl,
                FieldName.ACCOUNT_RECOVERY_ISSUER_EMERGENCY_COMMAND,
                AccountRecoveryLinkType.SSO_LOCAL_PASSWORD);
    }

    private Mono<PasswordResetLink> createLinkWithIssuer(
            User user, String baseUrl, String issuedBy, AccountRecoveryLinkType linkType) {
        if (!StringUtils.hasText(issuedBy)) {
            return Mono.error(new AppsmithException(AppsmithError.INVALID_PARAMETER, FieldName.USER));
        }
        if (!StringUtils.hasText(baseUrl)) {
            return Mono.error(new AppsmithException(AppsmithError.INVALID_PARAMETER, FieldName.ORIGIN));
        }

        final String token = UUID.randomUUID().toString();

        return Mono.defer(() -> findOrNewPasswordResetToken(user))
                .flatMap(resetToken -> {
                    // After this link the document belongs to this account. So drop the request counter of an
                    // older account with the same email now, before the account id changes.
                    startRequestCounterForAnotherAccount(resetToken, user);
                    issueToken(resetToken, user, token, issuedBy, linkType);
                    return passwordResetTokenRepository.save(resetToken);
                })
                // Another request saved a token for the account between the read and the save. This link replaces
                // every earlier link, so read the document again and save.
                .retryWhen(Retry.max(CONCURRENT_TOKEN_SAVE_RETRIES)
                        .filter(UserServiceCEImpl::isConcurrentTokenSave)
                        .onRetryExhaustedThrow((spec, signal) -> signal.failure()))
                .map(resetToken -> new PasswordResetLink(
                        buildPasswordResetUrl(baseUrl, resetToken, token),
                        resetToken.getExpiresAt(),
                        resetToken.getLinkType()));
    }

    /**
     * Whether a save of a token document failed because another request saved a token for the same account first.
     * <ul>
     *   <li>{@link OptimisticLockingFailureException}: the document changed after this request read it.</li>
     *   <li>{@link DuplicateKeyException}: the account had no document, and both requests tried to create one.</li>
     * </ul>
     */
    private static boolean isConcurrentTokenSave(Throwable error) {
        return error instanceof OptimisticLockingFailureException || error instanceof DuplicateKeyException;
    }

    /**
     * Returns the token document of the account. An account that has none gets a new document that is not saved yet.
     */
    private Mono<PasswordResetToken> findOrNewPasswordResetToken(User user) {
        return passwordResetTokenRepository
                .findByEmailAndOrganizationId(user.getEmail(), user.getOrganizationId())
                .switchIfEmpty(Mono.defer(() -> {
                    PasswordResetToken passwordResetToken = new PasswordResetToken();
                    passwordResetToken.setEmail(user.getEmail());
                    passwordResetToken.setRequestCount(0);
                    passwordResetToken.setOrganizationId(user.getOrganizationId());
                    passwordResetToken.setFirstRequestTime(Instant.now());
                    return Mono.just(passwordResetToken);
                }));
    }

    /**
     * Writes a new token onto the token document. Every token is issued here, so each one gets a hash, an expiry,
     * the id of its account, its issuer and its link type. The creation time of the document is renewed. The request
     * counter is not changed.
     *
     * @param user     the account the token is for
     * @param issuedBy null for a forgot-password request, otherwise who issues the token
     * @param linkType null for a forgot-password request, otherwise what the link does
     */
    private void issueToken(
            PasswordResetToken resetToken, User user, String token, String issuedBy, AccountRecoveryLinkType linkType) {
        resetToken.setUserId(user.getId());
        resetToken.setTokenHash(passwordEncoder.encode(token));
        resetToken.setExpiresAt(Instant.now().plus(PASSWORD_RESET_TOKEN_LIFETIME));
        // The database deletes the document two days after its creation time. A document that is used again keeps
        // its old creation time, so the new token could be deleted before it expires. Start the two days again.
        resetToken.setCreatedAt(Instant.now());
        resetToken.setIssuedBy(issuedBy);
        resetToken.setLinkType(linkType);
    }

    /** Builds the reset link. The token and the link are credentials. Never write either to a log. */
    private static String buildPasswordResetUrl(String baseUrl, PasswordResetToken resetToken, String token) {
        List<NameValuePair> nameValuePairs = new ArrayList<>(2);
        nameValuePairs.add(new BasicNameValuePair("email", resetToken.getEmail()));
        nameValuePairs.add(new BasicNameValuePair("token", token));
        String urlParams = WWWFormCodec.format(nameValuePairs, StandardCharsets.UTF_8);
        return String.format(FORGOT_PASSWORD_CLIENT_URL_FORMAT, baseUrl, EncryptionHelper.encrypt(urlParams));
    }

    /**
     * Sets the request counter to zero when the token document was last used for another account. A document
     * from before tokens recorded their account has no account id, and keeps its counter.
     */
    private static void startRequestCounterForAnotherAccount(PasswordResetToken resetToken, User user) {
        if (resetToken.getUserId() != null && !resetToken.getUserId().equals(user.getId())) {
            resetToken.setRequestCount(0);
            resetToken.setFirstRequestTime(null);
        }
    }

    /**
     * A link from an instance administrator or from the emergency command has an issuer. A forgot-password token has
     * none. The issuer is a user id or the marker of the emergency command, so it is never used to find a user.
     */
    private static boolean hasIssuer(PasswordResetToken resetToken) {
        return resetToken.getIssuedBy() != null;
    }

    /**
     * Whether the token document holds a link with an issuer that still works for this account. The document is
     * found by email. So after an account was deleted and created again with the same email, the document can hold
     * a link of the older account. That link does not work for the new account, and it does not count here.
     */
    private static boolean holdsUnexpiredTokenWithIssuer(PasswordResetToken resetToken, User user) {
        return hasIssuer(resetToken) && !isExpired(resetToken) && Objects.equals(resetToken.getUserId(), user.getId());
    }

    /** A token with an issuer that was saved before the link type existed works as a recovery link. */
    private static AccountRecoveryLinkType linkTypeOf(PasswordResetToken resetToken) {
        return resetToken.getLinkType() == null ? AccountRecoveryLinkType.RECOVERY : resetToken.getLinkType();
    }

    /**
     * Tracks a password-reset request against the per-account limit (max 3 per rolling 24h window)
     * and reports whether the caller is still within that limit.
     * <p>
     * When under the limit the counter is incremented (and the window start stamped on the first
     * request); when the 24h window has elapsed the counter is reset and the request is allowed.
     * When the limit is exceeded within the window this returns {@code false} without mutating the
     * counter, so the limit keeps functioning across subsequent requests.
     * <p>
     * This intentionally no longer throws {@link AppsmithError#TOO_MANY_REQUESTS}: on the
     * unauthenticated forgot-password endpoint a distinct 429 would reveal that the account exists
     * (CWE-204). Callers treat {@code false} as "complete with the generic success response and send
     * no email" rather than surfacing a distinguishable error.
     *
     * @param resetToken {@link PasswordResetToken}
     * @return {@code true} if the request is within the limit and a reset email may be sent;
     *     {@code false} if the account is over its limit and no email should be sent
     */
    private boolean isWithinResetLimit(PasswordResetToken resetToken) {
        if (resetToken.getRequestCount() >= 3) {
            Duration duration = Duration.between(resetToken.getFirstRequestTime(), Instant.now());
            long l = duration.toHours();
            if (l >= 24) { // window elapsed: reset the counter and allow the request
                resetToken.setRequestCount(1);
                resetToken.setFirstRequestTime(Instant.now());
                return true;
            }
            // too many requests within the window: over the limit
            return false;
        }
        resetToken.setRequestCount(resetToken.getRequestCount() + 1);
        if (resetToken.getFirstRequestTime() == null) {
            resetToken.setFirstRequestTime(Instant.now());
        }
        return true;
    }

    private Boolean isEmailVerificationTokenValid(EmailVerificationToken emailVerificationToken) {
        Duration duration = Duration.between(emailVerificationToken.getTokenGeneratedAt(), Instant.now());
        long l = duration.toHours();
        if (l > 48) { // the token has expired
            return FALSE;
        }
        return TRUE;
    }

    /**
     * This function verifies if the password reset token and email match each other. Should be initiated after the
     * user has already initiated a password reset request via the 'Forgot Password' link. The tokens are stored in the
     * DB using BCrypt hash.
     *
     * @param encryptedToken The one-time token provided to the user for resetting the password
     * @return Publishes a boolean indicating whether the given token is valid for the given email address
     */
    @Override
    public Mono<Boolean> verifyPasswordResetToken(String encryptedToken) {
        EmailTokenDTO emailTokenDTO;
        try {
            emailTokenDTO = parseValueFromEncryptedToken(encryptedToken);
        } catch (ArrayIndexOutOfBoundsException | IllegalStateException e) {
            return Mono.error(new AppsmithException(AppsmithError.INVALID_PARAMETER, FieldName.TOKEN));
        }

        return organizationService
                .getCurrentUserOrganizationId()
                .flatMap(organizationId -> passwordResetTokenRepository.findByEmailAndOrganizationId(
                        emailTokenDTO.getEmail(), organizationId))
                .switchIfEmpty(Mono.error(new AppsmithException(AppsmithError.INVALID_PASSWORD_RESET)))
                .map(resetToken -> !isExpired(resetToken)
                        && this.passwordEncoder.matches(emailTokenDTO.getToken(), resetToken.getTokenHash()));
    }

    /**
     * A reset token works until its expiry. A token with no expiry was issued before the expiry was checked here,
     * and is treated as expired.
     */
    private static boolean isExpired(PasswordResetToken resetToken) {
        return resetToken.getExpiresAt() == null || !Instant.now().isBefore(resetToken.getExpiresAt());
    }

    /**
     * This function resets the password using the one-time token & email of the user.
     * This function can only be called via the forgot password route.
     *
     * @param encryptedToken The one-time token provided to the user for resetting the password
     * @param user           The user object that contains the email & password fields in order to save the new password for the user
     * @return
     */
    @Override
    public Mono<Boolean> resetPasswordAfterForgotPassword(String encryptedToken, User user) {
        EmailTokenDTO emailTokenDTO;
        try {
            emailTokenDTO = parseValueFromEncryptedToken(encryptedToken);
        } catch (ArrayIndexOutOfBoundsException | IllegalStateException e) {
            return Mono.error(new AppsmithException(AppsmithError.INVALID_PARAMETER, FieldName.TOKEN));
        }

        Mono<Organization> organizationMono = organizationService
                .getCurrentUserOrganization()
                .switchIfEmpty(Mono.error(new AppsmithException(AppsmithError.NO_RESOURCE_FOUND, USER, ORGANIZATION)))
                .cache();

        Mono<String> orgIdMono = organizationMono.map(Organization::getId);

        return organizationMono
                .flatMap(organization -> passwordResetTokenRepository.findByEmailAndOrganizationId(
                        emailTokenDTO.getEmail(), organization.getId()))
                .switchIfEmpty(Mono.error(new AppsmithException(AppsmithError.INVALID_PASSWORD_RESET)))
                .flatMap(resetToken -> {
                    if (!this.passwordEncoder.matches(emailTokenDTO.getToken(), resetToken.getTokenHash())) {
                        return Mono.error(new AppsmithException(AppsmithError.GENERIC_BAD_REQUEST, FieldName.TOKEN));
                    }
                    if (isExpired(resetToken)) {
                        return Mono.error(new AppsmithException(AppsmithError.INVALID_PASSWORD_RESET));
                    }
                    return orgIdMono
                            .flatMap(orgId -> repository.findByEmailAndOrganizationId(emailTokenDTO.getEmail(), orgId))
                            .switchIfEmpty(Mono.error(new AppsmithException(
                                    AppsmithError.NO_RESOURCE_FOUND, FieldName.USER, emailTokenDTO.getEmail())))
                            .flatMap(userFromDb -> checkAccountCanBeActivatedByPasswordReset(userFromDb, resetToken))
                            .zipWith(organizationMono)
                            .flatMap(
                                    tuple -> setPasswordWithResetToken(tuple.getT1(), tuple.getT2(), user, resetToken));
                });
    }

    /**
     * Sets the new password for a reset token that was already checked. The steps run in this order:
     * <ol>
     *   <li>Check the new password against the password policy. A refused password leaves the token usable.</li>
     *   <li>Use up the token, if it has not expired in the meantime. Of two requests that present the same token,
     *       only one gets past this step.</li>
     *   <li>Save the new password, and enable the account, in one write that applies only while the account is not
     *       blocked. A block set after the account was read stays, and the reset is refused.</li>
     *   <li>Record a used recovery link.</li>
     *   <li>End the other sessions of the account. The reset reports success only after this is done.</li>
     * </ol>
     */
    private Mono<Boolean> setPasswordWithResetToken(
            User userFromDb, Organization organization, User newPasswordHolder, PasswordResetToken resetToken) {
        OrganizationConfiguration organizationConfiguration = organization.getOrganizationConfiguration();
        boolean isStrongPasswordPolicyEnabled = organizationConfiguration != null
                && Boolean.TRUE.equals(organizationConfiguration.getIsStrongPasswordPolicyEnabled());

        if (!validateUserPassword(newPasswordHolder.getPassword(), isStrongPasswordPolicyEnabled)) {
            return isStrongPasswordPolicyEnabled
                    ? Mono.error(new AppsmithException(
                            AppsmithError.INSUFFICIENT_PASSWORD_STRENGTH,
                            LOGIN_PASSWORD_MIN_LENGTH,
                            LOGIN_PASSWORD_MAX_LENGTH))
                    : Mono.error(new AppsmithException(
                            AppsmithError.INVALID_PASSWORD_LENGTH,
                            LOGIN_PASSWORD_MIN_LENGTH,
                            LOGIN_PASSWORD_MAX_LENGTH));
        }

        userFromDb.setPasswordResetInitiated(false);
        userFromDb.setPassword(passwordEncoder.encode(newPasswordHolder.getPassword()));

        // A person who was invited sets their first password with a reset link. That also activates the account.
        userFromDb.setIsEnabled(true);

        return passwordResetTokenRepository
                .deleteByIdAndTokenHashAndExpiresAtAfter(resetToken.getId(), resetToken.getTokenHash(), Instant.now())
                .filter(deletedCount -> deletedCount == 1)
                .switchIfEmpty(Mono.error(new AppsmithException(AppsmithError.INVALID_PASSWORD_RESET)))
                .then(Mono.defer(() -> repository.updateUnlessBlocked(
                        userFromDb.getId(),
                        Bridge.update()
                                .set(User.Fields.passwordResetInitiated, false)
                                .set(User.Fields.password, userFromDb.getPassword())
                                .set(User.Fields.isEnabled, true))))
                .flatMap(updated -> {
                    if (!TRUE.equals(updated)) {
                        log.warn("Password reset refused: user {} is blocked", userFromDb.getId());
                        return Mono.error(new AppsmithException(AppsmithError.INVALID_PASSWORD_RESET));
                    }
                    return Mono.just(userFromDb);
                })
                // The password is changed now. A used link from an administrator is recorded here, before the
                // sessions end, so the record exists even when a later step fails.
                .flatMap(savedUser -> hasIssuer(resetToken)
                        ? recordAccountRecoveryCompleted(savedUser, resetToken).thenReturn(savedUser)
                        : Mono.just(savedUser))
                .flatMap(savedUser -> sessionUserService
                        .logoutAllSessions(savedUser.getEmail())
                        .onErrorMap(error -> {
                            // The password is already changed here. The error tells the caller that sessions
                            // opened with the old password may still be active.
                            log.error(
                                    "Could not end the sessions of user {} after a password reset",
                                    savedUser.getId(),
                                    error);
                            return new AppsmithException(AppsmithError.INTERNAL_SERVER_ERROR);
                        })
                        .thenReturn(savedUser))
                .doOnSuccess(savedUser ->
                        // Clearing the login attempt counter is best effort. It does not decide the result.
                        rateLimitService
                                .resetCounter(RateLimitConstants.BUCKET_KEY_FOR_LOGIN_API, savedUser.getEmail())
                                .subscribeOn(Schedulers.boundedElastic())
                                .subscribe(
                                        counterWasReset -> {},
                                        error -> log.warn(
                                                "Could not reset the login attempt counter of user {}",
                                                savedUser.getId(),
                                                error)))
                .thenReturn(true);
    }

    /**
     * Records that a link from an instance administrator was used.
     * <ul>
     *   <li>The log line is the record that is always written. It holds user ids and the link type only.</li>
     *   <li>The analytics event is best effort. The password is already changed here, so a failure of the event
     *       is logged and the reset still reports success.</li>
     *   <li>{@code AnalyticsService.sendObjectEvent} sends the analytics event only when a user is signed in. A
     *       person who uses a link is usually signed out. Then the event is not sent, and in CE the log line is
     *       the only record.</li>
     *   <li>In EE, the same call also writes the audit log entry, when the audit log is on. That entry is written
     *       also when nobody is signed in.</li>
     * </ul>
     */
    private Mono<Void> recordAccountRecoveryCompleted(User savedUser, PasswordResetToken resetToken) {
        String issuedBy = resetToken.getIssuedBy();
        String linkType = linkTypeOf(resetToken).name();
        log.info(
                "Account recovery link used for user {}. Link type: {}. The link was issued by {}",
                savedUser.getId(),
                linkType,
                issuedBy);
        return Mono.defer(() -> analyticsService.sendObjectEvent(
                        AnalyticsEvents.ACCOUNT_RECOVERY_COMPLETED,
                        savedUser,
                        Map.of(
                                FieldName.ACCOUNT_RECOVERY_ISSUED_BY,
                                issuedBy,
                                FieldName.ACCOUNT_RECOVERY_LINK_TYPE,
                                linkType)))
                .onErrorResume(error -> {
                    log.warn("Could not record the completed account recovery of user {}", savedUser.getId(), error);
                    return Mono.empty();
                })
                .then();
    }

    /**
     * A password reset also activates an account that is not yet enabled. The rules are:
     * <ul>
     *   <li>A blocked account is refused, whatever the link type ({@link User#isBlocked()}).</li>
     *   <li>A system-generated account is never activated.</li>
     *   <li>A token works only for the account it was issued for. An account that was deleted and created again
     *       with the same email is another account.</li>
     *   <li>A token from the emergency command works only while the account is an instance administrator,
     *       whatever its link type.</li>
     *   <li>A token with an issuer works only while the account signs in with a password. The issuer is an
     *       instance administrator or the emergency command. The account is checked again here because it can
     *       change after the token was issued.
     *       <ul>
     *         <li>The one exception is an {@link AccountRecoveryLinkType#SSO_LOCAL_PASSWORD} token, which only the
     *             emergency command issues. It is refused when its issuer is not the emergency command. It
     *             works for an account that signs in with single sign-on, and only while that account is enabled
     *             and is an instance administrator. The password is set and the
     *             sign-in source of the account stays as it is.</li>
     *         <li>A recovery token never activates an account. It only resets the password of an account that is
     *             enabled.</li>
     *         <li>An activation token never resets the password of an account that is enabled. It only activates
     *             an account that is not enabled, and only when signup is allowed for it.</li>
     *       </ul>
     *   </li>
     *   <li>A token from a forgot-password request activates an account that is not yet enabled only when signup
     *       is allowed for it.</li>
     * </ul>
     * In EE, the signup check also checks that a seat is free.
     */
    private Mono<User> checkAccountCanBeActivatedByPasswordReset(User userFromDb, PasswordResetToken resetToken) {
        if (userFromDb.isBlocked()) {
            log.warn("Password reset refused: user {} is blocked", userFromDb.getId());
            return Mono.error(new AppsmithException(AppsmithError.INVALID_PASSWORD_RESET));
        }
        if (TRUE.equals(userFromDb.getIsSystemGenerated())
                || !Objects.equals(userFromDb.getId(), resetToken.getUserId())) {
            return Mono.error(new AppsmithException(AppsmithError.INVALID_PASSWORD_RESET));
        }
        Mono<User> accountMono = Mono.just(userFromDb);
        if (hasIssuer(resetToken)) {
            AccountRecoveryLinkType linkType = linkTypeOf(resetToken);
            if (AccountRecoveryLinkType.SSO_LOCAL_PASSWORD.equals(linkType)) {
                return checkSsoLocalPasswordTokenCanBeUsed(userFromDb, resetToken);
            }
            boolean isActivation = AccountRecoveryLinkType.ACTIVATION.equals(linkType);
            // A recovery token needs an enabled account. An activation token needs one that is not enabled.
            if (!LoginSource.FORM.equals(userFromDb.getSource()) || userFromDb.isEnabled() == isActivation) {
                return Mono.error(new AppsmithException(AppsmithError.INVALID_PASSWORD_RESET));
            }
            if (FieldName.ACCOUNT_RECOVERY_ISSUER_EMERGENCY_COMMAND.equals(resetToken.getIssuedBy())) {
                accountMono = requireInstanceAdministrator(userFromDb);
            }
        }
        return accountMono.flatMap(account -> {
            if (account.isEnabled()) {
                return Mono.just(account);
            }
            return isSignupAllowed(account).flatMap(isSignupAllowed -> {
                if (TRUE.equals(isSignupAllowed)) {
                    return Mono.just(account);
                }
                return Mono.error(new AppsmithException(AppsmithError.SIGNUP_DISABLED, account.getUsername()));
            });
        });
    }

    /**
     * The check for a {@link AccountRecoveryLinkType#SSO_LOCAL_PASSWORD} token.
     * <ul>
     *   <li>Only the emergency command issues this type. A token of this type with another issuer is refused.</li>
     *   <li>The account can change after the token was issued. So the token works only while the account is
     *       enabled and is an instance administrator.</li>
     *   <li>A failed or empty administrator check refuses the token.</li>
     * </ul>
     */
    private Mono<User> checkSsoLocalPasswordTokenCanBeUsed(User userFromDb, PasswordResetToken resetToken) {
        if (!FieldName.ACCOUNT_RECOVERY_ISSUER_EMERGENCY_COMMAND.equals(resetToken.getIssuedBy())
                || !userFromDb.isEnabled()) {
            return Mono.error(new AppsmithException(AppsmithError.INVALID_PASSWORD_RESET));
        }
        return requireInstanceAdministrator(userFromDb);
    }

    /** Refuses the token when the account is not an instance administrator, or when that check fails or is empty. */
    private Mono<User> requireInstanceAdministrator(User userFromDb) {
        return userUtils
                .isSuperUser(userFromDb)
                .filter(TRUE::equals)
                .switchIfEmpty(Mono.error(new AppsmithException(AppsmithError.INVALID_PASSWORD_RESET)))
                .thenReturn(userFromDb);
    }

    @Override
    public Mono<User> create(User user) {
        // This is the path that is taken when a new user signs up on its own
        return createUser(user).map(UserSignupDTO::getUser);
    }

    @Override
    public Mono<User> userCreate(User user, boolean isAdminUser) {
        // It is assumed here that the user's password has already been encoded.

        user.setEmail(EmailNormalizer.normalizeEmail(user.getEmail()));

        Mono<User> userWithOrgMono =
                Mono.just(user).flatMap(this::setOrganizationIdForUser).cache();
        // Save the new user
        return userWithOrgMono
                .flatMap(this::validateObject)
                .flatMap(repository::save)
                .flatMap(this::addUserPoliciesAndSaveToRepo)
                .flatMap(crudUser -> {
                    if (isAdminUser) {
                        return userUtils
                                .makeInstanceAdministrator(List.of(crudUser))
                                .then(Mono.just(crudUser));
                    }
                    return Mono.just(crudUser);
                })
                // The user is identified to analytics on their first login (AuthenticationSuccessHandlerCE), not
                // here: users created by invites or provisioning may never sign in, and each identify call makes
                // them a tracked user.
                .then(userWithOrgMono.flatMap(userWithOrg ->
                        repository.findByEmailAndOrganizationId(user.getUsername(), userWithOrg.getOrganizationId())));
    }

    private Mono<User> addUserPoliciesAndSaveToRepo(User user) {
        return userPoliciesComputeHelper.addPoliciesToUser(user).flatMap(repository::save);
    }

    protected Mono<Boolean> isSignupAllowed(User user) {
        return Mono.just(TRUE);
    }

    /**
     * Checks if a workspace should be created for a user during signup.
     * This method can be overridden in EE to add checks for multi-org settings.
     *
     * @param user The user for whom to check workspace creation
     * @return Mono<Boolean> true if workspace should be created, false otherwise
     */
    protected Mono<Boolean> shouldCreateWorkspaceForUser(User user) {
        // In CE, always create workspace
        return Mono.just(TRUE);
    }

    @Override
    public Mono<UserSignupDTO> createUser(User user) {
        // Only encode the password if it's a form signup. For OAuth signups, we don't need password
        if (LoginSource.FORM.equals(user.getSource())) {
            if (user.getPassword() == null || user.getPassword().isBlank()) {
                return Mono.error(new AppsmithException(AppsmithError.INVALID_CREDENTIALS));
            }
            user.setPassword(passwordEncoder.encode(user.getPassword()));
        }

        // If the user doesn't exist, create the user. If the user exists, refuse the signup
        return organizationService
                .getCurrentUserOrganizationId()
                .flatMap(organizationId -> {
                    return repository.findFirstByEmailIgnoreCaseAndOrganizationIdOrderByCreatedAtDesc(
                            user.getUsername(), organizationId);
                })
                // Signup creates an account only for an email that has none. An account that already exists is
                // activated by the password reset link or by single sign-on. The one exception is the first
                // account of an instance, see activateConfiguredAdminOnInstanceWithNoActiveAccount.
                .flatMap(savedUser -> activateConfiguredAdminOnInstanceWithNoActiveAccount(savedUser, user))
                .switchIfEmpty(Mono.defer(() -> {
                    return signupIfAllowed(user)
                            .flatMap(savedUser -> {
                                final UserSignupDTO userSignupDTO = new UserSignupDTO();
                                userSignupDTO.setUser(savedUser);

                                // Check if we should create a workspace for this user
                                return shouldCreateWorkspaceForUser(savedUser).flatMap(shouldCreateWorkspace -> {
                                    if (Boolean.TRUE.equals(shouldCreateWorkspace)) {
                                        // Create workspace as normal
                                        return workspaceService
                                                .createDefault(new Workspace(), savedUser)
                                                .elapsed()
                                                .map(pair -> {
                                                    log.debug(
                                                            "UserServiceCEImpl::Time taken to create default workspace: {} ms",
                                                            pair.getT1());
                                                    return pair.getT2();
                                                })
                                                .map(workspace -> {
                                                    log.debug(
                                                            "Created blank default workspace for user '{}'.",
                                                            savedUser.getEmail());
                                                    userSignupDTO.setDefaultWorkspaceId(workspace.getId());
                                                    return userSignupDTO;
                                                })
                                                .onErrorResume(e -> {
                                                    log.debug(
                                                            "Error creating default workspace for user '{}'.",
                                                            savedUser.getEmail(),
                                                            e);
                                                    return Mono.just(userSignupDTO);
                                                });
                                    } else {
                                        // Skip workspace creation
                                        log.debug("Skipping workspace creation for user: {}", savedUser.getEmail());
                                        return Mono.just(userSignupDTO);
                                    }
                                });
                            })
                            .flatMap(userSignupDTO -> findByEmail(
                                            userSignupDTO.getUser().getEmail())
                                    .map(user1 -> {
                                        userSignupDTO.setUser(user1);
                                        return userSignupDTO;
                                    }))
                            .elapsed()
                            .map(pair -> {
                                log.debug("UserServiceCEImpl::Time taken to find created user: {} ms", pair.getT1());
                                return pair.getT2();
                            });
                }));
    }

    /**
     * An operator can name the admin emails in the instance configuration before anyone has joined. The instance
     * then holds an account for each of those emails that is not enabled, and no account that is. Signup with one
     * of those emails activates that account, so the operator can reach a new instance that has no mail and no
     * single sign-on. As soon as one person has an active account, signup refuses every email that has an account.
     */
    private Mono<UserSignupDTO> activateConfiguredAdminOnInstanceWithNoActiveAccount(
            User savedUser, User signupRequest) {
        Mono<UserSignupDTO> refusal =
                Mono.error(new AppsmithException(AppsmithError.USER_ALREADY_EXISTS_SIGNUP, savedUser.getUsername()));

        if (savedUser.isEnabled()
                || savedUser.isBlocked()
                || TRUE.equals(savedUser.getIsSystemGenerated())
                || !isConfiguredAdminEmail(savedUser.getEmail())) {
            return refusal;
        }

        return repository.hasNoActivatedUser().flatMap(hasNoActivatedUser -> {
            if (!TRUE.equals(hasNoActivatedUser)) {
                return refusal;
            }
            return isSignupAllowed(signupRequest).flatMap(isSignupAllowed -> {
                if (!TRUE.equals(isSignupAllowed)) {
                    return Mono.error(
                            new AppsmithException(AppsmithError.SIGNUP_DISABLED, signupRequest.getUsername()));
                }
                // Only one signup can enable the account. A signup that finds it already enabled is refused.
                return repository
                        .activatePendingAccount(
                                savedUser.getId(), signupRequest.getPassword(), signupRequest.getSource())
                        .flatMap(activated -> {
                            if (!TRUE.equals(activated)) {
                                return refusal;
                            }
                            return repository
                                    .findById(savedUser.getId())
                                    .map(updatedUser -> {
                                        UserSignupDTO userSignupDTO = new UserSignupDTO();
                                        userSignupDTO.setUser(updatedUser);
                                        return userSignupDTO;
                                    })
                                    .switchIfEmpty(refusal);
                        });
            });
        });
    }

    /** Whether the email is one of the configured admin emails, whatever case the operator typed. */
    private boolean isConfiguredAdminEmail(String email) {
        return commonConfig.getAdminEmails().stream().anyMatch(adminEmail -> adminEmail.equalsIgnoreCase(email));
    }

    /**
     * Sets the organization ID for a new user during signup.
     *
     * @param user User object for which to set the organization ID
     * @return Mono<User> with organization ID set
     */
    protected Mono<User> setOrganizationIdForUser(User user) {
        if (user.getOrganizationId() == null) {
            return organizationService.getCurrentUserOrganizationId().map(organizationId -> {
                user.setOrganizationId(organizationId);
                return user;
            });
        }
        return Mono.just(user);
    }

    /**
     * This function creates a new user in the system. Primarily used by new users signing up for the first time on the
     * platform. This flow also ensures that a default workspace name is created for the user. The new user is then
     * given admin permissions to the default workspace.
     * <p>
     * For new user invite flow, please {@link com.appsmith.server.solutions.UserAndAccessManagementService#inviteUsers(InviteUsersDTO, String)}
     *
     * @param user User object representing the user to be created/enabled.
     * @return Publishes the user object, after having been saved.
     */
    @Override
    public Mono<User> signupIfAllowed(User user) {
        Mono<Boolean> isAdminUserMono;

        if (!commonConfig.getAdminEmails().contains(user.getEmail())) {
            // If this is not an admin email address, only then do we check if signup should be allowed or not. Being an
            // explicitly set admin email address trumps all everything and signup for this email can never be disabled.
            isAdminUserMono = organizationService.getCurrentUserOrganization().handle((organization, sink) -> {
                OrganizationConfiguration organizationConfiguration =
                        organization.getOrganizationConfiguration() == null
                                ? new OrganizationConfiguration()
                                : organization.getOrganizationConfiguration();
                // The setup page creates the first account while signup may already be off. It checks that the instance
                // has no account before it sets this key.
                final boolean isFirstAccountSetup =
                        TRUE.equals(sink.contextView().getOrDefault(FIRST_ACCOUNT_SETUP_CONTEXT_KEY, FALSE));
                if (!isFirstAccountSetup && organizationConfiguration.refusesSignupFrom(user.getSource())) {
                    // Signup is off for this sign-in source: form signup, or single sign-on. Reject.
                    throw new AppsmithException(AppsmithError.SIGNUP_DISABLED, user.getUsername());
                }
                final List<String> allowedDomains = user.getSource() == LoginSource.FORM
                        ? commonConfig.getAllowedDomains()
                        : commonConfig.getOauthAllowedDomains();
                if (!CollectionUtils.isEmpty(allowedDomains)
                        && StringUtils.hasText(user.getEmail())
                        && user.getEmail().contains("@")
                        && !allowedDomains.contains(user.getEmail().split("@")[1])) {
                    // There is an explicit whitelist of email address domains that should be allowed. If the new email
                    // is
                    // of a different domain, reject.
                    throw new AppsmithException(AppsmithError.SIGNUP_DISABLED, user.getUsername());
                }
                sink.next(FALSE);
            });
        } else {
            isAdminUserMono = Mono.just(true);
        }

        // No special configurations found, allow signup for the new user.
        return setOrganizationIdForUser(user)
                .zipWhen(userWithOrgId -> isAdminUserMono)
                .flatMap(tuple2 -> userCreate(tuple2.getT1(), tuple2.getT2()))
                .elapsed()
                .map(pair -> {
                    log.debug("UserServiceCEImpl::Time taken for create user: {} ms", pair.getT1());
                    return pair.getT2();
                });
    }

    @Override
    public Mono<User> update(String id, User userUpdate) {
        Mono<User> userFromRepository = repository
                .findById(id, MANAGE_USERS)
                .switchIfEmpty(Mono.error(new AppsmithException(AppsmithError.NO_RESOURCE_FOUND, FieldName.USER, id)));

        return userFromRepository.flatMap(existingUser -> this.update(existingUser, userUpdate));
    }

    /**
     * Method to update user without ACL permission. This will be used internally to update the user
     *
     * @param id     UserId which needs to be updated
     * @param update User object
     * @return Updated user
     */
    @Override
    public Mono<User> updateWithoutPermission(String id, User update) {
        Mono<User> userFromRepository = repository
                .findById(id)
                .switchIfEmpty(Mono.error(new AppsmithException(AppsmithError.NO_RESOURCE_FOUND, FieldName.USER, id)));

        return userFromRepository.flatMap(existingUser -> this.update(existingUser, update));
    }

    @Override
    public Mono<Integer> updateWithoutPermission(String id, UpdateDefinition updateObj) {
        Mono<User> userFromRepository = repository
                .findById(id)
                .switchIfEmpty(Mono.error(new AppsmithException(AppsmithError.NO_RESOURCE_FOUND, FieldName.USER, id)));

        return userFromRepository.flatMap(existingUser -> repository.updateById(id, updateObj));
    }

    private Mono<User> update(User existingUser, User userUpdate) {

        // The password is being updated. Hash it first and then store it
        if (userUpdate.getPassword() != null) {
            userUpdate.setPassword(passwordEncoder.encode(userUpdate.getPassword()));
        }

        return repository.updateById(existingUser.getId(), userUpdate, null);
    }

    private boolean validateName(String name) {
        /*
           Regex allows for Accented characters and alphanumeric with some special characters dot (.), apostrophe ('),
           hyphen (-) and spaces
        */
        return ALLOWED_ACCENTED_CHARACTERS_PATTERN.matcher(name).matches();
    }

    @Override
    public Mono<User> updateCurrentUser(final UserUpdateDTO allUpdates, ServerWebExchange exchange) {
        List<Mono<Void>> monos = new ArrayList<>();

        Mono<User> updatedUserMono;
        Mono<UserData> updatedUserDataMono;

        if (allUpdates.hasUserUpdates()) {
            String inputName = allUpdates.getName();
            boolean isValidName = validateName(inputName);
            if (!isValidName) {
                return Mono.error(new AppsmithException(AppsmithError.INVALID_PARAMETER, FieldName.NAME));
            }
            // The write names its fields. An update built from a new User would also write the defaults of that
            // object, such as the sign-in method, over the account.
            updatedUserMono = sessionUserService
                    .getCurrentUser()
                    .flatMap(user -> updateWithoutPermission(
                                    user.getId(),
                                    Bridge.update()
                                            .set(User.Fields.name, inputName)
                                            .set(User.Fields.updatedAt, Instant.now()))
                            .then(
                                    exchange == null
                                            ? findByEmail(user.getEmail())
                                            : sessionUserService.refreshCurrentUser(exchange)))
                    .cache();
            monos.add(updatedUserMono.then());
        } else {
            updatedUserMono = sessionUserService.getCurrentUser().flatMap(user -> findByEmail(user.getEmail()));
        }

        if (allUpdates.hasUserDataUpdates()) {
            final UserData updates = new UserData();
            if (StringUtils.hasLength(allUpdates.getProficiency())) {
                updates.setProficiency(allUpdates.getProficiency());
            }
            if (StringUtils.hasLength(allUpdates.getUseCase())) {
                updates.setUseCase(allUpdates.getUseCase());
            }
            if (allUpdates.getIsIntercomConsentGiven()) {
                updates.setIsIntercomConsentGiven(true);
            }
            updatedUserDataMono = userDataService.updateForCurrentUser(updates).cache();
            monos.add(updatedUserDataMono.then());
        } else {
            updatedUserDataMono = userDataService.getForCurrentUser();
        }

        return Mono.whenDelayError(monos)
                .then(Mono.zip(updatedUserMono, updatedUserDataMono))
                .flatMap(tuple -> {
                    final User user = tuple.getT1();
                    final UserData userData = tuple.getT2();
                    return analyticsService.identifyUser(user, userData).thenReturn(user);
                });
    }

    @Override
    public Mono<Boolean> isUsersEmpty() {
        return repository.isUsersEmpty();
    }

    @Override
    public Mono<Boolean> claimSuperUserCreationSlot() {
        return repository.claimSuperUserCreationSlot();
    }

    @Override
    public Mono<Void> releaseSuperUserCreationSlot() {
        return repository.releaseSuperUserCreationSlot();
    }

    @Override
    public Mono<UserProfileDTO> buildUserProfileDTO(User user) {

        Mono<User> userFromDbMono = findByEmail(user.getEmail()).cache();

        Mono<Boolean> isSuperUserMono =
                userFromDbMono.flatMap(userUtils::isSuperUser).defaultIfEmpty(false);

        return Mono.zip(
                        isUsersEmpty(),
                        userFromDbMono,
                        userDataService.getForCurrentUser().defaultIfEmpty(new UserData()),
                        isSuperUserMono)
                .flatMap(tuple -> {
                    final boolean isUsersEmpty = Boolean.TRUE.equals(tuple.getT1());
                    final User userFromDb = tuple.getT2();
                    final UserData userData = tuple.getT3();
                    Boolean isSuperUser = tuple.getT4();

                    final UserProfileDTO profile = new UserProfileDTO();

                    profile.setEmail(userFromDb.getEmail());
                    profile.setWorkspaceIds(userFromDb.getWorkspaceIds());
                    profile.setOrganizationId(userFromDb.getOrganizationId());
                    profile.setUsername(userFromDb.getUsername());
                    profile.setName(userFromDb.getName());
                    profile.setGender(userFromDb.getGender());
                    profile.setIsEmptyInstance(isUsersEmpty);
                    profile.setIsAnonymous(userFromDb.isAnonymous());
                    profile.setIsEnabled(userFromDb.isEnabled());
                    profile.setUseCase(userData.getUseCase());
                    profile.setPhotoId(userData.getProfilePhotoAssetId());
                    profile.setEnableTelemetry(!commonConfig.getIsTelemetryDisabled());
                    // Intercom consent is defaulted to true on cloud hosting
                    profile.setIsIntercomConsentGiven(
                            commonConfig.getIsCloudHosting() ? true : userData.getIsIntercomConsentGiven());
                    profile.setIsSuperUser(isSuperUser);
                    profile.setIsConfigurable(!StringUtils.isEmpty(commonConfig.getEnvFilePath()));
                    // The Pylon chat identity-verification hash is computed by Cloud Services (which holds the
                    // secret) and cached per user. If it is unavailable the profile is still returned, just without
                    // a verified chat session.
                    return cacheablePylonHelper
                            .getEmailHash(userFromDb)
                            .doOnNext(profile::setEmailVerificationHash)
                            .then(Mono.defer(() -> setRolesAndGroups(profile, userFromDb)));
                });
    }

    protected Mono<UserProfileDTO> setRolesAndGroups(UserProfileDTO profile, User user) {
        return pacConfigurationService.setRolesAndGroups(profile, user, true);
    }

    private EmailTokenDTO parseValueFromEncryptedToken(String encryptedToken) {
        String decryptString = EncryptionHelper.decrypt(encryptedToken);
        List<NameValuePair> nameValuePairs = WWWFormCodec.parse(decryptString, StandardCharsets.UTF_8);
        Map<String, String> params = new HashMap<>();

        for (NameValuePair nameValuePair : nameValuePairs) {
            params.put(nameValuePair.getName(), nameValuePair.getValue());
        }
        return new EmailTokenDTO(params.get("email"), params.get("token"));
    }

    @Override
    public Flux<User> getAllByEmails(Set<String> emails, AclPermission permission) {
        return organizationService
                .getCurrentUserOrganizationId()
                .flatMapMany(organizationId -> repository.findAllByEmailInAndOrganizationId(emails, organizationId));
    }

    @Override
    public Mono<Boolean> resendEmailVerification(
            ResendEmailVerificationDTO resendEmailVerificationDTO, String redirectUrl) {

        if (resendEmailVerificationDTO.getEmail() == null
                || resendEmailVerificationDTO.getEmail().isBlank()) {
            return Mono.error(new AppsmithException(AppsmithError.INVALID_PARAMETER, FieldName.EMAIL));
        }

        if (resendEmailVerificationDTO.getBaseUrl() == null
                || resendEmailVerificationDTO.getBaseUrl().isBlank()) {
            return Mono.error(new AppsmithException(AppsmithError.INVALID_PARAMETER, FieldName.ORIGIN));
        }

        // Resolve the secure base URL through the trusted resolver. When APPSMITH_BASE_URL is unset
        // (and the insecure compatibility flag is off) the resolver returns Mono.empty(), causing
        // this entire chain to complete without dispatching email. See GHSA-j9gf-vw2f-9hrw.
        return secureBaseUrlResolver
                .resolveSecureBaseUrl(resendEmailVerificationDTO.getBaseUrl())
                .flatMap(secureBaseUrl -> {
                    resendEmailVerificationDTO.setBaseUrl(secureBaseUrl);
                    String email = resendEmailVerificationDTO.getEmail();
                    return processResendEmailVerification(email, resendEmailVerificationDTO, redirectUrl);
                });
    }

    private Mono<Boolean> processResendEmailVerification(
            String email, ResendEmailVerificationDTO resendEmailVerificationDTO, String redirectUrl) {

        // Create a random token to be sent out.
        final String token = UUID.randomUUID().toString();

        // Check if the user exists in our DB. If not, we will not send the email verification link to the user
        Mono<User> userMono = organizationService
                .getCurrentUserOrganizationId()
                .flatMap(organizationId -> repository
                        .findByEmailAndOrganizationId(email, organizationId)
                        .switchIfEmpty(repository.findFirstByEmailIgnoreCaseAndOrganizationIdOrderByCreatedAtDesc(
                                email, organizationId)))
                .cache();

        // Verification-email dispatch chain. Anti-enumeration (CWE-204): the unknown-email,
        // already-verified and verification-not-enabled branches all complete empty instead of throwing a
        // distinct error (previously 404 / 400), so the thenReturn(true) at the end emits the same generic
        // success (HTTP 200, {"data": true}) for every case and no email is dispatched. An unauthenticated
        // caller therefore cannot tell whether the address is registered, already verified, or whether
        // verification is enabled at the instance level.
        Mono<Boolean> dispatchMono = userMono.flatMap(user -> {
                    if (TRUE.equals(user.getEmailVerified())) {
                        // Already verified: send no email, but keep the response indistinguishable.
                        return Mono.<EmailVerificationToken>empty();
                    }
                    return instanceVariablesHelper.isEmailVerificationEnabled().flatMap(emailVerificationEnabled -> {
                        // Email verification not enabled at instance level: send no email, response unchanged.
                        if (!TRUE.equals(emailVerificationEnabled)) {
                            return Mono.<EmailVerificationToken>empty();
                        }
                        return emailVerificationTokenRepository
                                .findByEmail(user.getEmail())
                                .switchIfEmpty(Mono.defer(() -> {
                                    // No existing email verification request
                                    EmailVerificationToken emailVerificationToken = new EmailVerificationToken();
                                    emailVerificationToken.setEmail(user.getEmail());
                                    emailVerificationToken.setTokenGeneratedAt(Instant.now());
                                    emailVerificationToken.setTokenHash(passwordEncoder.encode(token));
                                    emailVerificationToken.setOrganizationId(user.getOrganizationId());
                                    return Mono.just(emailVerificationToken);
                                }))
                                .map(emailVerificationToken -> {
                                    // generate new token and update in db
                                    emailVerificationToken.setTokenHash(passwordEncoder.encode(token));
                                    emailVerificationToken.setTokenGeneratedAt(Instant.now());
                                    emailVerificationToken.setOrganizationId(user.getOrganizationId());
                                    return emailVerificationToken;
                                });
                    });
                })
                .flatMap(emailVerificationTokenRepository::save)
                .zipWith(userMono)
                .flatMap(tuple -> {
                    EmailVerificationToken emailVerificationToken = tuple.getT1();
                    User user = tuple.getT2();
                    List<NameValuePair> nameValuePairs = new ArrayList<>(3);
                    nameValuePairs.add(new BasicNameValuePair("email", emailVerificationToken.getEmail()));
                    nameValuePairs.add(new BasicNameValuePair("token", token));
                    nameValuePairs.add(
                            new BasicNameValuePair("organizationId", emailVerificationToken.getOrganizationId()));
                    String urlParams = WWWFormCodec.format(nameValuePairs, StandardCharsets.UTF_8);
                    String redirectUrlCopy = redirectUrl;
                    if (redirectUrlCopy == null) {
                        redirectUrlCopy = String.format("%s/applications", resendEmailVerificationDTO.getBaseUrl());
                    }
                    String verificationUrl = String.format(
                            EMAIL_VERIFICATION_CLIENT_URL_FORMAT,
                            resendEmailVerificationDTO.getBaseUrl(),
                            EncryptionHelper.encrypt(urlParams),
                            URLEncoder.encode(emailVerificationToken.getEmail(), StandardCharsets.UTF_8),
                            emailVerificationToken.getOrganizationId(),
                            redirectUrlCopy);

                    return emailService.sendEmailVerificationEmail(
                            user, verificationUrl, resendEmailVerificationDTO.getBaseUrl());
                })
                .thenReturn(true);

        // Per-email rate limit (anti-abuse). Applied uniformly on the submitted address so behaviour does
        // not vary by account existence. Over the limit we skip dispatch and still return the same generic
        // success — surfacing a distinct 429 here would re-introduce an enumeration oracle on this
        // unauthenticated endpoint.
        return rateLimitService
                .tryIncreaseCounter(
                        RateLimitConstants.BUCKET_KEY_FOR_RESEND_EMAIL_VERIFICATION_API, email.toLowerCase())
                .flatMap(withinLimit -> TRUE.equals(withinLimit) ? dispatchMono : Mono.just(true))
                // Fail open: if the limiter itself errors (e.g. Redis is unreachable), do not block a
                // legitimate verification email. This runs the same dispatch path regardless of account
                // state, so it does not reintroduce an enumeration oracle.
                .onErrorResume(error -> {
                    log.error("Resend email verification rate limiter errored; failing open.", error);
                    return dispatchMono;
                });
    }

    private String getEmailVerificationErrorRedirectUrl(AppsmithError appsmithError, String userEmail, Object... args) {
        String appErrorCode = appsmithError.getAppErrorCode();
        String errorMessage = appsmithError.getMessage(args);
        errorMessage = errorMessage.replace(" ", "-").replace(".", "");
        return String.format(
                EMAIL_VERIFICATION_ERROR_URL_FORMAT,
                appErrorCode,
                errorMessage,
                URLEncoder.encode(userEmail, StandardCharsets.UTF_8));
    }

    @Override
    public Mono<Void> verifyEmailVerificationToken(ServerWebExchange exchange) {
        return exchange.getFormData().flatMap(formData -> {
            final WebFilterExchange webFilterExchange = new WebFilterExchange(exchange, EMPTY_WEB_FILTER_CHAIN);
            EmailTokenDTO parsedEmailTokenDTO;
            String requestEmail = formData.getFirst("email");
            String requestedToken = formData.getFirst("token");
            String redirectUrl = formData.getFirst("redirectUrl");
            String organizationId = formData.getFirst("organizationId");
            String enableFirstTimeUserExperienceParam =
                    ObjectUtils.defaultIfNull(formData.getFirst("enableFirstTimeUserExperience"), "false");

            String baseUrl = exchange.getRequest().getHeaders().getOrigin();
            if (redirectUrl == null) {
                redirectUrl = baseUrl + DEFAULT_REDIRECT_URL;
            } else {
                // Sanitize user-supplied redirectUrl to prevent open redirect attacks
                redirectUrl = RedirectHelper.sanitizeRedirectUrl(
                        redirectUrl, exchange.getRequest().getHeaders());
            }

            String postVerificationRedirectUrl = "/signup-success?redirectUrl="
                    + URLEncoder.encode(redirectUrl, StandardCharsets.UTF_8)
                    + "&enableFirstTimeUserExperience=" + enableFirstTimeUserExperienceParam;
            String errorRedirectUrl = "";

            if (requestEmail == null) {
                errorRedirectUrl =
                        getEmailVerificationErrorRedirectUrl(AppsmithError.INVALID_PARAMETER, "", FieldName.EMAIL);
                return redirectStrategy.sendRedirect(webFilterExchange.getExchange(), URI.create(errorRedirectUrl));
            }
            if (requestedToken == null) {
                errorRedirectUrl = getEmailVerificationErrorRedirectUrl(
                        AppsmithError.INVALID_PARAMETER, requestEmail, FieldName.TOKEN);
                return redirectStrategy.sendRedirect(webFilterExchange.getExchange(), URI.create(errorRedirectUrl));
            }

            try {
                parsedEmailTokenDTO = parseValueFromEncryptedToken(requestedToken);
            } catch (IllegalStateException | IllegalArgumentException e) {
                errorRedirectUrl =
                        getEmailVerificationErrorRedirectUrl(AppsmithError.INVALID_EMAIL_VERIFICATION, requestEmail);
                return redirectStrategy.sendRedirect(webFilterExchange.getExchange(), URI.create(errorRedirectUrl));
            }

            if (parsedEmailTokenDTO == null) {
                errorRedirectUrl =
                        getEmailVerificationErrorRedirectUrl(AppsmithError.INVALID_EMAIL_VERIFICATION, requestEmail);
                return redirectStrategy.sendRedirect(webFilterExchange.getExchange(), URI.create(errorRedirectUrl));
            }

            Mono<EmailVerificationToken> emailVerificationTokenMono = emailVerificationTokenRepository
                    .findByEmail(requestEmail)
                    .switchIfEmpty(Mono.error(new AppsmithException(AppsmithError.NO_RESOURCE_FOUND, "email token")));

            Mono<User> userMono = repository
                    .findByEmailAndOrganizationId(requestEmail, organizationId)
                    .switchIfEmpty(
                            Mono.error(new AppsmithException(AppsmithError.NO_RESOURCE_FOUND, "user", requestEmail)));

            Mono<WebSession> sessionMono = exchange.getSession();

            Mono<SecurityContext> securityContextMono = ReactiveSecurityContextHolder.getContext();

            return Mono.zip(emailVerificationTokenMono, userMono, sessionMono, securityContextMono)
                    .flatMap(tuple -> {
                        EmailVerificationToken emailVerificationToken = tuple.getT1();
                        User user = tuple.getT2();
                        WebSession session = tuple.getT3();
                        SecurityContext securityContext = tuple.getT4();
                        String errorRedirectUrl1 = "";

                        if (!Objects.equals(emailVerificationToken.getEmail(), requestEmail)) {
                            errorRedirectUrl1 = getEmailVerificationErrorRedirectUrl(
                                    AppsmithError.INVALID_PARAMETER, requestEmail, FieldName.TOKEN);
                            return redirectStrategy.sendRedirect(
                                    webFilterExchange.getExchange(), URI.create(errorRedirectUrl1));
                        }

                        if (!Objects.equals(emailVerificationToken.getOrganizationId(), organizationId)) {
                            errorRedirectUrl1 = getEmailVerificationErrorRedirectUrl(
                                    AppsmithError.INVALID_PARAMETER, requestEmail, "Organization");
                            return redirectStrategy.sendRedirect(
                                    webFilterExchange.getExchange(), URI.create(errorRedirectUrl1));
                        }

                        if (FALSE.equals(isEmailVerificationTokenValid(emailVerificationToken))) {
                            errorRedirectUrl1 = getEmailVerificationErrorRedirectUrl(
                                    AppsmithError.EMAIL_VERIFICATION_TOKEN_EXPIRED, requestEmail);
                            return redirectStrategy.sendRedirect(
                                    webFilterExchange.getExchange(), URI.create(errorRedirectUrl1));
                        }

                        if (TRUE.equals(user.getEmailVerified())) {
                            errorRedirectUrl1 = getEmailVerificationErrorRedirectUrl(
                                    AppsmithError.USER_ALREADY_VERIFIED, requestEmail);
                            return redirectStrategy.sendRedirect(
                                    webFilterExchange.getExchange(), URI.create(errorRedirectUrl1));
                        }
                        Boolean tokenMatched = this.passwordEncoder.matches(
                                parsedEmailTokenDTO.getToken(), emailVerificationToken.getTokenHash());
                        if (!tokenMatched) {
                            errorRedirectUrl1 = getEmailVerificationErrorRedirectUrl(
                                    AppsmithError.INVALID_EMAIL_VERIFICATION, requestEmail);
                            return redirectStrategy.sendRedirect(
                                    webFilterExchange.getExchange(), URI.create(errorRedirectUrl1));
                        }
                        // The email is marked verified in one write that applies only while the account is not
                        // blocked, before any session starts. A blocked account, also one blocked after it was read,
                        // gets the answer of a wrong token: it is not verified and not signed in.
                        return repository
                                .updateUnlessBlocked(
                                        user.getId(), Bridge.update().set(User.Fields.emailVerified, TRUE))
                                .flatMap(updated -> {
                                    if (!TRUE.equals(updated)) {
                                        log.warn("Email verification refused: user {} is blocked", user.getId());
                                        return redirectStrategy.sendRedirect(
                                                webFilterExchange.getExchange(),
                                                URI.create(getEmailVerificationErrorRedirectUrl(
                                                        AppsmithError.INVALID_EMAIL_VERIFICATION, requestEmail)));
                                    }
                                    user.setEmailVerified(TRUE);
                                    Authentication authentication =
                                            new UsernamePasswordAuthenticationToken(user, null, user.getAuthorities());
                                    securityContext.setAuthentication(authentication);
                                    // Save the security context in the session
                                    ServerSecurityContextRepository contextRepository =
                                            new WebSessionServerSecurityContextRepository();
                                    return contextRepository.save(exchange, securityContext);
                                });
                    })
                    .then(redirectStrategy.sendRedirect(
                            webFilterExchange.getExchange(), URI.create(postVerificationRedirectUrl)));
        });
    }
}
