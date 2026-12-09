package com.appsmith.server.services.ce;

import com.appsmith.external.constants.AnalyticsEvents;
import com.appsmith.server.configurations.CommonConfig;
import com.appsmith.server.constants.FieldName;
import com.appsmith.server.constants.RateLimitConstants;
import com.appsmith.server.domains.AccountRecoveryLinkType;
import com.appsmith.server.domains.LoginSource;
import com.appsmith.server.domains.Organization;
import com.appsmith.server.domains.OrganizationConfiguration;
import com.appsmith.server.domains.User;
import com.appsmith.server.dtos.AccountRecoveryLinkRequest;
import com.appsmith.server.dtos.AccountRecoveryLinkResponse;
import com.appsmith.server.dtos.EmergencyAccountRecoveryRequest;
import com.appsmith.server.dtos.PasswordResetLink;
import com.appsmith.server.exceptions.AppsmithError;
import com.appsmith.server.exceptions.AppsmithException;
import com.appsmith.server.helpers.AccountRecoveryProofVerifier;
import com.appsmith.server.helpers.SecureBaseUrlResolver;
import com.appsmith.server.helpers.UserUtils;
import com.appsmith.server.ratelimiting.RateLimitService;
import com.appsmith.server.repositories.UserRepository;
import com.appsmith.server.services.AnalyticsService;
import com.appsmith.server.services.OrganizationService;
import com.appsmith.server.services.SessionUserService;
import com.appsmith.server.services.UserService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.util.StringUtils;
import reactor.core.publisher.Mono;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Generates recovery links for two routes. Each step refuses the request when its check fails or cannot be made.
 * <p>
 * The administrator route, {@link #generateRecoveryLink}:
 * <ol>
 *   <li>The caller is an instance administrator.</li>
 *   <li>The instance is not Appsmith Cloud and has one organization.</li>
 *   <li>The administrator re-enters their own current password.</li>
 *   <li>The organization allows form login, and the target account is eligible.</li>
 *   <li>The base URL of the link is known.</li>
 *   <li>The link is issued, and a log line records it.</li>
 * </ol>
 * The emergency route is for {@code appsmithctl recover-account} when no instance administrator can sign in. Nobody
 * is signed in on it. See {@link #generateEmergencyRecoveryLink} for its checks and their order.
 * <p>
 * Both routes issue and record a link for an account that signs in with a password through {@link #issueLink}.
 * <p>
 * The request, the proof, the link and the token are credentials. This class never writes them to a log. Its log
 * lines hold user ids only, never an email address.
 */
@Slf4j
@RequiredArgsConstructor
public class AccountRecoveryServiceCEImpl implements AccountRecoveryServiceCE {

    private static final String RECOVERY_METHOD_KEY = "method";

    /**
     * An address that is an origin and nothing else. The host is a name or an IPv4 address of letters, digits,
     * dots, hyphens and underscores, or an IPv6 address in brackets. A name may end with one dot. A name with other characters arrives in its
     * ASCII form, because the command sends the origin as the URL parser writes it. Group 1 is the origin. Group 2
     * is the port, when the address has one. The pattern checks only that the port has 1 to 5 digits.
     * {@link #toOrigin} checks its value.
     */
    private static final Pattern ORIGIN_PATTERN = Pattern.compile(
            "(https?://(?:\\[[0-9a-f:.]{2,45}]|[a-z0-9](?:[a-z0-9._-]{0,251}[a-z0-9])?\\.?)(?::([0-9]{1,5}))?)/?",
            Pattern.CASE_INSENSITIVE);

    private static final int MAX_PORT = 65535;

    private static final String RECOVERY_METHOD_ADMINISTRATOR_LINK = "admin_link";
    private static final String RECOVERY_METHOD_EMERGENCY_COMMAND = "emergency_command";

    /**
     * Who generates a link.
     *
     * @param issuedBy    stored on the token: the user id of the administrator, or the marker of the emergency command
     * @param method      the {@code method} property of the analytics event
     * @param description how the log lines name the issuer. It holds a user id or a fixed text, never an email.
     */
    private record LinkIssuer(String issuedBy, String method, String description) {

        private static final LinkIssuer EMERGENCY_COMMAND = new LinkIssuer(
                FieldName.ACCOUNT_RECOVERY_ISSUER_EMERGENCY_COMMAND,
                RECOVERY_METHOD_EMERGENCY_COMMAND,
                "the emergency command " + FieldName.ACCOUNT_RECOVERY_ISSUER_EMERGENCY_COMMAND);

        private static LinkIssuer administrator(User administrator) {
            return new LinkIssuer(
                    administrator.getId(),
                    RECOVERY_METHOD_ADMINISTRATOR_LINK,
                    "administrator " + administrator.getId());
        }

        private boolean isEmergencyCommand() {
            return this == EMERGENCY_COMMAND;
        }
    }

    private final UserUtils userUtils;
    private final SessionUserService sessionUserService;
    private final CommonConfig commonConfig;
    private final UserRepository userRepository;
    private final RateLimitService rateLimitService;
    private final PasswordEncoder passwordEncoder;
    private final OrganizationService organizationService;
    private final SecureBaseUrlResolver secureBaseUrlResolver;
    private final UserService userService;
    private final AnalyticsService analyticsService;
    private final AccountRecoveryProofVerifier accountRecoveryProofVerifier;

    /**
     * Recovery links cover one organization. CE and single-org EE return false. Multi-org EE returns true, and the
     * request then fails with {@link AppsmithError#UNSUPPORTED_OPERATION}.
     */
    protected Mono<Boolean> isMultiOrgInstance() {
        return Mono.just(false);
    }

    @Override
    public Mono<AccountRecoveryLinkResponse> generateRecoveryLink(AccountRecoveryLinkRequest request, String origin) {
        return checkCallerIsInstanceAdministrator()
                .then(Mono.defer(this::checkInstanceIsSupported))
                .then(Mono.defer(() -> confirmAdministratorPassword(request.currentPassword())))
                .flatMap(administrator -> findOrganization()
                        .flatMap(organization -> findEligibleAccount(organization, request.email()))
                        .flatMap(account -> issueLink(
                                account,
                                LinkIssuer.administrator(administrator),
                                Mono.defer(() -> resolveBaseUrl(origin)))));
    }

    /**
     * Refusals of this route, in the order of the checks:
     * <ul>
     *   <li>No valid proof: {@link AppsmithError#ACCOUNT_RECOVERY_PROOF_REJECTED}. Nothing else is checked.</li>
     *   <li>Appsmith Cloud or several organizations: {@link AppsmithError#UNSUPPORTED_OPERATION}.</li>
     *   <li>Form login is turned off: {@link AppsmithError#ACCOUNT_RECOVERY_FORM_LOGIN_DISABLED}. This route never
     *       turns it on.</li>
     *   <li>The email is unknown, or the account is system-generated or not an instance administrator:
     *       {@link AppsmithError#ACCOUNT_RECOVERY_ACCOUNT_NOT_ELIGIBLE}, the same for all three.</li>
     *   <li>The administrator signs in with single sign-on and the request does not confirm a local password:
     *       {@link AppsmithError#ACCOUNT_RECOVERY_SSO_CONFIRMATION_REQUIRED}.</li>
     *   <li>{@code APPSMITH_BASE_URL} is not set, and the request holds no usable address from the operator:
     *       {@link AppsmithError#ACCOUNT_RECOVERY_BASE_URL_NOT_SET}. See {@link #emergencyBaseUrl}. The link is
     *       never built from a request header.</li>
     * </ul>
     * The route has no rate limit. The one-time proof is the gate.
     */
    @Override
    public Mono<AccountRecoveryLinkResponse> generateEmergencyRecoveryLink(
            EmergencyAccountRecoveryRequest request, ServerHttpRequest httpRequest) {
        return accountRecoveryProofVerifier
                .verify(httpRequest, request.proof())
                .then(Mono.defer(this::checkInstanceIsSupported))
                .then(Mono.defer(this::findOrganization))
                .flatMap(organization -> findInstanceAdministrator(organization, request.email())
                        .flatMap(administrator -> LoginSource.FORM.equals(administrator.getSource())
                                ? issueLink(
                                        administrator,
                                        LinkIssuer.EMERGENCY_COMMAND,
                                        emergencyBaseUrl(request.baseUrl()))
                                : issueLocalPasswordLinkForSsoAdministrator(
                                        administrator, request.allowSsoLocalPassword(), request.baseUrl())));
    }

    /**
     * Whether the signed-in user may generate a link for another account. CE asks {@code UserUtils}. EE applies a
     * stricter rule. An empty result counts as no.
     */
    protected Mono<Boolean> isCallerInstanceAdministrator() {
        return userUtils.isCurrentUserSuperUser();
    }

    private Mono<Void> checkCallerIsInstanceAdministrator() {
        return isCallerInstanceAdministrator()
                .defaultIfEmpty(false)
                .flatMap(isSuperUser -> Boolean.TRUE.equals(isSuperUser)
                        ? Mono.<Void>empty()
                        : Mono.error(new AppsmithException(AppsmithError.UNAUTHORIZED_ACCESS)));
    }

    private Mono<Void> checkInstanceIsSupported() {
        if (commonConfig.getIsCloudHosting()) {
            return Mono.error(new AppsmithException(AppsmithError.UNSUPPORTED_OPERATION));
        }
        return isMultiOrgInstance()
                .defaultIfEmpty(true)
                .flatMap(isMultiOrg -> Boolean.TRUE.equals(isMultiOrg)
                        ? Mono.error(new AppsmithException(AppsmithError.UNSUPPORTED_OPERATION))
                        : Mono.<Void>empty());
    }

    /**
     * Checks the password against the administrator's stored record, not the session, and returns that record.
     * <ul>
     *   <li>Each check uses up one sign-in attempt of the administrator. When none is left, the request fails with
     *       {@link AppsmithError#TOO_MANY_REQUESTS} before the password is looked at.</li>
     *   <li>A wrong password fails with {@link AppsmithError#ACCOUNT_RECOVERY_WRONG_PASSWORD}.</li>
     *   <li>An administrator who has no stored password signs in with single sign-on and cannot use this
     *       feature. The request fails with {@link AppsmithError#ACCOUNT_RECOVERY_PASSWORD_NOT_SET}.</li>
     *   <li>A failed check writes a warning with the administrator's user id.</li>
     * </ul>
     */
    private Mono<User> confirmAdministratorPassword(String currentPassword) {
        return sessionUserService
                .getCurrentUser()
                .flatMap(sessionUser -> Mono.justOrEmpty(sessionUser.getId()))
                .flatMap(userRepository::findById)
                .switchIfEmpty(Mono.error(new AppsmithException(AppsmithError.UNAUTHORIZED_ACCESS)))
                .flatMap(administrator -> {
                    if (!StringUtils.hasText(administrator.getPassword())) {
                        return Mono.error(new AppsmithException(AppsmithError.ACCOUNT_RECOVERY_PASSWORD_NOT_SET));
                    }
                    return rateLimitService
                            .tryIncreaseCounter(RateLimitConstants.BUCKET_KEY_FOR_LOGIN_API, administrator.getEmail())
                            .defaultIfEmpty(false)
                            .flatMap(isAttemptAllowed -> {
                                if (!Boolean.TRUE.equals(isAttemptAllowed)) {
                                    log.warn(
                                            "Account recovery reauthentication failed for administrator {}: no"
                                                    + " attempts left",
                                            administrator.getId());
                                    return Mono.error(new AppsmithException(AppsmithError.TOO_MANY_REQUESTS));
                                }
                                if (!passwordEncoder.matches(currentPassword, administrator.getPassword())) {
                                    log.warn(
                                            "Account recovery reauthentication failed for administrator {}: wrong"
                                                    + " password",
                                            administrator.getId());
                                    return Mono.error(
                                            new AppsmithException(AppsmithError.ACCOUNT_RECOVERY_WRONG_PASSWORD));
                                }
                                // The password is correct, so the attempts start over, as after a sign-in. The
                                // request waits for this. A failure here fails the request.
                                return rateLimitService
                                        .resetCounter(
                                                RateLimitConstants.BUCKET_KEY_FOR_LOGIN_API, administrator.getEmail())
                                        .thenReturn(administrator);
                            });
                });
    }

    /**
     * Returns the organization of the request. On the administrator route this is the administrator's own
     * organization. On the emergency route nobody is signed in, and it is the default organization. An organization
     * that cannot be read counts as form login turned off.
     */
    private Mono<Organization> findOrganization() {
        return organizationService
                .getCurrentUserOrganization()
                .switchIfEmpty(Mono.error(new AppsmithException(AppsmithError.ACCOUNT_RECOVERY_FORM_LOGIN_DISABLED)));
    }

    /**
     * Issues a link for an account that signs in with a password, and records it. Both routes use this method. It
     * needs no session.
     * <ul>
     *   <li>The caller found the account and checked that it may get a link. The link is issued for that account.
     *       The email is not looked up again.</li>
     *   <li>The account may be enabled or not. {@code UserService.createPasswordResetLink} gives an enabled
     *       account a recovery link, and an account that is not enabled, such as an invited one, an activation
     *       link.</li>
     * </ul>
     *
     * @param account an account that {@link #findEligibleAccount} returned, or one that
     *                {@link #findInstanceAdministrator} returned and that signs in with a password
     * @param baseUrl the base URL of the link. It is read only when the link is issued.
     */
    private Mono<AccountRecoveryLinkResponse> issueLink(User account, LinkIssuer issuer, Mono<String> baseUrl) {
        return recordAndReturnLink(
                account,
                issuer,
                baseUrl.flatMap(url -> userService.createPasswordResetLink(account, url, issuer.issuedBy())));
    }

    /**
     * Finds the account in the organization, for a link that sets a password.
     * <ul>
     *   <li>An account gets a link only when all of these hold: the organization allows form login, the account
     *       exists, it is not system-generated, and it signs in with a password.</li>
     *   <li>An account that fails only the last rule fails with
     *       {@link AppsmithError#ACCOUNT_RECOVERY_ACCOUNT_NOT_ELIGIBLE}, as an unknown email does. So the response
     *       does not show which rule failed or whether the account exists.</li>
     * </ul>
     */
    private Mono<User> findEligibleAccount(Organization organization, String email) {
        return findAccount(organization, email)
                .filter(account -> LoginSource.FORM.equals(account.getSource()))
                .switchIfEmpty(Mono.error(new AppsmithException(AppsmithError.ACCOUNT_RECOVERY_ACCOUNT_NOT_ELIGIBLE)));
    }

    /**
     * Finds the account in the organization by email.
     * <ul>
     *   <li>When the organization does not allow form login, the request fails with
     *       {@link AppsmithError#ACCOUNT_RECOVERY_FORM_LOGIN_DISABLED}. This is the same for every account, so it
     *       shows nothing about one account.</li>
     *   <li>A blank or unknown email and a system-generated account fail with
     *       {@link AppsmithError#ACCOUNT_RECOVERY_ACCOUNT_NOT_ELIGIBLE}.</li>
     * </ul>
     */
    private Mono<User> findAccount(Organization organization, String email) {
        if (!isFormLoginEnabled(organization)) {
            return Mono.error(new AppsmithException(AppsmithError.ACCOUNT_RECOVERY_FORM_LOGIN_DISABLED));
        }
        if (!StringUtils.hasText(email)) {
            return Mono.error(new AppsmithException(AppsmithError.ACCOUNT_RECOVERY_ACCOUNT_NOT_ELIGIBLE));
        }
        return userRepository
                .findByEmailAndOrganizationId(email, organization.getId())
                .switchIfEmpty(userRepository.findFirstByEmailIgnoreCaseAndOrganizationIdOrderByCreatedAtDesc(
                        email, organization.getId()))
                .filter(account -> !Boolean.TRUE.equals(account.getIsSystemGenerated()))
                .switchIfEmpty(Mono.error(new AppsmithException(AppsmithError.ACCOUNT_RECOVERY_ACCOUNT_NOT_ELIGIBLE)));
    }

    /**
     * Finds the account for the emergency route. Only an instance administrator can be recovered there.
     * <ul>
     *   <li>An unknown email, a system-generated account and an account that is not an instance administrator all
     *       fail with {@link AppsmithError#ACCOUNT_RECOVERY_ACCOUNT_NOT_ELIGIBLE}.</li>
     *   <li>Nobody is signed in, so the administrator check reads the roles of the account itself.</li>
     *   <li>A check that returns nothing counts as not an administrator. A check that fails refuses the
     *       request.</li>
     * </ul>
     */
    private Mono<User> findInstanceAdministrator(Organization organization, String email) {
        return findAccount(organization, email)
                .filterWhen(account -> userUtils.isSuperUser(account).defaultIfEmpty(false))
                .switchIfEmpty(Mono.error(new AppsmithException(AppsmithError.ACCOUNT_RECOVERY_ACCOUNT_NOT_ELIGIBLE)));
    }

    /**
     * Issues a link that lets an instance administrator who signs in with single sign-on set a local password. Only
     * the emergency route uses this step. No other code path gives such an account a link.
     * <ul>
     *   <li>The account must be enabled. Otherwise the request fails with
     *       {@link AppsmithError#ACCOUNT_RECOVERY_ACCOUNT_NOT_ELIGIBLE}.</li>
     *   <li>The operator must confirm the local password. Otherwise the request fails with
     *       {@link AppsmithError#ACCOUNT_RECOVERY_SSO_CONFIRMATION_REQUIRED}.</li>
     *   <li>The link sets a password and leaves the sign-in source of the account as it is. The administrator can
     *       then sign in with the password, and with single sign-on as before.</li>
     * </ul>
     *
     * @param administrator   an instance administrator that {@link #findInstanceAdministrator} returned
     * @param operatorAddress the address from the request. See {@link #emergencyBaseUrl}.
     */
    private Mono<AccountRecoveryLinkResponse> issueLocalPasswordLinkForSsoAdministrator(
            User administrator, Boolean allowSsoLocalPassword, String operatorAddress) {
        if (!administrator.isEnabled()) {
            return Mono.error(new AppsmithException(AppsmithError.ACCOUNT_RECOVERY_ACCOUNT_NOT_ELIGIBLE));
        }
        if (!Boolean.TRUE.equals(allowSsoLocalPassword)) {
            return Mono.error(new AppsmithException(AppsmithError.ACCOUNT_RECOVERY_SSO_CONFIRMATION_REQUIRED));
        }
        return recordAndReturnLink(
                administrator,
                LinkIssuer.EMERGENCY_COMMAND,
                emergencyBaseUrl(operatorAddress)
                        .flatMap(url -> userService.createSsoLocalPasswordLink(administrator, url)));
    }

    /** Records the issued link and returns it as the response of the route. */
    private Mono<AccountRecoveryLinkResponse> recordAndReturnLink(
            User account, LinkIssuer issuer, Mono<PasswordResetLink> issuedLink) {
        return issuedLink.flatMap(link -> recordLinkGenerated(issuer, account, link.type())
                .thenReturn(new AccountRecoveryLinkResponse(link.url(), link.expiresAt(), link.type())));
    }

    /**
     * Form login is on unless the organization turned it off. An organization that cannot be read or has no
     * configuration counts as turned off.
     */
    private static boolean isFormLoginEnabled(Organization organization) {
        OrganizationConfiguration configuration = organization.getOrganizationConfiguration();
        return configuration != null && !Boolean.FALSE.equals(configuration.getIsFormLoginEnabled());
    }

    /**
     * Returns the base URL for a link of the administrator route.
     * <ul>
     *   <li>{@code APPSMITH_BASE_URL} must be set. Otherwise the request fails with
     *       {@link AppsmithError#ACCOUNT_RECOVERY_BASE_URL_NOT_SET}. This holds also when
     *       {@code APPSMITH_ALLOW_INSECURE_ORIGIN_BASED_LINKS} is on, so the link is never built from the
     *       {@code Origin} header.</li>
     *   <li>The resolver fails when the administrator opened Appsmith through an address that is not the
     *       configured base URL. That gets its own error, so the client can say what to do.</li>
     * </ul>
     */
    private Mono<String> resolveBaseUrl(String origin) {
        return configuredBaseUrl().flatMap(configured -> secureBaseUrlResolver
                .resolveSecureBaseUrl(origin)
                .onErrorMap(
                        AppsmithException.class,
                        error -> new AppsmithException(AppsmithError.ACCOUNT_RECOVERY_ORIGIN_MISMATCH)));
    }

    /**
     * Returns the base URL for a link of the emergency route. No request header is read.
     * <ul>
     *   <li>{@code APPSMITH_BASE_URL} is set: that value. The address in the request is ignored.</li>
     *   <li>It is not set: the address that the operator typed into the command, when it is an origin. See
     *       {@link #toOrigin}. A default installation has no base URL, and the route must still work there. The
     *       sender has passed the proof check, and the link goes back to that sender only. Whoever can pass the
     *       proof check can act as the server's user inside the deployment, so the address gives them nothing
     *       new.</li>
     *   <li>Otherwise the request fails with {@link AppsmithError#ACCOUNT_RECOVERY_BASE_URL_NOT_SET}.</li>
     * </ul>
     */
    private Mono<String> emergencyBaseUrl(String operatorAddress) {
        return secureBaseUrlResolver
                .getConfiguredBaseUrl()
                .switchIfEmpty(Mono.defer(() -> Mono.justOrEmpty(toOrigin(operatorAddress))
                        .doOnNext(origin -> log.warn("APPSMITH_BASE_URL is not set. The link of the emergency"
                                + " command uses the address that the operator entered."))))
                .switchIfEmpty(Mono.error(new AppsmithException(AppsmithError.ACCOUNT_RECOVERY_BASE_URL_NOT_SET)));
    }

    /**
     * Returns the address as {@code scheme://host} or {@code scheme://host:port} in lower case, or nothing when it
     * is not an origin. An origin has the scheme {@code http} or {@code https} and a host. It may have a port and
     * one {@code /} at the end. It has no user name, no path, no query and no fragment. See
     * {@link #ORIGIN_PATTERN}. A port must be from 1 to 65535.
     */
    private static Optional<String> toOrigin(String address) {
        if (address == null) {
            return Optional.empty();
        }
        Matcher origin = ORIGIN_PATTERN.matcher(address.trim());
        if (!origin.matches()) {
            return Optional.empty();
        }
        String port = origin.group(2);
        // The pattern allows at most 5 digits, so the number fits an int.
        if (port != null && (Integer.parseInt(port) < 1 || Integer.parseInt(port) > MAX_PORT)) {
            return Optional.empty();
        }
        return Optional.of(origin.group(1).toLowerCase(Locale.ROOT));
    }

    /**
     * Returns the value of {@code APPSMITH_BASE_URL}, or fails with
     * {@link AppsmithError#ACCOUNT_RECOVERY_BASE_URL_NOT_SET} when it is not set.
     */
    private Mono<String> configuredBaseUrl() {
        return secureBaseUrlResolver
                .getConfiguredBaseUrl()
                .switchIfEmpty(Mono.error(new AppsmithException(AppsmithError.ACCOUNT_RECOVERY_BASE_URL_NOT_SET)));
    }

    /**
     * Records who generated a link and for which account.
     * <ul>
     *   <li>The log line is the record that is always written. It holds the issuer, the user id of the account
     *       and the link type only. The issuer is the user id of the administrator or the name of the emergency
     *       command.</li>
     *   <li>The analytics event is best effort. Its properties never hold the link, the token, the proof or a
     *       password. A failure of the event is logged, and the link is still returned.</li>
     *   <li>{@code AnalyticsService.sendObjectEvent} sends the analytics event only when a user is signed in.
     *       Nobody is signed in when the emergency command asks for a link. Then the event is not sent, and in CE
     *       the log line is the only record.</li>
     *   <li>In EE, the same call also writes the audit log entry, when the audit log is on. That entry is written
     *       also when nobody is signed in. So the properties of the emergency command also name the issuer, and
     *       the audit log entry shows the emergency command.</li>
     * </ul>
     */
    private Mono<Void> recordLinkGenerated(LinkIssuer issuer, User account, AccountRecoveryLinkType linkType) {
        log.info(
                "Account recovery link generated by {} for user {}. Link type: {}",
                issuer.description(),
                account.getId(),
                linkType);
        Map<String, Object> properties = new HashMap<>();
        properties.put(RECOVERY_METHOD_KEY, issuer.method());
        properties.put(FieldName.ACCOUNT_RECOVERY_LINK_TYPE, linkType.name());
        if (issuer.isEmergencyCommand()) {
            properties.put(FieldName.ACCOUNT_RECOVERY_ISSUED_BY, issuer.issuedBy());
        }
        return Mono.defer(() -> analyticsService.sendObjectEvent(
                        AnalyticsEvents.ACCOUNT_RECOVERY_LINK_GENERATED, account, properties))
                .onErrorResume(error -> {
                    log.warn(
                            "Could not record the account recovery link that {} generated for user {}",
                            issuer.description(),
                            account.getId(),
                            error);
                    return Mono.empty();
                })
                .then();
    }
}
