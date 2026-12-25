package com.appsmith.server.authentication.handlers;

import com.appsmith.server.domains.LoginSource;
import com.appsmith.server.domains.User;
import com.appsmith.server.dtos.SsoSignIn;
import com.appsmith.server.exceptions.AppsmithError;
import com.appsmith.server.exceptions.AppsmithOAuth2AuthenticationException;
import com.appsmith.server.helpers.ce.bridge.BridgeUpdate;
import com.appsmith.server.repositories.UserRepository;
import com.appsmith.server.services.SsoIdentityLinkService;
import com.appsmith.server.services.UserService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.oauth2.client.oidc.userinfo.OidcUserRequest;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.oidc.OidcIdToken;
import org.springframework.security.oauth2.core.oidc.OidcUserInfo;
import org.springframework.security.oauth2.core.oidc.user.DefaultOidcUser;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * The OIDC sign-in (Google and an OIDC provider), from {@code checkAndCreateUser}, which runs after the provider's
 * tokens are validated. The identity link service reaches the existing account, and admits it with the check the
 * sign-in passes it.
 */
@ExtendWith(MockitoExtension.class)
class CustomOidcUserServiceImplTest {

    private static final String EMAIL = "oidc-user@example.com";

    @Mock
    private UserRepository repository;

    @Mock
    private UserService userService;

    @Mock
    private SsoIdentityLinkService ssoIdentityLinkService;

    @InjectMocks
    private CustomOidcUserServiceImpl service;

    /** The identity link service reaches {@code account} and admits it as the sign-in asks. */
    @SuppressWarnings("unchecked")
    private void reachExistingAccount(User account) {
        when(ssoIdentityLinkService.findOrCreateUser(any(SsoSignIn.class), any(Function.class), any(Supplier.class)))
                .thenAnswer(invocation ->
                        invocation.<Function<User, Mono<User>>>getArgument(1).apply(account));
    }

    /**
     * Blocked with {@code isEnabled} left as it was, or cleared as the operator steps say. A write would find the
     * account blocked, so only the check made when the account is read refuses it before any write.
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void should_refuseBeforeAnyWrite_when_accountIsBlocked(boolean enabled) {
        // Given
        User blocked = invitedUser();
        blocked.setIsEnabled(enabled);
        blocked.setIsBlocked(true);
        reachExistingAccount(blocked);
        OidcIdToken idToken = idToken();

        // When
        Mono<User> result = service.checkAndCreateUser(oidcUser(idToken), oidcRequest(idToken));

        // Then
        StepVerifier.create(result)
                .expectErrorSatisfies(CustomOidcUserServiceImplTest::assertGenericRefusal)
                .verify();
        assertThat(blocked.getIsEnabled()).isEqualTo(enabled);
        verify(repository, never()).save(any(User.class));
        verify(repository, never()).updateUnlessBlocked(any(), any());
        verifyNoInteractions(userService);
    }

    @Test
    void should_refuseWithoutEnabling_when_accountIsBlockedAfterItWasRead() {
        // Given
        User invited = invitedUser();
        reachExistingAccount(invited);
        // An operator blocks the account between the read and the write.
        when(repository.updateUnlessBlocked(eq(invited.getId()), any(BridgeUpdate.class)))
                .thenReturn(Mono.just(false));
        OidcIdToken idToken = idToken();

        // When
        Mono<User> result = service.checkAndCreateUser(oidcUser(idToken), oidcRequest(idToken));

        // Then
        StepVerifier.create(result)
                .expectErrorSatisfies(CustomOidcUserServiceImplTest::assertGenericRefusal)
                .verify();
        assertThat(invited.getIsEnabled()).isFalse();
        verify(repository, never()).save(any(User.class));
    }

    @Test
    void should_enableTheInvitedAccount_when_itIsNotBlocked() {
        // Given
        User invited = invitedUser();
        reachExistingAccount(invited);
        when(repository.updateUnlessBlocked(eq(invited.getId()), any(BridgeUpdate.class)))
                .thenReturn(Mono.just(true));
        OidcIdToken idToken = idToken();

        // When
        Mono<User> result = service.checkAndCreateUser(oidcUser(idToken), oidcRequest(idToken));

        // Then
        StepVerifier.create(result).expectNext(invited).verifyComplete();
        assertThat(invited.getIsEnabled()).isTrue();
        verify(repository).updateUnlessBlocked(eq(invited.getId()), any(BridgeUpdate.class));
        verify(repository, never()).save(any(User.class));
    }

    /** The generic sign-in refusal: the login page shows its generic error. */
    private static void assertGenericRefusal(Throwable error) {
        assertThat(error).isInstanceOf(AppsmithOAuth2AuthenticationException.class);
        OAuth2Error oauth2Error = ((AppsmithOAuth2AuthenticationException) error).getError();
        assertThat(oauth2Error.getErrorCode()).isEqualTo(AppsmithError.UNAUTHORIZED_ACCESS.getAppErrorCode());
        assertThat(oauth2Error.getDescription()).isEqualTo(AppsmithError.UNAUTHORIZED_ACCESS.getMessage());
    }

    private static User invitedUser() {
        User user = new User();
        user.setId("user-id");
        user.setEmail(EMAIL);
        user.setSource(LoginSource.FORM);
        user.setIsEnabled(false);
        return user;
    }

    private static OidcIdToken idToken() {
        Instant now = Instant.now();
        return OidcIdToken.withTokenValue("id-token")
                .subject("subject-1")
                .claim("email", EMAIL)
                .issuedAt(now)
                .expiresAt(now.plusSeconds(60))
                .build();
    }

    private static OidcUser oidcUser(OidcIdToken idToken) {
        return new DefaultOidcUser(Set.of(), idToken, new OidcUserInfo(Map.of("sub", "subject-1", "email", EMAIL)));
    }

    private static OidcUserRequest oidcRequest(OidcIdToken idToken) {
        ClientRegistration registration = ClientRegistration.withRegistrationId("google")
                .clientId("client-id")
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .redirectUri("https://appsmith.example.com/login/oauth2/code/google")
                .scope("openid", "email")
                .authorizationUri("https://accounts.example.com/o/oauth2/auth")
                .tokenUri("https://accounts.example.com/token")
                .jwkSetUri("https://accounts.example.com/certs")
                .build();
        Instant now = Instant.now();
        OAuth2AccessToken accessToken = new OAuth2AccessToken(
                OAuth2AccessToken.TokenType.BEARER, "access-token", now, now.plusSeconds(60), Set.of("openid"));
        return new OidcUserRequest(registration, accessToken, idToken);
    }
}
