package com.appsmith.server.configurations;

import com.appsmith.server.domains.LoginSource;
import com.appsmith.server.domains.SsoIdentityLink;
import com.appsmith.server.domains.SsoIdentityLink.LinkedVia;
import com.appsmith.server.domains.User;
import com.appsmith.server.domains.UserState;
import com.appsmith.server.dtos.SsoSignIn;
import com.appsmith.server.exceptions.AppsmithError;
import com.appsmith.server.exceptions.AppsmithException;
import com.appsmith.server.repositories.UserRepository;
import com.appsmith.server.services.OrganizationService;
import com.appsmith.server.services.SsoIdentityLinkService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import mockwebserver3.Dispatcher;
import mockwebserver3.MockResponse;
import mockwebserver3.MockWebServer;
import mockwebserver3.RecordedRequest;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.web.reactive.context.ReactiveWebApplicationContext;
import org.springframework.data.mongodb.core.ReactiveMongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.http.ResponseCookie;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.util.UriComponentsBuilder;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.reactive.server.SecurityMockServerConfigurers.springSecurity;

/**
 * GHSA-gm5p-mxj2-wgxp: a Google or GitHub sign-in reaches an existing account only through the provider user it
 * signed in with before, or an email the provider verified.
 *
 * <p>Drives the real login start ({@code /oauth2/authorization/{registration}}) and callback
 * ({@code /login/oauth2/code/{registration}}) through the security filter chain, against a mock identity provider.
 * Google signs in with OpenID Connect, with ID tokens signed by a key the mock publishes; GitHub signs in with OAuth2
 * and its user API. Who is signed in afterwards is read from {@code /api/v1/users/me} with the session the callback
 * returned.
 */
@SpringBootTest
@DisplayName("GHSA-gm5p-mxj2-wgxp: Google and GitHub sign-ins reach an existing account only through a link or a"
        + " verified email")
class SsoIdentityLinkOAuth2GuardTest {

    private static final String GOOGLE = "google";
    private static final String GITHUB = "github";
    private static final String GOOGLE_CLIENT_ID = "sso-link-test-google";
    private static final String GOOGLE_ISSUER = "https://accounts.google.com";
    private static final String ADMIN_EMAIL = "sso.instance.admin@example.test";
    private static final String ADMIN_GITHUB_LOGIN = "sso-instance-admin-login";
    private static final String PASSWORD = "Correct-Horse-1";
    private static final String LINKS = "ssoIdentityLink";

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final RSAKey SIGNING_KEY = signingKey();

    /** What the mock provider says about its user next: the ID token and userinfo claims, or GitHub's user API. */
    private static final AtomicReference<Map<String, Object>> NEXT_CLAIMS = new AtomicReference<>(Map.of());

    private static final AtomicReference<String> NEXT_NONCE = new AtomicReference<>();

