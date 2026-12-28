package com.appsmith.server.authentication.handlers.ce;

import com.appsmith.server.domains.LoginSource;
import com.appsmith.server.domains.SsoIdentityLink;
import com.appsmith.server.domains.User;
import com.appsmith.server.domains.UserState;
import com.appsmith.server.dtos.SsoSignIn;
import com.appsmith.server.exceptions.AppsmithException;
import com.appsmith.server.exceptions.AppsmithOAuth2AuthenticationException;
import com.appsmith.server.repositories.UserRepository;
import com.appsmith.server.services.SsoIdentityLinkService;
import com.appsmith.server.services.UserService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.oauth2.client.oidc.userinfo.OidcReactiveOAuth2UserService;
import org.springframework.security.oauth2.client.oidc.userinfo.OidcUserRequest;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.oidc.IdTokenClaimNames;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.security.oauth2.core.user.OAuth2User;
import org.springframework.util.StringUtils;
import reactor.core.publisher.Mono;

/**
 * This class is invoked for SSO logins like <strong>Google</strong> which implement the {@link OAuth2User} interface for the user.
 * We transform the {@link OAuth2User} object to {@link User} object via the {@link #loadUser(OidcUserRequest)}
 * We also create the user if it doesn't exist we create it via {@link #checkAndCreateUser(OidcUser, OidcUserRequest)}
 */
@Slf4j
public class CustomOidcUserServiceCEImpl extends OidcReactiveOAuth2UserService {

    private UserRepository repository;
    private UserService userService;
    private SsoIdentityLinkService ssoIdentityLinkService;

    @Autowired
    public CustomOidcUserServiceCEImpl(
            UserRepository repository, UserService userService, SsoIdentityLinkService ssoIdentityLinkService) {
        this.repository = repository;
        this.userService = userService;
        this.ssoIdentityLinkService = ssoIdentityLinkService;
    }

    @Override
    public Mono<OidcUser> loadUser(OidcUserRequest userRequest) throws OAuth2AuthenticationException {
        Mono<OidcUser> oidcUserMono = super.loadUser(userRequest);

        return oidcUserMono.flatMap(oidcUser -> checkAndCreateUser(oidcUser, userRequest));
    }

    /**
     * The account this sign-in reaches, created when no account has its email ({@link SsoIdentityLinkService}). A
     * provider user who signed in before reaches the account they are linked to, whatever email the provider sends now.
     */
    public Mono<User> checkAndCreateUser(OidcUser oidcUser, OidcUserRequest userRequest) {

        String username = (!StringUtils.isEmpty(oidcUser.getEmail())) ? oidcUser.getEmail() : oidcUser.getName();
        String registrationId = userRequest.getClientRegistration().getRegistrationId();
        SsoSignIn signIn = new SsoSignIn(
                registrationId,
                issuerOf(oidcUser, registrationId),
                oidcUser.getSubject(),
                username,
                oidcUser.getEmailVerified());

        return ssoIdentityLinkService
                .findOrCreateUser(
                        signIn,
                        // A blocked account is refused before any check an override adds, such as the EE seat check,
                        // and before the sign-in is linked to it.
                        user -> BlockedUserSignIn.refuseBlocked(user).flatMap(this::admitExistingUser),
                        () -> Mono.defer(() -> {
                            User newUser = new User();
                            if (oidcUser.getUserInfo() != null) {
                                newUser.setName(oidcUser.getUserInfo().getFullName());
                            } else {
                                newUser.setName(oidcUser.getName());
                            }
                            newUser.setEmail(username);
                            LoginSource loginSource = LoginSource.fromString(registrationId);
                            newUser.setSource(loginSource);
                            newUser.setState(UserState.ACTIVATED);
                            newUser.setIsEnabled(true);

                            return userService.create(newUser);
                        }))
                .flatMap(user -> {
                    if (!user.getIsEnabled()) {
                        return BlockedUserSignIn.enableUnlessBlocked(repository, user);
                    }
                    return Mono.just(user);
                })
                .onErrorMap(
                        AppsmithException.class,
                        // Throwing an AppsmithOAuth2AuthenticationException in case of an AppsmithException
                        // This is to differentiate between Appsmith exceptions and OAuth2 exceptions
                        error -> new AppsmithOAuth2AuthenticationException(
                                new OAuth2Error(error.getAppErrorCode().toString(), error.getMessage(), "")));
    }

    /**
     * Who names the provider's user. Keycloak's issuer is the address Appsmith reaches it at, which changes with the
     * base URL, and native SAML has none, so SAML users are named by Keycloak's user ID alone, which both engines give
     * as {@code sub}.
     */
    protected String issuerOf(OidcUser oidcUser, String registrationId) {
        if (LoginSource.KEYCLOAK.equals(LoginSource.fromString(registrationId))) {
            return SsoIdentityLink.KEYCLOAK_ISSUER;
        }
        return oidcUser.getIdToken() == null ? null : oidcUser.getIdToken().getClaimAsString(IdTokenClaimNames.ISS);
    }

    /** Whether an existing account may sign in; runs before the sign-in is linked to it. */
    protected Mono<User> admitExistingUser(User user) {
        return Mono.just(user);
    }
}
