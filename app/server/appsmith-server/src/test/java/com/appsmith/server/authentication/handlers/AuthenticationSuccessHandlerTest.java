package com.appsmith.server.authentication.handlers;

import com.appsmith.server.domains.LoginSource;
import com.appsmith.server.domains.User;
import com.appsmith.server.helpers.ce.bridge.BridgeUpdate;
import com.appsmith.server.repositories.UserRepository;
import com.appsmith.server.services.OrganizationService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.mockito.stubbing.Answer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.web.server.WebFilterExchange;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * The writes the login success handler makes to the account that signed in. Each changes only its own fields, and
 * only while the account is not blocked, so a block an operator sets during the sign-in stays.
 */
@SpringBootTest
class AuthenticationSuccessHandlerTest {

    private static final String PASSWORD_HASH = "stored-password-hash";
    private static final Duration HANDLER_TIMEOUT = Duration.ofSeconds(30);

    @Autowired
    private AuthenticationSuccessHandler authenticationSuccessHandler;

    @MockitoSpyBean
    private UserRepository userRepository;

    @Autowired
    private OrganizationService organizationService;

    private final List<String> savedUserIds = new ArrayList<>();

    @AfterEach
    void tearDown() {
        Mockito.reset(userRepository);
        savedUserIds.forEach(id -> userRepository.deleteById(id).block());
        savedUserIds.clear();
    }

    @Test
    void should_keepTheBlock_when_accountIsBlockedDuringAFormLogin() {
        // Given
        User formAccount = saveFormAccount();
        User readBeforeTheBlock = readForSignIn(formAccount);
        // The handler reads the account again before it stores whether the email needs verification.
        Mockito.doReturn(Mono.just(readBeforeTheBlock))
                .when(userRepository)
                .findByEmailAndOrganizationId(formAccount.getEmail(), formAccount.getOrganizationId());
        block(formAccount);

        // When
        Mono<Void> handled = authenticationSuccessHandler.formEmailVerificationRedirectionHandler(
                webFilterExchange(exchange()),
                null,
                UsernamePasswordAuthenticationToken.authenticated(readBeforeTheBlock, null, List.of()),
                false,
                false);

        StepVerifier.create(handled).expectComplete().verify(HANDLER_TIMEOUT);

        // Then
        verify(userRepository).updateUnlessBlocked(eq(formAccount.getId()), any(BridgeUpdate.class));
        User afterSignIn = userRepository.findById(formAccount.getId()).block();
        assertThat(afterSignIn.isBlocked()).isTrue();
        assertThat(afterSignIn.getEmailVerificationRequired()).isTrue();
        verify(userRepository, never()).save(any(User.class));
    }

    @Test
    void should_keepTheBlockAndThePassword_when_accountIsBlockedDuringAnSsoSignInFromAnotherLoginSource()
            throws Exception {
        // Given
        User formAccount = saveFormAccount();
        User readBeforeTheBlock = readForSignIn(formAccount);
        CompletableFuture<Boolean> sourceWrite = recordLoginSourceWrite(formAccount);
        block(formAccount);
        MockServerWebExchange exchange = exchange();

        // When
        Mono<Void> handled = handleSsoSignIn(exchange, readBeforeTheBlock);

        StepVerifier.create(handled).expectComplete().verify(HANDLER_TIMEOUT);

        // Then
        assertThat(sourceWrite.get(HANDLER_TIMEOUT.toSeconds(), TimeUnit.SECONDS))
                .isFalse();
        User afterSignIn = userRepository.findById(formAccount.getId()).block();
        assertThat(afterSignIn.isBlocked()).isTrue();
        assertThat(afterSignIn.getPassword()).isEqualTo(PASSWORD_HASH);
        assertThat(afterSignIn.getSource()).isEqualTo(LoginSource.FORM);
        assertThat(afterSignIn.getEmailVerificationRequired()).isTrue();
        verify(userRepository, never()).save(any(User.class));
    }

