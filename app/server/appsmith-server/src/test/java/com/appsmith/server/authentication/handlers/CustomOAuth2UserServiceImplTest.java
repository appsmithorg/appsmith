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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.userinfo.OAuth2UserRequest;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.user.OAuth2User;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.time.Instant;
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
 * The GitHub (OAuth2) sign-in, from {@code loadUser}, with the provider's userinfo endpoint answered locally. The
 * identity link service reaches the existing account, and admits it with the check the sign-in passes it.
 */
@ExtendWith(MockitoExtension.class)
class CustomOAuth2UserServiceImplTest {

    private static final String EMAIL = "github-user@example.com";

    @Mock
    private UserRepository repository;

    @Mock
    private UserService userService;

    @Mock
    private SsoIdentityLinkService ssoIdentityLinkService;

    @InjectMocks
    private CustomOAuth2UserServiceImpl service;

    @BeforeEach
    void setUp() {
        // The userinfo endpoint names the user's ID and email; the registration below uses the email as the user name.
        service.setWebClient(WebClient.builder()
                .exchangeFunction(request -> Mono.just(ClientResponse.create(HttpStatus.OK)
                        .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                        .body("{\"id\":4242,\"email\":\"" + EMAIL + "\"}")
                        .build()))
                .build());
    }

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

        // When
        Mono<OAuth2User> result = service.loadUser(githubRequest());

        // Then
        StepVerifier.create(result)
                .expectErrorSatisfies(CustomOAuth2UserServiceImplTest::assertGenericRefusal)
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

        // When
        Mono<OAuth2User> result = service.loadUser(githubRequest());

        // Then
        StepVerifier.create(result)
                .expectErrorSatisfies(CustomOAuth2UserServiceImplTest::assertGenericRefusal)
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

        // When
        Mono<OAuth2User> result = service.loadUser(githubRequest());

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

    private static OAuth2UserRequest githubRequest() {
        ClientRegistration registration = ClientRegistration.withRegistrationId("github")
                .clientId("client-id")
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .redirectUri("https://appsmith.example.com/login/oauth2/code/github")
                .authorizationUri("https://github.example.com/login/oauth/authorize")
                .tokenUri("https://github.example.com/login/oauth/access_token")
                .userInfoUri("https://api.github.example.com/user")
                .userNameAttributeName("email")
                .build();
        Instant now = Instant.now();
        OAuth2AccessToken accessToken = new OAuth2AccessToken(
                OAuth2AccessToken.TokenType.BEARER, "access-token", now, now.plusSeconds(60), Set.of("read:user"));
        return new OAuth2UserRequest(registration, accessToken);
    }
}
