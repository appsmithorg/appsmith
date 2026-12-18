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
import org.springframework.security.oauth2.client.userinfo.DefaultReactiveOAuth2UserService;
import org.springframework.security.oauth2.client.userinfo.OAuth2UserRequest;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.user.OAuth2User;
import reactor.core.publisher.Mono;

/**
 * This class is invoked for SSO logins like <strong>Github</strong> which implement the {@link OAuth2User} interface for the user.
 * We transform the {@link OAuth2User} object to {@link User} object via the {@link #loadUser(OAuth2UserRequest)}
 * We also create the user if it doesn't exist we create it via {@link #checkAndCreateUser(OAuth2User, OAuth2UserRequest)}
 */
@Slf4j
public class CustomOAuth2UserServiceCEImpl extends DefaultReactiveOAuth2UserService {

    /** GitHub's numeric user ID, which a user keeps when they change their login. */
    private static final String PROVIDER_USER_ID_ATTRIBUTE = "id";

    private UserRepository repository;
    private UserService userService;
    private SsoIdentityLinkService ssoIdentityLinkService;

    @Autowired
    public CustomOAuth2UserServiceCEImpl(
            UserRepository repository, UserService userService, SsoIdentityLinkService ssoIdentityLinkService) {
        this.repository = repository;
        this.userService = userService;
        this.ssoIdentityLinkService = ssoIdentityLinkService;
    }

    @Override
    public Mono<OAuth2User> loadUser(OAuth2UserRequest userRequest) throws OAuth2AuthenticationException {
        Mono<OAuth2User> oauth2UserMono = super.loadUser(userRequest);

        return oauth2UserMono.flatMap(oAuth2User -> checkAndCreateUser(oAuth2User, userRequest));
    }

    /**
     * The account this sign-in reaches, created when no account has its login ({@link SsoIdentityLinkService}). The
     * provider's numeric user ID names the user, so a login another user takes over later reaches nothing they did not
     * create.
     */
    private Mono<User> checkAndCreateUser(OAuth2User oAuth2User, OAuth2UserRequest userRequest) {

        String username = oAuth2User.getName();
        String registrationId = userRequest.getClientRegistration().getRegistrationId();
        Object userId = oAuth2User.getAttribute(PROVIDER_USER_ID_ATTRIBUTE);
        SsoSignIn signIn = new SsoSignIn(
                registrationId,
                issuerOf(registrationId),
                userId == null ? null : String.valueOf(userId),
                username,
                null);

        return ssoIdentityLinkService
                .findOrCreateUser(
                        signIn,
                        // A blocked account is refused before any check an override adds, such as the EE seat check,
                        // and before the sign-in is linked to it.
                        user -> BlockedUserSignIn.refuseBlocked(user).flatMap(this::admitExistingUser),
                        () -> Mono.defer(() -> {
                            User newUser = new User();
                            newUser.setName(oAuth2User.getName());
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

    private static String issuerOf(String registrationId) {
        return LoginSource.GITHUB.equals(LoginSource.fromString(registrationId))
                ? SsoIdentityLink.GITHUB_ISSUER
                : registrationId;
    }

    /** Whether an existing account may sign in; runs before the sign-in is linked to it. */
    protected Mono<User> admitExistingUser(User user) {
        return Mono.just(user);
    }
}