    @Test
    void should_storeThePasswordRemovalLoginSourceAndVerificationExemption_when_accountIsNotBlockedAtAnSsoSignIn()
            throws Exception {
        // Given
        User formAccount = saveFormAccount();
        User readForSignIn = readForSignIn(formAccount);
        CompletableFuture<Boolean> sourceWrite = recordLoginSourceWrite(formAccount);
        MockServerWebExchange exchange = exchange();

        // When
        Mono<Void> handled = handleSsoSignIn(exchange, readForSignIn);

        StepVerifier.create(handled).expectComplete().verify(HANDLER_TIMEOUT);

        // Then
        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.FOUND);
        assertThat(sourceWrite.get(HANDLER_TIMEOUT.toSeconds(), TimeUnit.SECONDS))
                .isTrue();
        User afterSignIn = userRepository.findById(formAccount.getId()).block();
        assertThat(afterSignIn.getPassword()).isNull();
        assertThat(afterSignIn.getSource()).isEqualTo(LoginSource.GOOGLE);
        assertThat(afterSignIn.getEmailVerificationRequired()).isFalse();
        assertThat(afterSignIn.isBlocked()).isFalse();
        verify(userRepository, never()).save(any(User.class));
    }

    /** An enabled form account whose email is not verified, and that still needs verification. */
    private User saveFormAccount() {
        User user = new User();
        user.setEmail("success-handler-" + UUID.randomUUID() + "@example.com");
        user.setSource(LoginSource.FORM);
        user.setPassword(PASSWORD_HASH);
        user.setIsEnabled(true);
        user.setEmailVerified(false);
        user.setEmailVerificationRequired(true);
        user.setOrganizationId(
                organizationService.getCurrentUserOrganizationId().block());
        User saved = userRepository.save(user).block();
        savedUserIds.add(saved.getId());
        Mockito.clearInvocations(userRepository);
        return saved;
    }

    /** The copy the sign-in holds, read before any block. It is old enough not to count as a signup. */
    private User readForSignIn(User account) {
        User copy = userRepository.findById(account.getId()).block();
        copy.setCreatedAt(Instant.now().minus(Duration.ofDays(1)));
        Mockito.clearInvocations(userRepository);
        return copy;
    }

    /**
     * Completes with the result of the write that stores the new login source. The handler makes that write in the
     * background, after it returns.
     */
    @SuppressWarnings("unchecked")
    private CompletableFuture<Boolean> recordLoginSourceWrite(User account) {
        CompletableFuture<Boolean> written = new CompletableFuture<>();
        // The spy wraps the repository's interface proxy, so the real call goes through the spy's own default answer.
        Answer<Object> repositoryCall = (Answer<Object>)
                Mockito.mockingDetails(userRepository).getMockCreationSettings().getDefaultAnswer();
        Mockito.doAnswer(invocation -> ((Mono<Boolean>) repositoryCall.answer(invocation))
                        .doOnNext(written::complete)
                        .doOnError(written::completeExceptionally))
                .when(userRepository)
                .updateUnlessBlocked(eq(account.getId()), any(BridgeUpdate.class));
        return written;
    }

    private void block(User account) {
        User blocked = userRepository.findById(account.getId()).block();
        blocked.setIsBlocked(true);
        userRepository.save(blocked).block();
        Mockito.clearInvocations(userRepository);
    }

    /**
     * The whole success handler for a Google sign-in by {@code account}, with the sign-in in the security context as
     * the OAuth2 login filter leaves it.
     */
    private Mono<Void> handleSsoSignIn(MockServerWebExchange exchange, User account) {
        OAuth2AuthenticationToken signIn = new OAuth2AuthenticationToken(account, List.of(), "google");
        return authenticationSuccessHandler
                .onAuthenticationSuccess(webFilterExchange(exchange), signIn)
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(signIn));
    }

    private static MockServerWebExchange exchange() {
        return MockServerWebExchange.from(MockServerHttpRequest.get("http://localhost:8080/")
                .header(HttpHeaders.ORIGIN, "http://localhost:8080"));
    }

    private static WebFilterExchange webFilterExchange(MockServerWebExchange exchange) {
        return new WebFilterExchange(exchange, filterExchange -> Mono.empty());
    }
}