    private static final MockWebServer IDP = startIdp();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        String base = "http://127.0.0.1:" + IDP.getPort();
        for (String registration : List.of(GOOGLE, GITHUB)) {
            String provider = "spring.security.oauth2.client.provider." + registration;
            registry.add(provider + ".authorization-uri", () -> base + "/" + registration + "/authorize");
            registry.add(provider + ".token-uri", () -> base + "/" + registration + "/token");
            registry.add(provider + ".user-info-uri", () -> base + "/" + registration + "/user");
        }
        registry.add("spring.security.oauth2.client.provider.google.jwk-set-uri", () -> base + "/google/jwks");
        registry.add("spring.security.oauth2.client.registration.google.client-id", () -> GOOGLE_CLIENT_ID);
        registry.add("spring.security.oauth2.client.registration.google.client-secret", () -> "google-secret");
        registry.add("spring.security.oauth2.client.registration.github.client-id", () -> "sso-link-test-github");
        registry.add("spring.security.oauth2.client.registration.github.client-secret", () -> "github-secret");
        registry.add("admin.emails", () -> ADMIN_EMAIL + "," + ADMIN_GITHUB_LOGIN);
    }

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private OrganizationService organizationService;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private ReactiveMongoTemplate mongoTemplate;

    @Autowired
    private SsoIdentityLinkService ssoIdentityLinkService;

    private WebTestClient webTestClient;

    private String organizationId;

    @BeforeEach
    void setUp(ReactiveWebApplicationContext context) {
        webTestClient = WebTestClient.bindToApplicationContext(context)
                .apply(springSecurity())
                .configureClient()
                .build();
        organizationId = organizationService.getCurrentUserOrganizationId().block();
        clearLinks();
    }

    @AfterEach
    void tearDown() {
        clearLinks();
    }

    @AfterAll
    static void stopIdp() throws IOException {
        IDP.shutdown();
    }

    @Test
    void should_refuseSignInAndKeepThePassword_when_anUnverifiedEmailMatchesAFormAccount() {
        // Given
        String email = uniqueEmail("form-user");
        User existing = formAccount(email, false);

        // When
        SignIn signIn = signIn(GOOGLE, googleClaims("other-subject", email, false));

        // Then
        assertRefused(signIn);
        assertThat(signedInEmail(signIn)).isNotEqualToIgnoringCase(email);
        StepVerifier.create(userRepository.findById(existing.getId()))
                .assertNext(after -> {
                    assertThat(after.getPassword()).isEqualTo(existing.getPassword());
                    assertThat(after.getSource()).isEqualTo(LoginSource.FORM);
                })
                .verifyComplete();
    }

    @Test
    void should_refuseSignIn_when_theProviderSendsNoEmailVerifiedClaim() {
        // Given
        String email = uniqueEmail("no-claim");
        User existing = formAccount(email, false);
        Map<String, Object> claims = new HashMap<>(googleClaims("other-subject", email, false));
        claims.remove("email_verified");

        // When
        SignIn signIn = signIn(GOOGLE, claims);

        // Then
        assertRefused(signIn);
        StepVerifier.create(userRepository.findById(existing.getId()))
                .assertNext(after -> assertThat(after.getPassword()).isEqualTo(existing.getPassword()))
                .verifyComplete();
    }

    @Test
    void should_signInToTheLinkedAccount_when_theLinkedSubjectArrivesWithAnotherEmail() {
        // Given: the subject linked itself to the account with a verified email
        String email = uniqueEmail("linked");
        formAccount(email, true);
        assertThat(signedInEmail(signIn(GOOGLE, googleClaims("linked-subject", email, true))))
                .isEqualToIgnoringCase(email);

        // When: the provider now sends another, unverified email for the same subject
        SignIn signIn = signIn(GOOGLE, googleClaims("linked-subject", uniqueEmail("renamed"), false));

        // Then
        assertThat(signedInEmail(signIn)).isEqualToIgnoringCase(email);
    }

    @Test
    void should_refuseAnotherSubject_when_itClaimsTheEmailOfALinkedAccountUnverified() {
        // Given
        String email = uniqueEmail("taken");
        formAccount(email, true);
        assertThat(signedInEmail(signIn(GOOGLE, googleClaims("owner-subject", email, true))))
                .isEqualToIgnoringCase(email);

        // When
        SignIn signIn = signIn(GOOGLE, googleClaims("intruder-subject", email, false));

        // Then
        assertRefused(signIn);
        assertThat(signedInEmail(signIn)).isNotEqualToIgnoringCase(email);
    }

    @Test
    void should_linkTheAccountAndKeepItsPassword_when_theEmailIsVerifiedOnBothSides() {
        // Given
        String email = uniqueEmail("verified");
        User account = formAccount(email, true);

        // When
        SignIn signIn = signIn(GOOGLE, googleClaims("verified-subject", email, true));

        // Then
        assertThat(signedInEmail(signIn)).isEqualToIgnoringCase(email);
        StepVerifier.create(userRepository.findById(account.getId()))
                .assertNext(after -> {
                    assertThat(after.getPassword()).isEqualTo(account.getPassword());
                    assertThat(after.getSource()).isEqualTo(LoginSource.FORM);
                })
                .verifyComplete();
    }

    @Test
    void should_createTheAccount_when_noAccountHasTheEmail() {
        // Given
        String email = uniqueEmail("newcomer");

        // When
        SignIn signIn = signIn(GOOGLE, googleClaims("newcomer-subject", email, false));

        // Then
        assertThat(signedInEmail(signIn)).isEqualToIgnoringCase(email);
    }

    @Test
    void should_refuseANewAccountForAnAdminEmail_when_theEmailIsUnverified() {
        // Given: no account has the admin email, so the sign-in would create one
        StepVerifier.create(userRepository.findByEmailAndOrganizationId(ADMIN_EMAIL, organizationId))
                .verifyComplete();

        // When
        SignIn signIn = signIn(GOOGLE, googleClaims("admin-squatter", ADMIN_EMAIL, false));

        // Then
        assertRefused(signIn);
        StepVerifier.create(userRepository.findByEmailAndOrganizationId(ADMIN_EMAIL, organizationId))
                .verifyComplete();
    }

    @Test
    void should_refuseAnotherGithubUser_when_itSignsInWithTheLoginOfAnAccountGithubCreated() {
        // Given: a GitHub user's first sign-in created the account named by its login
        String login = uniqueLogin("octo");
        assertThat(signedInEmail(signIn(GITHUB, githubUser(1001, login)))).isEqualToIgnoringCase(login);

        // When: another GitHub user signs in with that login
        SignIn signIn = signIn(GITHUB, githubUser(2002, login));

        // Then
        assertRefused(signIn);
        assertThat(signedInEmail(signIn)).isNotEqualToIgnoringCase(login);
    }

    @Test
    void should_signInToTheGithubAccount_when_itsGithubUserSignsInWithANewLogin() {
        // Given
        String login = uniqueLogin("renamer");
        assertThat(signedInEmail(signIn(GITHUB, githubUser(3003, login)))).isEqualToIgnoringCase(login);

        // When: the same GitHub user signs in after changing their login
        SignIn signIn = signIn(GITHUB, githubUser(3003, uniqueLogin("renamed")));

        // Then
        assertThat(signedInEmail(signIn)).isEqualToIgnoringCase(login);
    }

    @Test
    void should_signInToTheGithubAccount_when_theAccountWasCreatedBeforeIdentityLinks() {
        // Given: an account a GitHub sign-in created before identity links existed
        String login = uniqueLogin("legacy");
        ssoAccount(login, LoginSource.GITHUB);

        // When
        SignIn signIn = signIn(GITHUB, githubUser(4004, login));

        // Then
        assertThat(signedInEmail(signIn)).isEqualToIgnoringCase(login);
    }

    @Test
    void should_refuseAGithubSignIn_when_theUnlinkedAccountIsAnInstanceAdmins() {
        // Given: an instance admin's account that no GitHub user is linked to
        User admin = ssoAccount(ADMIN_GITHUB_LOGIN, LoginSource.GITHUB);

        // When
        SignIn signIn = signIn(GITHUB, githubUser(5005, ADMIN_GITHUB_LOGIN));

        // Then
        assertRefused(signIn);
        assertThat(signedInEmail(signIn)).isNotEqualToIgnoringCase(ADMIN_GITHUB_LOGIN);
        StepVerifier.create(mongoTemplate.exists(
                        Query.query(Criteria.where("userId").is(admin.getId())), LINKS))
                .expectNext(false)
                .verifyComplete();
    }

    @Test
    void should_refuseASecondGithubUser_when_theAccountIsAlreadyLinkedToOne() {
        // Given: an account linked to its GitHub user
        User account = ssoAccount(uniqueLogin("octo"), LoginSource.GITHUB);
        StepVerifier.create(ssoIdentityLinkService.link(
                        github("1001", account.getEmail()), account, LinkedVia.NEW_ACCOUNT, false))
                .expectNextCount(1)
                .verifyComplete();

        // When: another GitHub user's link to it is written without the check before it, as at two sign-ins at once
        Mono<User> second = ssoIdentityLinkService.link(
                github("2002", account.getEmail()), account, LinkedVia.GITHUB_ACCOUNT, false);

        // Then
        StepVerifier.create(second)
                .expectErrorSatisfies(
                        error -> assertThat(error).isInstanceOfSatisfying(AppsmithException.class, refused -> {
                            assertThat(refused.getError()).isEqualTo(AppsmithError.SSO_ACCOUNT_LINK_REFUSED);
                            assertThat(refused.getMessage())
                                    .isEqualTo(AppsmithError.SSO_ACCOUNT_LINK_REFUSED.getMessage());
                        }))
                .verify();
    }

    // ---------------------------------------------------------------------------------------------
    // Sign-in through the mock identity provider
    // ---------------------------------------------------------------------------------------------

    private record SignIn(String location, String session) {}

    private SignIn signIn(String registration, Map<String, Object> claims) {
        EntityExchangeResult<byte[]> start = webTestClient
                .get()
                .uri("/oauth2/authorization/" + registration)
                .exchange()
                .expectStatus()
                .is3xxRedirection()
                .expectBody()
                .returnResult();
        URI authorize = start.getResponseHeaders().getLocation();
        Map<String, List<String>> query =
                UriComponentsBuilder.fromUri(authorize).build().getQueryParams();
        String state = decoded(query.get("state").get(0));
        List<String> nonce = query.get("nonce");
        NEXT_NONCE.set(nonce == null ? null : decoded(nonce.get(0)));
        NEXT_CLAIMS.set(claims);
        String startSession = sessionOf(start, null);

        EntityExchangeResult<byte[]> callback = webTestClient
                .get()
                .uri(builder -> builder.path("/login/oauth2/code/" + registration)
                        .queryParam("code", "{code}")
                        .queryParam("state", "{state}")
                        .build("code-" + UUID.randomUUID(), state))
                .cookie("SESSION", startSession)
                .exchange()
                .expectStatus()
                .is3xxRedirection()
                .expectBody()
                .returnResult();
        URI location = callback.getResponseHeaders().getLocation();
        String path = location.getRawPath() + (location.getRawQuery() == null ? "" : "?" + location.getRawQuery());
        return new SignIn(path, sessionOf(callback, startSession));
    }

    /** The sign-in went back to the login page with the reason, as the login page shows it. */
    private static void assertRefused(SignIn signIn) {
        assertThat(signIn.location()).startsWith("/user/login?error=true");
        assertThat(decoded(signIn.location())).contains(AppsmithError.SSO_ACCOUNT_LINK_REFUSED.getMessage());
    }

    private String signedInEmail(SignIn signIn) {
        byte[] body = webTestClient
                .get()
                .uri("/api/v1/users/me")
                .cookie("SESSION", signIn.session())
                .exchange()
                .expectStatus()
                .isOk()
                .expectBody()
                .returnResult()
                .getResponseBody();
        String json = new String(body, StandardCharsets.UTF_8);
        try {
            return JSON.readTree(json).path("data").path("email").asText();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String sessionOf(EntityExchangeResult<byte[]> result, String fallback) {
        ResponseCookie cookie = result.getResponseCookies().getFirst("SESSION");
        return cookie == null || cookie.getValue().isEmpty() ? fallback : cookie.getValue();
    }

    private static String decoded(String value) {
        return URLDecoder.decode(value, StandardCharsets.UTF_8);
    }

    private static Map<String, Object> googleClaims(String subject, String email, boolean emailVerified) {
        Map<String, Object> claims = new HashMap<>();
        claims.put("sub", subject);
        claims.put("email", email);
        claims.put("email_verified", emailVerified);
        claims.put("name", "Test " + subject);
        return claims;
    }

    /** What GitHub's user API answers: the numeric user ID, which a user keeps, and the login, which they can change. */
    private static Map<String, Object> githubUser(long id, String login) {
        return Map.of("id", id, "login", login, "name", "Test " + login);
    }

    // ---------------------------------------------------------------------------------------------
    // Fixtures
    // ---------------------------------------------------------------------------------------------

    private static SsoSignIn github(String githubUserId, String login) {
        return new SsoSignIn(GITHUB, SsoIdentityLink.GITHUB_ISSUER, githubUserId, login, null);
    }

    private static String uniqueEmail(String label) {
        return label + "." + UUID.randomUUID().toString().substring(0, 8) + "@example.test";
    }

    /** A GitHub login: GitHub sends it in place of an email, and it has no {@code @}. */
    private static String uniqueLogin(String label) {
        return label + "-" + UUID.randomUUID().toString().substring(0, 8);
    }

    private User formAccount(String email, boolean emailVerified) {
        User user = new User();
        user.setEmail(email);
        user.setName(email);
        user.setPassword(passwordEncoder.encode(PASSWORD));
        user.setSource(LoginSource.FORM);
        user.setState(UserState.ACTIVATED);
        user.setIsEnabled(true);
        user.setEmailVerified(emailVerified);
        user.setOrganizationId(organizationId);
        return userRepository.save(user).block();
    }

    private User ssoAccount(String email, LoginSource source) {
        User user = new User();
        user.setEmail(email);
        user.setName(email);
        user.setSource(source);
        user.setState(UserState.ACTIVATED);
        user.setIsEnabled(true);
        user.setOrganizationId(organizationId);
        return userRepository.save(user).block();
    }

    private void clearLinks() {
        mongoTemplate.remove(new Query(), LINKS).block();
        mongoTemplate
                .remove(Query.query(Criteria.where("email").in(ADMIN_EMAIL, ADMIN_GITHUB_LOGIN)), User.class)
                .block();
    }

    // ---------------------------------------------------------------------------------------------
    // Mock identity provider
    // ---------------------------------------------------------------------------------------------

    private static RSAKey signingKey() {
        try {
            return new RSAKeyGenerator(2048).keyID("sso-link-test").generate();
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
    }

    private static MockWebServer startIdp() {
        MockWebServer server = new MockWebServer();
        server.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) {
                String path = request.getPath() == null ? "" : request.getPath();
                if (path.startsWith("/google/token")) {
                    return json("{\"access_token\":\"access-" + UUID.randomUUID()
                            + "\",\"token_type\":\"Bearer\",\"expires_in\":300,"
                            + "\"scope\":\"openid profile email\",\"id_token\":\"" + idToken() + "\"}");
                }
                if (path.startsWith("/github/token")) {
                    return json("{\"access_token\":\"access-" + UUID.randomUUID()
                            + "\",\"token_type\":\"Bearer\",\"scope\":\"read:user\"}");
                }
                if (path.startsWith("/google/jwks")) {
                    return json(new JWKSet(SIGNING_KEY.toPublicJWK()).toString());
                }
                if (path.startsWith("/google/user") || path.startsWith("/github/user")) {
                    try {
                        return json(JSON.writeValueAsString(NEXT_CLAIMS.get()));
                    } catch (JsonProcessingException e) {
                        throw new IllegalStateException(e);
                    }
                }
                return new MockResponse().setResponseCode(404);
            }
        });
        try {
            server.start();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return server;
    }

    private static MockResponse json(String body) {
        return new MockResponse().setHeader("Content-Type", "application/json").setBody(body);
    }

    private static String idToken() {
        Instant now = Instant.now();
        JWTClaimsSet.Builder builder = new JWTClaimsSet.Builder()
                .issuer(GOOGLE_ISSUER)
                .audience(GOOGLE_CLIENT_ID)
                .issueTime(Date.from(now))
                .expirationTime(Date.from(now.plusSeconds(300)))
                .claim("nonce", NEXT_NONCE.get());
        NEXT_CLAIMS.get().forEach(builder::claim);
        SignedJWT jwt = new SignedJWT(
                new JWSHeader.Builder(JWSAlgorithm.RS256)
                        .keyID(SIGNING_KEY.getKeyID())
                        .build(),
                builder.build());
        try {
            jwt.sign(new RSASSASigner(SIGNING_KEY));
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
        return jwt.serialize();
    }
}
