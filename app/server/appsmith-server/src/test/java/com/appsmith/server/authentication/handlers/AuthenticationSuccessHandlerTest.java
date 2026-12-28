package com.appsmith.server.authentication.handlers;

import com.appsmith.server.constants.RateLimitConstants;
import com.appsmith.server.domains.LoginSource;
import com.appsmith.server.domains.User;
import com.appsmith.server.helpers.ce.bridge.BridgeUpdate;
import com.appsmith.server.ratelimiting.RateLimitService;
import com.appsmith.server.repositories.UserRepository;
import com.appsmith.server.services.OrganizationService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.security.web.server.WebFilterExchange;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.web.server.WebSession;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.security.web.server.context.WebSessionServerSecurityContextRepository.DEFAULT_SPRING_SECURITY_CONTEXT_ATTR_NAME;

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

    @MockitoSpyBean
    private RateLimitService rateLimitService;

    @Autowired
    private OrganizationService organizationService;

    private final List<String> savedUserIds = new ArrayList<>();

    @AfterEach
    void tearDown() {
        Mockito.reset(userRepository, rateLimitService);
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
                webFilterExchange(),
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
    void should_endTheSessionAndFail_when_theAccountCannotBeReadAfterAFormLogin() {
        // Given: the session a form login stored, and an account that cannot be read to check its password again
        User formAccount = saveFormAccount();
        User readForSignIn = readForSignIn(formAccount);
        Authentication authentication =
                UsernamePasswordAuthenticationToken.authenticated(readForSignIn, null, List.of());
        WebFilterExchange webFilterExchange = webFilterExchange();
        WebSession session = storedSession(webFilterExchange, authentication);
        IllegalStateException databaseDown = new IllegalStateException("the database is down");
        Mockito.doReturn(Mono.error(databaseDown)).when(userRepository).findById(formAccount.getId());

        // When
        Mono<Void> handled = authenticationSuccessHandler
                .onAuthenticationSuccess(webFilterExchange, authentication)
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(authentication));

        // Then: the login fails, its session is not left signed in, and no step of a completed login ran
        StepVerifier.create(handled)
                .expectErrorSatisfies(error -> assertThat(error).isSameAs(databaseDown))
                .verify(HANDLER_TIMEOUT);
        assertThat(session.getAttributes()).doesNotContainKey(DEFAULT_SPRING_SECURITY_CONTEXT_ATTR_NAME);
        assertThat(session.isExpired()).isTrue();
        verify(rateLimitService, never()).resetCounter(anyString(), anyString());
    }

    @Test
    void should_refuseTheFormLoginBeforeAnyOtherStep_when_theAccountNoLongerHoldsAPassword() {
        // Given: the session a form login stored, and an account whose password was removed after the login read it
        User formAccount = saveFormAccount();
        User readForSignIn = readForSignIn(formAccount);
        removePassword(formAccount);
        Authentication authentication =
                UsernamePasswordAuthenticationToken.authenticated(readForSignIn, null, List.of());
        WebFilterExchange webFilterExchange = webFilterExchange();
        WebSession session = storedSession(webFilterExchange, authentication);

        // When
        Mono<Void> handled = authenticationSuccessHandler
                .onAuthenticationSuccess(webFilterExchange, authentication)
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(authentication));

        // Then: the login is answered as a failed one, its session is ended, and no step of a completed login ran
        StepVerifier.create(handled).expectComplete().verify(HANDLER_TIMEOUT);
        assertThat(webFilterExchange.getExchange().getResponse().getHeaders().getLocation())
                .hasToString("/user/login?error=true");
        assertThat(session.getAttributes()).doesNotContainKey(DEFAULT_SPRING_SECURITY_CONTEXT_ATTR_NAME);
        assertThat(session.isExpired()).isTrue();
        verify(rateLimitService, never()).resetCounter(anyString(), anyString());
    }

    @Test
    void should_completeTheFormLogin_when_theAccountStillHoldsItsPassword() {
        // Given: the session a form login stored, and an account that holds the password the login was checked with
        User formAccount = saveFormAccount();
        User readForSignIn = readForSignIn(formAccount);
        Authentication authentication =
                UsernamePasswordAuthenticationToken.authenticated(readForSignIn, null, List.of());
        WebFilterExchange webFilterExchange = webFilterExchange();
        WebSession session = storedSession(webFilterExchange, authentication);

        // When
        Mono<Void> handled = authenticationSuccessHandler
                .onAuthenticationSuccess(webFilterExchange, authentication)
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(authentication));

        // Then: the steps of a completed login ran, and the session stays signed in
        StepVerifier.create(handled).expectComplete().verify(HANDLER_TIMEOUT);
        verify(rateLimitService).resetCounter(RateLimitConstants.BUCKET_KEY_FOR_LOGIN_API, formAccount.getEmail());
        assertThat(session.getAttributes()).containsKey(DEFAULT_SPRING_SECURITY_CONTEXT_ATTR_NAME);
        assertThat(session.isExpired()).isFalse();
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

    /** Removes the stored password, as a first SSO sign-in does for one whose holder never proved the email. */
    private void removePassword(User account) {
        Mono<User> saved = userRepository.findById(account.getId()).flatMap(stored -> {
            stored.setPassword(null);
            return userRepository.save(stored);
        });
        StepVerifier.create(saved).expectNextCount(1).verifyComplete();
        Mockito.clearInvocations(userRepository);
    }

    /** The session of the exchange, signed in and saved, as a form login leaves it before the handler runs. */
    private static WebSession storedSession(WebFilterExchange webFilterExchange, Authentication authentication) {
        AtomicReference<WebSession> stored = new AtomicReference<>();
        Mono<Void> saved = webFilterExchange.getExchange().getSession().flatMap(session -> {
            session.getAttributes()
                    .put(DEFAULT_SPRING_SECURITY_CONTEXT_ATTR_NAME, new SecurityContextImpl(authentication));
            stored.set(session);
            return session.save();
        });
        StepVerifier.create(saved).verifyComplete();
        return stored.get();
    }

    private void block(User account) {
        User blocked = userRepository.findById(account.getId()).block();
        blocked.setIsBlocked(true);
        userRepository.save(blocked).block();
        Mockito.clearInvocations(userRepository);
    }

    private static WebFilterExchange webFilterExchange() {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("http://localhost:8080/")
                .header(HttpHeaders.ORIGIN, "http://localhost:8080"));
        return new WebFilterExchange(exchange, filterExchange -> Mono.empty());
    }
}
