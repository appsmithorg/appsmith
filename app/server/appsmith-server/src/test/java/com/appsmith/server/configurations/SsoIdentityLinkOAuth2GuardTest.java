package com.appsmith.server.configurations;

import com.appsmith.server.constants.FieldName;
import com.appsmith.server.domains.LoginSource;
import com.appsmith.server.domains.PermissionGroup;
import com.appsmith.server.domains.SsoIdentityLink;
import com.appsmith.server.domains.SsoIdentityLink.LinkedVia;
import com.appsmith.server.domains.User;
import com.appsmith.server.domains.UserState;
import com.appsmith.server.domains.Workspace;
import com.appsmith.server.dtos.SsoSignIn;
import com.appsmith.server.exceptions.AppsmithError;
import com.appsmith.server.exceptions.AppsmithException;
import com.appsmith.server.repositories.UserRepository;
import com.appsmith.server.services.OrganizationService;
import com.appsmith.server.services.SsoIdentityLinkService;
import com.appsmith.server.services.UserService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mongodb.MongoException;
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
import org.bson.Document;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.web.reactive.context.ReactiveWebApplicationContext;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.ReactiveMongoTemplate;
import org.springframework.data.mongodb.core.index.Index;
import org.springframework.data.mongodb.core.index.ReactiveIndexOperations;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.http.ResponseCookie;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.util.UriComponentsBuilder;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Signal;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;
import reactor.test.StepVerifier;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Supplier;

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
    private static final String ACCESS_TOKEN_PREFIX = "access-";
    private static final String SUBJECT_INDEX = "test_subject_unique";
    private static final Duration OVERLAP_TIMEOUT = Duration.ofSeconds(30);

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final RSAKey SIGNING_KEY = signingKey();

    /**
     * What the mock provider says about the user of each sign-in, by the authorization code of its callback: the ID
     * token and userinfo claims, or GitHub's user API. Kept per code, so two sign-ins can run at the same time.
     */
    private static final Map<String, IdpUser> IDP_USERS = new ConcurrentHashMap<>();

    private record IdpUser(Map<String, Object> claims, String nonce) {}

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

    @Autowired
    private UserService userService;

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
        acceptEveryLink();
        dropSubjectIndex();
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
        StepVerifier.create(userRepository
                        .findByEmailAndOrganizationId(email, organizationId)
                        .flatMap(account -> mongoTemplate.findOne(
                                Query.query(Criteria.where("userId").is(account.getId())), SsoIdentityLink.class)))
                .assertNext(link -> assertThat(link.getLinkedVia()).isEqualTo(LinkedVia.NEW_ACCOUNT))
                .verifyComplete();
    }

    @Test
    void should_writeNoAccount_when_theLinkOfANewAccountIsNotWritten() {
        // Given: the database refuses the link of this provider user
        String email = uniqueEmail("no-link");
        String subject = "no-link-" + UUID.randomUUID();
        long workspacesBefore = countOf(Workspace.class);
        long permissionGroupsBefore = countOf(PermissionGroup.class);
        refuseLinksOf(subject);

        // When
        WebTestClient.ResponseSpec response =
                callback(GOOGLE, googleClaims(subject, email, false)).response();

        // Then
        response.expectStatus().is5xxServerError();
        StepVerifier.create(userRepository.findByEmailAndOrganizationId(email, organizationId))
                .verifyComplete();
        StepVerifier.create(mongoTemplate.exists(
                        Query.query(Criteria.where("name").is(email + FieldName.SUFFIX_USER_MANAGEMENT_ROLE)),
                        PermissionGroup.class))
                .expectNext(false)
                .verifyComplete();
        StepVerifier.create(mongoTemplate.count(new Query(), Workspace.class))
                .expectNext(workspacesBefore)
                .verifyComplete();
        StepVerifier.create(mongoTemplate.count(new Query(), PermissionGroup.class))
                .expectNext(permissionGroupsBefore)
                .verifyComplete();
    }

    @Test
    void should_createTheAccount_when_theSameSignInIsRepeatedAfterItsLinkWasNotWritten() {
        // Given: a first sign-in whose link the database refused
        String email = uniqueEmail("retry");
        String subject = "retry-" + UUID.randomUUID();
        refuseLinksOf(subject);
        callback(GOOGLE, googleClaims(subject, email, false))
                .response()
                .expectStatus()
                .is5xxServerError();
        acceptEveryLink();

        // When
        SignIn signIn = signIn(GOOGLE, googleClaims(subject, email, false));

        // Then
        assertThat(signedInEmail(signIn)).isEqualToIgnoringCase(email);
    }

    @Test
    void should_refuseAndWriteNoAccount_when_theLinkOfANewAccountMeetsADuplicate() {
        // Given: a provider user that no account exists for, and a link write that meets a duplicate key
        String email = uniqueEmail("new-taken-link");
        String subject = "new-taken-link-" + UUID.randomUUID();
        duplicateTheLinkOf(subject);

        // When
        SignIn signIn = signIn(GOOGLE, googleClaims(subject, email, false));

        // Then
        assertRefused(signIn);
        StepVerifier.create(userRepository.findByEmailAndOrganizationId(email, organizationId))
                .verifyComplete();
    }

    @Test
    void should_keepThePasswordAndWriteNoLink_when_theLinkOfAnExistingAccountIsNotWritten() {
        // Given: an account with an unproven password, and a database that refuses the link of this provider user
        User account = formAccount(uniqueEmail("kept"), false);
        String subject = "kept-" + UUID.randomUUID();
        refuseLinksOf(subject);

        // When
        WebTestClient.ResponseSpec response = callback(GOOGLE, googleClaims(subject, account.getEmail(), true))
                .response();

        // Then
        response.expectStatus().is5xxServerError();
        assertPasswordAndSourceKept(account);
        assertLinks(account, 0);
    }

    @Test
    void should_refuseAndKeepThePassword_when_theLinkWriteMeetsADuplicate() {
        // Given: an account with an unproven password, and a link write that meets a duplicate key
        User account = formAccount(uniqueEmail("taken-link"), false);
        String subject = "taken-link-" + UUID.randomUUID();
        duplicateTheLinkOf(subject);

        // When
        SignIn signIn = signIn(GOOGLE, googleClaims(subject, account.getEmail(), true));

        // Then
        assertRefused(signIn);
        assertPasswordAndSourceKept(account);
        assertLinks(account, 0);
    }

    @Test
    void should_removeTheUnprovenPasswordAndLink_when_aVerifiedEmailReachesAnAccountWithAnUnverifiedEmail() {
        // Given
        User account = formAccount(uniqueEmail("unproven"), false);

        // When
        SignIn signIn = signIn(GOOGLE, googleClaims("unproven-" + UUID.randomUUID(), account.getEmail(), true));

        // Then
        assertThat(signedInEmail(signIn)).isEqualToIgnoringCase(account.getEmail());
        StepVerifier.create(userRepository.findById(account.getId()))
                .assertNext(after -> {
                    assertThat(after.getPassword()).isNull();
                    assertThat(after.getSource()).isEqualTo(LoginSource.GOOGLE);
                })
                .verifyComplete();
        assertLinks(account, 1);
    }

    @Test
    void should_keepTheOneLink_when_theProviderUserIsLinkedToTheSameAccountAgain() {
        // Given: an account linked to its provider user
        User account = formAccount(uniqueEmail("linked-twice"), true);
        SsoSignIn signIn =
                new SsoSignIn(GOOGLE, GOOGLE_ISSUER, "linked-twice-" + UUID.randomUUID(), account.getEmail(), true);
        StepVerifier.create(ssoIdentityLinkService.link(signIn, account, LinkedVia.VERIFIED_EMAIL, true))
                .expectNextCount(1)
                .verifyComplete();

        // When: the link is written again, as by a sign-in that read the account before the first one linked it
        Mono<User> again = ssoIdentityLinkService.link(signIn, account, LinkedVia.VERIFIED_EMAIL, true);

        // Then
        StepVerifier.create(again)
                .assertNext(linked -> assertThat(linked.getId()).isEqualTo(account.getId()))
                .verifyComplete();
        assertLinks(account, 1);
    }

    @Test
    void should_refuseAndWriteNoLink_when_theAccountIsBlockedAfterItWasRead() {
        // Given: an account that is blocked after the sign-in read it. Its email is verified, so linking it would
        // write nothing to the account, and only the account as it is stored now shows the block.
        User readBeforeTheBlock = formAccount(uniqueEmail("blocked-late"), true);
        StepVerifier.create(mongoTemplate.updateFirst(
                        Query.query(Criteria.where("id").is(readBeforeTheBlock.getId())),
                        Update.update(User.Fields.isBlocked, true),
                        User.class))
                .expectNextCount(1)
                .verifyComplete();
        SsoSignIn signIn = new SsoSignIn(
                GOOGLE, GOOGLE_ISSUER, "blocked-late-" + UUID.randomUUID(), readBeforeTheBlock.getEmail(), true);

        // When
        Mono<User> linked = ssoIdentityLinkService.link(signIn, readBeforeTheBlock, LinkedVia.VERIFIED_EMAIL, true);

        // Then
        StepVerifier.create(linked)
                .expectErrorSatisfies(
                        error -> assertThat(error).isInstanceOfSatisfying(AppsmithException.class, refused -> {
                            assertThat(refused.getError()).isEqualTo(AppsmithError.UNAUTHORIZED_ACCESS);
                            assertThat(refused.getMessage()).isEqualTo(AppsmithError.UNAUTHORIZED_ACCESS.getMessage());
                        }))
                .verify();
        assertPasswordAndSourceKept(readBeforeTheBlock);
        assertLinks(readBeforeTheBlock, 0);
    }

    @Test
    void should_removeTheUnprovenPassword_when_itWasSetAfterTheAccountWasRead() {
        // Given: an account that had no password when the sign-in read it, and has an unproven one now
        User account = formAccount(uniqueEmail("password-late"), false);
        User readBeforeThePassword = userRepository.findById(account.getId()).block();
        readBeforeThePassword.setPassword(null);
        SsoSignIn signIn =
                new SsoSignIn(GOOGLE, GOOGLE_ISSUER, "password-late-" + UUID.randomUUID(), account.getEmail(), true);

        // When
        Mono<User> linked = ssoIdentityLinkService.link(signIn, readBeforeThePassword, LinkedVia.VERIFIED_EMAIL, true);

        // Then
        StepVerifier.create(linked).expectNextCount(1).verifyComplete();
        StepVerifier.create(userRepository.findById(account.getId()))
                .assertNext(after -> assertThat(after.getPassword()).isNull())
                .verifyComplete();
        assertLinks(account, 1);
    }

    @Test
    void should_enableTheAccountRemoveItsPasswordAndLink_when_aVerifiedEmailReachesAnAccountThatIsNotEnabled() {
        // Given: an account that is not enabled yet and has an unproven password
        User account = formAccount(uniqueEmail("not-enabled"), false, false);

        // When
        SignIn signIn = signIn(GOOGLE, googleClaims("not-enabled-" + UUID.randomUUID(), account.getEmail(), true));

        // Then
        assertThat(signedInEmail(signIn)).isEqualToIgnoringCase(account.getEmail());
        StepVerifier.create(userRepository.findById(account.getId()))
                .assertNext(after -> {
                    assertThat(after.getIsEnabled()).isTrue();
                    assertThat(after.getPassword()).isNull();
                    assertThat(after.getSource()).isEqualTo(LoginSource.GOOGLE);
                    assertThat(after.getUpdatedAt()).isAfter(account.getUpdatedAt());
                })
                .verifyComplete();
        assertLinks(account, 1);
    }

    @Test
    void should_leaveTheAccountNotEnabled_when_itsLinkIsNotWritten() {
        // Given: an account that is not enabled yet, and a database that refuses the link of this provider user
        User account = formAccount(uniqueEmail("stays-not-enabled"), false, false);
        String subject = "stays-not-enabled-" + UUID.randomUUID();
        refuseLinksOf(subject);

        // When
        WebTestClient.ResponseSpec response = callback(GOOGLE, googleClaims(subject, account.getEmail(), true))
                .response();

        // Then
        response.expectStatus().is5xxServerError();
        StepVerifier.create(userRepository.findById(account.getId()))
                .assertNext(after -> assertThat(after.getIsEnabled()).isFalse())
                .verifyComplete();
        assertPasswordAndSourceKept(account);
        assertLinks(account, 0);
    }

    @Test
    void should_linkWithoutEnablingTheAccount_when_theLinkIsWrittenForACallerThatDecidesTheSignInItself() {
        // Given: an account that is not enabled yet
        User account = formAccount(uniqueEmail("linked-not-enabled"), true, false);
        SsoSignIn signIn = new SsoSignIn(
                GOOGLE, GOOGLE_ISSUER, "linked-not-enabled-" + UUID.randomUUID(), account.getEmail(), true);

        // When: the link is written through the service's link method, not by a sign-in the service decides
        Mono<User> linked = ssoIdentityLinkService.link(signIn, account, LinkedVia.VERIFIED_EMAIL, true);

        // Then
        StepVerifier.create(linked)
                .assertNext(returned -> assertThat(returned.getIsEnabled()).isFalse())
                .verifyComplete();
        StepVerifier.create(userRepository.findById(account.getId()))
                .assertNext(after -> assertThat(after.getIsEnabled()).isFalse())
                .verifyComplete();
        assertLinks(account, 1);
    }

    /**
     * The account is blocked after the admit check, the last check before it is linked. The first account needs no
     * change to be linked, the second would be enabled and lose its unproven password.
     */
    @ParameterizedTest
    @CsvSource({"true, true", "false, false"})
    void should_refuseAndChangeNothing_when_theAccountIsBlockedAfterTheAdmitCheck(
            boolean emailVerified, boolean enabled) {
        // Given
        User account = formAccount(uniqueEmail("blocked-at-link"), emailVerified, enabled);
        SsoSignIn signIn =
                new SsoSignIn(GOOGLE, GOOGLE_ISSUER, "blocked-at-link-" + UUID.randomUUID(), account.getEmail(), true);
        Function<User, Mono<User>> admitThenBlock = admitted -> mongoTemplate
                .updateFirst(
                        Query.query(Criteria.where("id").is(admitted.getId())),
                        Update.update(User.Fields.isBlocked, true),
                        User.class)
                .thenReturn(admitted);

        // When
        Mono<User> signedIn = ssoIdentityLinkService.findOrCreateUser(
                signIn, admitThenBlock, () -> Mono.error(new IllegalStateException("no create")));

        // Then
        StepVerifier.create(signedIn)
                .expectErrorSatisfies(
                        error -> assertThat(error).isInstanceOfSatisfying(AppsmithException.class, refused -> {
                            assertThat(refused.getError()).isEqualTo(AppsmithError.UNAUTHORIZED_ACCESS);
                            assertThat(refused.getMessage()).isEqualTo(AppsmithError.UNAUTHORIZED_ACCESS.getMessage());
                        }))
                .verify();
        StepVerifier.create(userRepository.findById(account.getId()))
                .assertNext(after -> {
                    assertThat(after.isBlocked()).isTrue();
                    assertThat(after.getIsEnabled()).isEqualTo(enabled);
                })
                .verifyComplete();
        assertPasswordAndSourceKept(account);
        assertLinks(account, 0);
    }

    @Test
    void should_endWithOneAccountAndOneLink_when_twoFirstSignInsOfOneProviderUserOverlap() {
        // Given: two sign-ins of a provider user that no account exists for. Both wait where the account is created,
        // inside their transactions, until the other one is there too.
        String email = uniqueEmail("overlap-new");
        SsoSignIn signIn = new SsoSignIn(GOOGLE, GOOGLE_ISSUER, "overlap-new-" + UUID.randomUUID(), email, false);
        Barrier bothCreate = new Barrier();
        AtomicInteger creations = new AtomicInteger();
        Supplier<Mono<User>> create =
                () -> bothCreate.hold(creations.incrementAndGet()).then(Mono.defer(() -> {
                    User newUser = new User();
                    newUser.setName(email);
                    newUser.setEmail(email);
                    newUser.setSource(LoginSource.GOOGLE);
                    newUser.setState(UserState.ACTIVATED);
                    newUser.setIsEnabled(true);
                    return userService.create(newUser);
                }));

        // When
        Mono<List<Signal<User>>> signIns =
                atTheSameTime(() -> ssoIdentityLinkService.findOrCreateUser(signIn, Mono::just, create));

        // Then: one reaches the account it created. The other is decided again and reaches that account too, or is
        // refused, or, when the first one's transaction outlasts every new decision, ends in the write conflict.
        StepVerifier.create(signIns)
                .assertNext(ended -> {
                    assertThat(ended).anyMatch(Signal::isOnNext);
                    assertThat(ended).allSatisfy(one -> {
                        if (one.isOnNext()) {
                            assertThat(one.get().getEmail()).isEqualToIgnoringCase(email);
                        } else if (!isLinkRefusal(one.getThrowable())) {
                            assertThat(isWriteConflict(one.getThrowable())).isTrue();
                            assertThat(creations.get()).isGreaterThan(2);
                        }
                    });
                })
                .expectComplete()
                .verify(OVERLAP_TIMEOUT);
        StepVerifier.create(mongoTemplate
                        .find(Query.query(Criteria.where("email").is(email)), User.class)
                        .flatMap(account -> mongoTemplate.count(
                                Query.query(Criteria.where("userId").is(account.getId())), LINKS)))
                .expectNext(1L)
                .verifyComplete();
    }

    @Test
    void should_endWithOneLinkAndNoUnprovenPassword_when_twoSignInsOfOneProviderUserReachOneAccountAtOnce() {
        // Given: two sign-ins of a provider user whose verified email an account with an unproven password has. Both
        // wait at the admit check, the last step before the account is linked, until the other one is there too.
        User account = formAccount(uniqueEmail("overlap-existing"), false);
        SsoSignIn signIn =
                new SsoSignIn(GOOGLE, GOOGLE_ISSUER, "overlap-existing-" + UUID.randomUUID(), account.getEmail(), true);
        Barrier bothAdmitted = new Barrier();

        // When
        Mono<List<Signal<User>>> signIns = atTheSameTime(() -> ssoIdentityLinkService.findOrCreateUser(
                signIn, bothAdmitted::hold, () -> Mono.error(new IllegalStateException("no create"))));

        // Then: both reach the account, the one that wrote second through the link of the first
        StepVerifier.create(signIns)
                .assertNext(ended -> assertThat(ended).allSatisfy(one -> {
                    assertThat(one.isOnNext()).isTrue();
                    assertThat(one.get().getEmail()).isEqualToIgnoringCase(account.getEmail());
                }))
                .expectComplete()
                .verify(OVERLAP_TIMEOUT);
        StepVerifier.create(userRepository.findById(account.getId()))
                .assertNext(after -> assertThat(after.getPassword()).isNull())
                .verifyComplete();
        assertLinks(account, 1);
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
        Callback callback = callback(registration, claims);
        EntityExchangeResult<byte[]> answer = callback.response()
                .expectStatus()
                .is3xxRedirection()
                .expectBody()
                .returnResult();
        URI location = answer.getResponseHeaders().getLocation();
        String path = location.getRawPath() + (location.getRawQuery() == null ? "" : "?" + location.getRawQuery());
        return new SignIn(path, sessionOf(answer, callback.startSession()));
    }

    /** The answer to the provider's callback, and the session the login started with. */
    private record Callback(WebTestClient.ResponseSpec response, String startSession) {}

    /** Starts the login and answers the provider's callback. */
    private Callback callback(String registration, Map<String, Object> claims) {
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
        String code = "code-" + UUID.randomUUID();
        IDP_USERS.put(code, new IdpUser(claims, nonce == null ? null : decoded(nonce.get(0))));
        String startSession = sessionOf(start, null);

        WebTestClient.ResponseSpec response = webTestClient
                .get()
                .uri(builder -> builder.path("/login/oauth2/code/" + registration)
                        .queryParam("code", "{code}")
                        .queryParam("state", "{state}")
                        .build(code, state))
                .cookie("SESSION", startSession)
                .exchange();
        return new Callback(response, startSession);
    }

    /** Runs the sign-in twice at the same time and returns how each one ended. */
    private static Mono<List<Signal<User>>> atTheSameTime(Supplier<Mono<User>> signIn) {
        Mono<Signal<User>> one =
                Mono.defer(signIn).subscribeOn(Schedulers.boundedElastic()).materialize();
        return Mono.zip(one, one, List::of);
    }

    /** Holds its first two callers until both have arrived. Later callers, as of a new decision, pass at once. */
    private static final class Barrier {

        private final AtomicInteger arrived = new AtomicInteger();
        private final Sinks.Empty<Void> bothArrived = Sinks.empty();

        <T> Mono<T> hold(T value) {
            if (arrived.incrementAndGet() == 2) {
                bothArrived.tryEmitEmpty();
            }
            return bothArrived.asMono().thenReturn(value);
        }
    }

    private static boolean isLinkRefusal(Throwable error) {
        return error instanceof AppsmithException refused
                && refused.getError() == AppsmithError.SSO_ACCOUNT_LINK_REFUSED;
    }

    /** A conflict between two transactions that wrote the same document, as MongoDB labels it. */
    private static boolean isWriteConflict(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof MongoException mongoError
                    && mongoError.hasErrorLabel(MongoException.TRANSIENT_TRANSACTION_ERROR_LABEL)) {
                return true;
            }
        }
        return false;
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
        return formAccount(email, emailVerified, true);
    }

    /** A form account; one that is not enabled is as an invited account is before its first sign-in. */
    private User formAccount(String email, boolean emailVerified, boolean enabled) {
        User user = new User();
        user.setEmail(email);
        user.setName(email);
        user.setPassword(passwordEncoder.encode(PASSWORD));
        user.setSource(LoginSource.FORM);
        user.setState(UserState.ACTIVATED);
        user.setIsEnabled(enabled);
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

    private void assertPasswordAndSourceKept(User account) {
        StepVerifier.create(userRepository.findById(account.getId()))
                .assertNext(after -> {
                    assertThat(after.getPassword()).isEqualTo(account.getPassword());
                    assertThat(after.getSource()).isEqualTo(account.getSource());
                })
                .verifyComplete();
    }

    private void assertLinks(User account, long expected) {
        StepVerifier.create(
                        mongoTemplate.count(Query.query(Criteria.where("userId").is(account.getId())), LINKS))
                .expectNext(expected)
                .verifyComplete();
    }

    /**
     * Makes the link write of this provider user meet a duplicate key that the lookup before it does not see, as when
     * another sign-in of the provider user writes its link in between: a unique index on the subject, and a link of
     * another issuer with the same subject.
     */
    private void duplicateTheLinkOf(String subject) {
        mongoTemplate
                .indexOps(LINKS)
                .createIndex(
                        new Index().on("subject", Sort.Direction.ASC).unique().named(SUBJECT_INDEX))
                .block();
        SsoIdentityLink other = new SsoIdentityLink();
        other.setId("other-" + UUID.randomUUID());
        other.setOrganizationId(organizationId);
        other.setProvider(GOOGLE);
        other.setIssuer("https://other-issuer.example.test");
        other.setSubject(subject);
        other.setUserId(
                ssoAccount(uniqueEmail("other-owner"), LoginSource.GOOGLE).getId());
        other.setLinkedVia(LinkedVia.NEW_ACCOUNT);
        mongoTemplate.insert(other).block();
    }

    private void dropSubjectIndex() {
        ReactiveIndexOperations indexes = mongoTemplate.indexOps(LINKS);
        indexes.getIndexInfo()
                .filter(index -> SUBJECT_INDEX.equals(index.getName()))
                .flatMap(index -> indexes.dropIndex(SUBJECT_INDEX))
                .then()
                .block();
    }

    /** Makes the database refuse a link of this provider user, as a write that fails. */
    private void refuseLinksOf(String subject) {
        setLinkValidator(new Document("subject", new Document("$ne", subject)));
    }

    private void acceptEveryLink() {
        setLinkValidator(new Document());
    }

    private void setLinkValidator(Document validator) {
        mongoTemplate
                .executeCommand(new Document("collMod", LINKS).append("validator", validator))
                .block();
    }

    private long countOf(Class<?> type) {
        return mongoTemplate.count(new Query(), type).block();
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
                    String code = codeOf(request.getBody().readUtf8());
                    return json("{\"access_token\":\"" + ACCESS_TOKEN_PREFIX + code
                            + "\",\"token_type\":\"Bearer\",\"expires_in\":300,"
                            + "\"scope\":\"openid profile email\",\"id_token\":\"" + idToken(IDP_USERS.get(code))
                            + "\"}");
                }
                if (path.startsWith("/github/token")) {
                    String code = codeOf(request.getBody().readUtf8());
                    return json("{\"access_token\":\"" + ACCESS_TOKEN_PREFIX + code
                            + "\",\"token_type\":\"Bearer\",\"scope\":\"read:user\"}");
                }
                if (path.startsWith("/google/jwks")) {
                    return json(new JWKSet(SIGNING_KEY.toPublicJWK()).toString());
                }
                if (path.startsWith("/google/user") || path.startsWith("/github/user")) {
                    String authorization = request.getHeader("Authorization");
                    String code = authorization.substring(
                            authorization.indexOf(ACCESS_TOKEN_PREFIX) + ACCESS_TOKEN_PREFIX.length());
                    try {
                        return json(JSON.writeValueAsString(IDP_USERS.get(code).claims()));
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

    /** The authorization code in the form body of a token request. */
    private static String codeOf(String tokenRequest) {
        return UriComponentsBuilder.fromUriString("?" + tokenRequest)
                .build()
                .getQueryParams()
                .getFirst("code");
    }

    private static String idToken(IdpUser user) {
        Instant now = Instant.now();
        JWTClaimsSet.Builder builder = new JWTClaimsSet.Builder()
                .issuer(GOOGLE_ISSUER)
                .audience(GOOGLE_CLIENT_ID)
                .issueTime(Date.from(now))
                .expirationTime(Date.from(now.plusSeconds(300)))
                .claim("nonce", user.nonce());
        user.claims().forEach(builder::claim);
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
