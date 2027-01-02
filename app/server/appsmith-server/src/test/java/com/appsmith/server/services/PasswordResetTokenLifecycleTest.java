package com.appsmith.server.services;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.read.ListAppender;
import com.appsmith.external.helpers.EncryptionHelper;
import com.appsmith.server.constants.FieldName;
import com.appsmith.server.domains.LoginSource;
import com.appsmith.server.domains.PasswordResetToken;
import com.appsmith.server.domains.User;
import com.appsmith.server.dtos.ResetUserPasswordDTO;
import com.appsmith.server.exceptions.AppsmithError;
import com.appsmith.server.exceptions.AppsmithException;
import com.appsmith.server.helpers.SecureBaseUrlResolver;
import com.appsmith.server.repositories.PasswordResetTokenRepository;
import com.appsmith.server.repositories.UserRepository;
import com.appsmith.server.services.ce.UserServiceCEImpl;
import org.apache.hc.core5.http.NameValuePair;
import org.apache.hc.core5.net.WWWFormCodec;
import org.awaitility.Awaitility;
import org.bson.Document;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.mongodb.core.ReactiveMongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.data.redis.connection.ReactiveRedisConnectionFactory;
import org.springframework.data.redis.core.ReactiveRedisOperations;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Signal;
import reactor.core.publisher.Sinks;
import reactor.test.StepVerifier;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static com.appsmith.server.helpers.ValidationUtils.LOGIN_PASSWORD_MAX_LENGTH;
import static com.appsmith.server.helpers.ValidationUtils.LOGIN_PASSWORD_MIN_LENGTH;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.springframework.data.mongodb.core.query.Criteria.where;

/**
 * A password reset link is a credential. It stays out of the server log, it stops working when its time is up, it
 * works once, and the other sessions of the account end before the reset reports success.
 */
@SpringBootTest
class PasswordResetTokenLifecycleTest {

    private static final String BASE_URL = "https://my-instance.example.com";
    private static final String OLD_PASSWORD = "Old-Password-1234";
    private static final String NEW_PASSWORD = "New-Password-1234";
    private static final String LOG_CAPTURE_CHECK = "password-reset-log-capture-check";
    private static final String TOKEN_COLLECTION = "passwordResetToken";
    private static final String ADMINISTRATOR_ID = "id-of-an-instance-administrator";

    @Autowired
    private UserService userService;

    @MockitoSpyBean
    private UserRepository userRepository;

    @Autowired
    private OrganizationService organizationService;

    @MockitoSpyBean
    private PasswordResetTokenRepository passwordResetTokenRepository;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private ReactiveMongoTemplate mongoTemplate;

    @MockitoSpyBean
    private EmailService emailService;

    @MockitoSpyBean
    private SecureBaseUrlResolver secureBaseUrlResolver;

    @MockitoSpyBean
    private SessionUserService sessionUserService;

    @Autowired
    private ReactiveRedisOperations<String, Object> redisOperations;

    @Autowired
    private ReactiveRedisConnectionFactory redisConnectionFactory;

    private final List<User> savedAccounts = new ArrayList<>();

    private Logger serverLogger;
    private Level previousLevel;
    private ListAppender<ILoggingEvent> logAppender;

    @AfterEach
    void tearDown() {
        try {
            savedAccounts.forEach(user -> {
                mongoTemplate.remove(tokenQuery(user), TOKEN_COLLECTION).block();
                userRepository.deleteById(user.getId()).block();
            });
            savedAccounts.clear();
        } finally {
            // Other tests share this logger. It gets its level back also when the cleanup above fails.
            if (serverLogger != null) {
                serverLogger.detachAppender(logAppender);
                serverLogger.setLevel(previousLevel);
                serverLogger = null;
            }
        }
    }

    @Test
    @DisplayName("GHSA-667p-c39j-c3ph")
    void should_writeNoResetTokenOrLinkToLog_when_passwordResetIsRequested() {
        // Given
        User account = saveActiveAccount();
        ListAppender<ILoggingEvent> logs = captureServerLogsAtDebug();
        LoggerFactory.getLogger(UserServiceCEImpl.class).debug(LOG_CAPTURE_CHECK);

        // When
        String resetLink = requestResetLink(account);

        // Then
        String encryptedToken = encryptedTokenOf(resetLink);
        String rawToken = rawTokenOf(encryptedToken);

        // The reset still works: the emailed link verifies.
        StepVerifier.create(userService.verifyPasswordResetToken(encryptedToken))
                .expectNext(true)
                .verifyComplete();

        // The capture is live, and no captured event carries the token or the link.
        List<String> logged = logs.list.stream()
                .map(PasswordResetTokenLifecycleTest::renderLogEvent)
                .toList();
        assertThat(logged).anyMatch(line -> line.contains(LOG_CAPTURE_CHECK));
        assertThat(logged).noneMatch(line -> line.contains(rawToken));
        assertThat(logged).noneMatch(line -> line.contains(encryptedToken));
        assertThat(logged).noneMatch(line -> line.contains(resetLink));
    }

    @Test
    void should_storeExpiryFifteenMinutesAhead_when_passwordResetIsRequested() {
        // Given
        User account = saveActiveAccount();
        Instant before = Instant.now();

        // When
        requestResetLink(account);

        // Then
        Document stored = mongoTemplate
                .findOne(tokenQuery(account), Document.class, TOKEN_COLLECTION)
                .block();
        assertThat(stored).isNotNull();
        assertThat(stored.getDate("expiresAt")).isNotNull();
        assertThat(stored.getDate("expiresAt").toInstant())
                .isBetween(
                        before.plus(Duration.ofMinutes(15)).minusSeconds(1),
                        Instant.now().plus(Duration.ofMinutes(15)).plusSeconds(1));
    }

    @ParameterizedTest(name = "expiry is {0}")
    @ValueSource(strings = {"PAST", "MISSING"})
    void should_refuseToken_when_expiryIsPastOrMissing(String expiry) {
        // Given
        User account = saveActiveAccount();
        String encryptedToken = requestEncryptedToken(account);
        setExpiry(account, "PAST".equals(expiry) ? Instant.now().minusSeconds(1) : null);

        // When
        Mono<Boolean> verification = userService.verifyPasswordResetToken(encryptedToken);
        Mono<Boolean> reset = userService.resetPasswordAfterForgotPassword(encryptedToken, newPassword());

        // Then
        StepVerifier.create(verification).expectNext(false).verifyComplete();
        StepVerifier.create(reset)
                .expectErrorSatisfies(PasswordResetTokenLifecycleTest::assertInvalidPasswordReset)
                .verify();
        assertPassword(account, OLD_PASSWORD);
    }

    @ParameterizedTest(name = "the account already has a token document: {0}")
    @ValueSource(booleans = {true, false})
    void should_keepAdministratorLink_when_forgotPasswordReadTheTokenBeforeTheLinkWasIssued(boolean hasTokenDocument) {
        // Given
        User account = saveActiveAccount();
        if (hasTokenDocument) {
            requestResetLink(account);
        }
        ResetUserPasswordDTO request = forgotPasswordRequest(account);
        AtomicReference<String> administratorLink = new AtomicReference<>();
        runAfterNextTokenRead(
                account,
                userService
                        .createPasswordResetLink(account, BASE_URL, ADMINISTRATOR_ID)
                        .doOnNext(link -> administratorLink.set(link.url())));

        // When
        Mono<Boolean> forgotPassword = userService.forgotPasswordTokenGenerate(request);

        // Then
        StepVerifier.create(forgotPassword).expectNext(true).verifyComplete();
        Mockito.verify(emailService, Mockito.never()).sendForgotPasswordEmail(any(), any(), any());
        assertThat(storedTokenDocument(account).getString("issuedBy")).isEqualTo(ADMINISTRATOR_ID);
        StepVerifier.create(userService.verifyPasswordResetToken(encryptedTokenOf(administratorLink.get())))
                .expectNext(true)
                .verifyComplete();
    }

    @Test
    void should_sendForgotPasswordEmail_when_unexpiredAdministratorLinkBelongsToAnOlderAccountOfTheSameEmail() {
        // Given
        User account = saveActiveAccount();
        userService.createPasswordResetLink(account, BASE_URL, ADMINISTRATOR_ID).block();
        User replacement = replaceWithNewAccountOfTheSameEmail(account);

        // When
        // The helper fails when no email is sent.
        String encryptedToken = requestEncryptedToken(replacement);

        // Then
        Document stored = storedTokenDocument(replacement);
        assertThat(stored.getString("userId")).isEqualTo(replacement.getId());
        assertThat(stored.getString("issuedBy")).isNull();
        StepVerifier.create(userService.resetPasswordAfterForgotPassword(encryptedToken, newPassword()))
                .expectNext(true)
                .verifyComplete();
        assertPassword(replacement, NEW_PASSWORD);
    }

    @ParameterizedTest(name = "an administrator link was issued for the new account first: {0}")
    @ValueSource(booleans = {false, true})
    void should_sendForgotPasswordEmail_when_olderAccountOfTheSameEmailUsedUpItsRequests(
            boolean administratorLinkFirst) {
        // Given
        User account = saveActiveAccount();
        requestResetLink(account);
        requestResetLink(account);
        requestResetLink(account);
        assertThat(storedTokenDocument(account).getInteger("requestCount")).isEqualTo(3);
        User replacement = replaceWithNewAccountOfTheSameEmail(account);
        if (administratorLinkFirst) {
            // The link is over, so it no longer holds forgot password back.
            userService
                    .createPasswordResetLink(replacement, BASE_URL, ADMINISTRATOR_ID)
                    .block();
            setExpiry(replacement, Instant.now().minusSeconds(1));
        }

        // When
        // The helper fails when no email is sent.
        requestResetLink(replacement);

        // Then
        Document stored = storedTokenDocument(replacement);
        assertThat(stored.getString("userId")).isEqualTo(replacement.getId());
        assertThat(stored.getInteger("requestCount")).isEqualTo(1);
    }

    @Test
    void should_issueAdministratorLink_when_forgotPasswordSavedATokenAfterTheLinkReadTheDocument() {
        // Given
        User account = saveActiveAccount();
        requestResetLink(account);
        ResetUserPasswordDTO request = forgotPasswordRequest(account);
        Mockito.clearInvocations(passwordResetTokenRepository);
        runAfterNextTokenRead(account, userService.forgotPasswordTokenGenerate(request));

        // When
        String administratorLink = userService
                .createPasswordResetLink(account, BASE_URL, ADMINISTRATOR_ID)
                .block()
                .url();

        // Then
        Mockito.verify(emailService).sendForgotPasswordEmail(any(), any(), any());
        // One save of the forgot-password request, one refused save of the link, and the save after the new read.
        Mockito.verify(passwordResetTokenRepository, Mockito.times(3)).save(any());
        StepVerifier.create(userService.verifyPasswordResetToken(encryptedTokenOf(administratorLink)))
                .expectNext(true)
                .verifyComplete();
    }

    @ParameterizedTest(name = "the new link has an issuer: {0}")
    @ValueSource(booleans = {false, true})
    void should_renewTheCreationTimeOfTheTokenDocument_when_anotherTokenIsIssued(boolean hasIssuer) {
        // Given
        // The database deletes a token document two days after its creation time.
        User account = saveActiveAccount();
        requestResetLink(account);
        Instant almostTwoDaysAgo = Instant.now().minus(Duration.ofHours(47));
        mongoTemplate
                .updateFirst(
                        tokenQuery(account),
                        new Update().set("createdAt", Date.from(almostTwoDaysAgo)),
                        TOKEN_COLLECTION)
                .block();
        assertThat(storedTokenDocument(account).getDate("createdAt").toInstant())
                .isBefore(Instant.now().minus(Duration.ofHours(46)));

        // When
        if (hasIssuer) {
            userService
                    .createPasswordResetLink(account, BASE_URL, ADMINISTRATOR_ID)
                    .block();
        } else {
            requestResetLink(account);
        }

        // Then
        assertThat(storedTokenDocument(account).getDate("createdAt").toInstant())
                .isAfter(Instant.now().minus(Duration.ofMinutes(5)));
    }

    @Test
    void should_issueToken_when_documentWasSavedBeforeItHadAVersion() {
        // Given
        User account = saveActiveAccount();
        requestResetLink(account);
        mongoTemplate
                .updateFirst(tokenQuery(account), new Update().unset("version"), TOKEN_COLLECTION)
                .block();
        assertThat(storedTokenDocument(account)).doesNotContainKey("version");

        // When
        String encryptedToken = requestEncryptedToken(account);

        // Then
        assertThat(storedTokenDocument(account).getLong("version")).isZero();
        StepVerifier.create(userService.verifyPasswordResetToken(encryptedToken))
                .expectNext(true)
                .verifyComplete();
    }

    @Test
    void should_refuseToken_when_documentHasTheShapeOfAnOlderServer() {
        // Given
        User account = saveActiveAccount();
        String encryptedToken = requestEncryptedToken(account);
        mongoTemplate
                .updateFirst(
                        tokenQuery(account),
                        new Update()
                                .rename("tokenHashV2", "tokenHash")
                                .unset("expiresAt")
                                .unset("userId"),
                        TOKEN_COLLECTION)
                .block();

        // When
        Mono<Boolean> verification = userService.verifyPasswordResetToken(encryptedToken);
        Mono<Boolean> reset = userService.resetPasswordAfterForgotPassword(encryptedToken, newPassword());

        // Then
        StepVerifier.create(verification).expectNext(false).verifyComplete();
        StepVerifier.create(reset)
                .expectErrorSatisfies(error -> {
                    assertThat(error).isInstanceOf(AppsmithException.class);
                    assertThat(((AppsmithException) error).getError()).isEqualTo(AppsmithError.GENERIC_BAD_REQUEST);
                    assertThat(error).hasMessage(AppsmithError.GENERIC_BAD_REQUEST.getMessage(FieldName.TOKEN));
                })
                .verify();
        assertPassword(account, OLD_PASSWORD);
    }

    @Test
    void should_refuseSecondReset_when_tokenWasAlreadyUsed() {
        // Given
        User account = saveActiveAccount();
        String encryptedToken = requestEncryptedToken(account);
        StepVerifier.create(userService.resetPasswordAfterForgotPassword(encryptedToken, newPassword()))
                .expectNext(true)
                .verifyComplete();

        // When
        User secondPassword = new User();
        secondPassword.setPassword("Second-Password-1234");
        Mono<Boolean> secondReset = userService.resetPasswordAfterForgotPassword(encryptedToken, secondPassword);

        // Then
        StepVerifier.create(secondReset)
                .expectErrorSatisfies(PasswordResetTokenLifecycleTest::assertInvalidPasswordReset)
                .verify();
        assertPassword(account, NEW_PASSWORD);
    }

    @Test
    void should_allowExactlyOneReset_when_sameTokenIsUsedTwiceAtOnce() {
        // Given
        User account = saveActiveAccount();
        String encryptedToken = requestEncryptedToken(account);

        HeldResets held = holdResetsAfterTokenCheck(account);

        // When
        // Each reset ends in a signal, so the error of one reset does not cancel the other.
        Flux<Signal<Boolean>> bothResets = Flux.merge(
                userService
                        .resetPasswordAfterForgotPassword(encryptedToken, newPassword())
                        .materialize(),
                userService
                        .resetPasswordAfterForgotPassword(encryptedToken, newPassword())
                        .materialize());

        // Then
        StepVerifier.create(bothResets)
                .then(() -> {
                    // Both requests have passed the token check before either one uses the token up.
                    held.awaitArrivals(2);
                    held.release();
                })
                .recordWith(ArrayList::new)
                .expectNextCount(2)
                // The two resets finish in any order.
                .consumeRecordedWith(outcomes -> {
                    assertThat(outcomes)
                            .filteredOn(Signal::isOnNext)
                            .singleElement()
                            .satisfies(signal -> assertThat(signal.get()).isTrue());
                    assertThat(outcomes)
                            .filteredOn(Signal::isOnError)
                            .singleElement()
                            .satisfies(signal -> assertInvalidPasswordReset(signal.getThrowable()));
                })
                .expectComplete()
                .verify(Duration.ofSeconds(30));
        assertPassword(account, NEW_PASSWORD);
    }

    @Test
    void should_refuseReset_when_tokenExpiresAfterTheCheckAndBeforeItIsUsed() {
        // Given
        User account = saveActiveAccount();
        String encryptedToken = requestEncryptedToken(account);
        HeldResets held = holdResetsAfterTokenCheck(account);

        // When
        Mono<Boolean> reset = userService
                .resetPasswordAfterForgotPassword(encryptedToken, newPassword())
                .cache();
        reset.subscribe(result -> {}, error -> {});
        held.awaitArrivals(1);
        setExpiry(account, Instant.now().minusSeconds(1));
        held.release();

        // Then
        StepVerifier.create(reset)
                .expectErrorSatisfies(PasswordResetTokenLifecycleTest::assertInvalidPasswordReset)
                .verify(Duration.ofSeconds(30));
        assertPassword(account, OLD_PASSWORD);
    }

    @Test
    void should_keepLinkUsable_when_newPasswordIsRefused() {
        // Given
        User account = saveActiveAccount();
        String encryptedToken = requestEncryptedToken(account);
        User tooShort = new User();
        tooShort.setPassword("short");

        // When
        Mono<Boolean> refused = userService.resetPasswordAfterForgotPassword(encryptedToken, tooShort);

        // Then
        StepVerifier.create(refused)
                .expectErrorSatisfies(error -> {
                    assertThat(error).isInstanceOf(AppsmithException.class);
                    assertThat(((AppsmithException) error).getError()).isEqualTo(AppsmithError.INVALID_PASSWORD_LENGTH);
                    assertThat(error)
                            .hasMessage(AppsmithError.INVALID_PASSWORD_LENGTH.getMessage(
                                    LOGIN_PASSWORD_MIN_LENGTH, LOGIN_PASSWORD_MAX_LENGTH));
                })
                .verify();
        assertPassword(account, OLD_PASSWORD);
        StepVerifier.create(userService.resetPasswordAfterForgotPassword(encryptedToken, newPassword()))
                .expectNext(true)
                .verifyComplete();
        assertPassword(account, NEW_PASSWORD);
    }

    @Test
    void should_refuseEarlierLink_when_newerLinkWasRequested() {
        // Given
        User account = saveActiveAccount();
        String earlierToken = requestEncryptedToken(account);
        String newerToken = requestEncryptedToken(account);

        // When
        Mono<Boolean> earlier = userService.verifyPasswordResetToken(earlierToken);
        Mono<Boolean> newer = userService.verifyPasswordResetToken(newerToken);

        // Then
        StepVerifier.create(earlier).expectNext(false).verifyComplete();
        StepVerifier.create(newer).expectNext(true).verifyComplete();
    }

    @Test
    void should_endOtherSessionsBeforeReportingSuccess_when_resetSucceeds() {
        // Given
        User account = saveActiveAccount();
        String encryptedToken = requestEncryptedToken(account);
        AtomicBoolean sessionsEnded = new AtomicBoolean(false);
        Mockito.doReturn(Mono.delay(Duration.ofMillis(300))
                        .doOnNext(tick -> sessionsEnded.set(true))
                        .then())
                .when(sessionUserService)
                .logoutAllSessions(account.getEmail());

        // When
        Mono<Boolean> reset = userService.resetPasswordAfterForgotPassword(encryptedToken, newPassword());

        // Then
        StepVerifier.create(reset.map(result -> result && sessionsEnded.get()))
                .expectNext(true)
                .verifyComplete();
    }

    @Test
    void should_reportFailure_when_otherSessionsCannotBeEnded() {
        // Given
        User account = saveActiveAccount();
        String encryptedToken = requestEncryptedToken(account);
        Mockito.doReturn(Mono.error(new IllegalStateException("session store is down")))
                .when(sessionUserService)
                .logoutAllSessions(account.getEmail());

        // When
        Mono<Boolean> reset = userService.resetPasswordAfterForgotPassword(encryptedToken, newPassword());

        // Then
        StepVerifier.create(reset)
                .expectErrorSatisfies(error -> {
                    assertThat(error).isInstanceOf(AppsmithException.class);
                    assertThat(((AppsmithException) error).getError()).isEqualTo(AppsmithError.INTERNAL_SERVER_ERROR);
                    assertThat(error).hasMessage(AppsmithError.INTERNAL_SERVER_ERROR.getMessage());
                })
                .verify();
        // The password is already changed and the link is used up, so the person signs in with the new password.
        assertPassword(account, NEW_PASSWORD);
        StepVerifier.create(userService.resetPasswordAfterForgotPassword(encryptedToken, newPassword()))
                .expectErrorSatisfies(PasswordResetTokenLifecycleTest::assertInvalidPasswordReset)
                .verify();
    }

    @Test
    void should_resetPassword_when_anotherSessionEntryCannotBeRead() {
        // Given
        User account = saveActiveAccount();
        String encryptedToken = requestEncryptedToken(account);
        String unreadableSessionKey = "spring:session:sessions:unreadable-" + UUID.randomUUID();
        redisOperations
                .opsForHash()
                .put(unreadableSessionKey, "sessionAttr:SPRING_SECURITY_CONTEXT", "not a security context")
                .block();

        try {
            // When
            Mono<Boolean> reset = userService.resetPasswordAfterForgotPassword(encryptedToken, newPassword());

            // Then
            StepVerifier.create(reset).expectNext(true).verifyComplete();
            assertPassword(account, NEW_PASSWORD);
        } finally {
            redisOperations.delete(unreadableSessionKey).block();
        }
    }

    /**
     * A value that is no serialized object, and a session value of Appsmith that holds no session. The message
     * shows that the error comes from the stored value, and not from another part of the read.
     */
    @ParameterizedTest(name = "the stored value is \"{0}\"")
    @CsvSource({
        "not a serialized object, org.springframework.data.redis.serializer.SerializationException,"
                + " Cannot deserialize",
        "appsmith-session:null, java.lang.IllegalArgumentException, 'Could not deserialize user session, got null'"
    })
    void should_resetPassword_when_anotherSessionEntryCannotBeDeserialized(
            String storedValue, Class<? extends Throwable> readError, String readErrorMessage) {
        // Given
        User account = saveActiveAccount();
        String encryptedToken = requestEncryptedToken(account);
        String unreadableSessionKey = "spring:session:sessions:unreadable-" + UUID.randomUUID();
        new ReactiveStringRedisTemplate(redisConnectionFactory)
                .opsForHash()
                .put(unreadableSessionKey, "sessionAttr:SPRING_SECURITY_CONTEXT", storedValue)
                .block();

        try {
            // The stored value cannot be deserialized, so this test reaches the handler for that error.
            StepVerifier.create(redisOperations.opsForHash().entries(unreadableSessionKey))
                    .expectErrorSatisfies(
                            error -> assertThat(error).isInstanceOf(readError).hasMessageContaining(readErrorMessage))
                    .verify();

            // When
            Mono<Boolean> reset = userService.resetPasswordAfterForgotPassword(encryptedToken, newPassword());

            // Then
            StepVerifier.create(reset).expectNext(true).verifyComplete();
            assertPassword(account, NEW_PASSWORD);
        } finally {
            redisOperations.delete(unreadableSessionKey).block();
        }
    }

    @Test
    void should_storeTokenHashWhereAnOlderServerDoesNotReadIt_when_tokenIsIssued() {
        // Given
        User account = saveActiveAccount();
        mongoTemplate
                .insert(
                        new Document("email", account.getEmail())
                                .append("organizationId", account.getOrganizationId())
                                .append("tokenHash", "hash-from-an-older-server")
                                .append("requestCount", 1)
                                .append("firstRequestTime", new Date()),
                        TOKEN_COLLECTION)
                .block();

        // When
        String encryptedToken = requestEncryptedToken(account);

        // Then
        Document stored = mongoTemplate
                .findOne(tokenQuery(account), Document.class, TOKEN_COLLECTION)
                .block();
        assertThat(stored).isNotNull().doesNotContainKey("tokenHash");
        assertThat(passwordEncoder.matches(rawTokenOf(encryptedToken), stored.getString("tokenHashV2")))
                .isTrue();
    }

    @ParameterizedTest(name = "the link has an issuer: {0}")
    @ValueSource(booleans = {false, true})
    void should_refuseLink_when_accountWasReplacedByAnotherWithTheSameEmail(boolean hasIssuer) {
        // Given
        User account = saveActiveAccount();
        // A link with no issuer comes from a forgot-password request.
        String encryptedToken = hasIssuer
                ? encryptedTokenOf(userService
                        .createPasswordResetLink(account, BASE_URL, ADMINISTRATOR_ID)
                        .block()
                        .url())
                : requestEncryptedToken(account);
        User replacement = replaceWithNewAccountOfTheSameEmail(account);

        // When
        Mono<Boolean> reset = userService.resetPasswordAfterForgotPassword(encryptedToken, newPassword());

        // Then
        StepVerifier.create(reset)
                .expectErrorSatisfies(PasswordResetTokenLifecycleTest::assertInvalidPasswordReset)
                .verify();
        assertPassword(replacement, OLD_PASSWORD);
    }

    @Test
    void should_refuseLinkFromEmergencyCommand_when_accountIsNotAnInstanceAdministrator() {
        // Given
        User account = saveActiveAccount();
        String encryptedToken = encryptedTokenOf(userService
                .createPasswordResetLink(account, BASE_URL, FieldName.ACCOUNT_RECOVERY_ISSUER_EMERGENCY_COMMAND)
                .block()
                .url());

        // When
        Mono<Boolean> reset = userService.resetPasswordAfterForgotPassword(encryptedToken, newPassword());

        // Then
        StepVerifier.create(reset)
                .expectErrorSatisfies(PasswordResetTokenLifecycleTest::assertInvalidPasswordReset)
                .verify();
        assertPassword(account, OLD_PASSWORD);
    }

    /** Deletes the account and saves a new one with the same email, as when a person is removed and added again. */
    private User replaceWithNewAccountOfTheSameEmail(User account) {
        userRepository.deleteById(account.getId()).block();
        User replacement = new User();
        replacement.setEmail(account.getEmail());
        replacement.setIsEnabled(true);
        replacement.setSource(LoginSource.FORM);
        replacement.setPassword(passwordEncoder.encode(OLD_PASSWORD));
        replacement.setOrganizationId(account.getOrganizationId());
        User saved = userRepository.save(replacement).block();
        savedAccounts.add(saved);
        return saved;
    }

    private User saveActiveAccount() {
        String organizationId =
                organizationService.getCurrentUserOrganizationId().block();
        User user = new User();
        user.setEmail("reset-" + UUID.randomUUID() + "@example.com");
        user.setIsEnabled(true);
        user.setSource(LoginSource.FORM);
        user.setPassword(passwordEncoder.encode(OLD_PASSWORD));
        user.setOrganizationId(organizationId);
        User saved = userRepository.save(user).block();
        savedAccounts.add(saved);
        return saved;
    }

    /** Requests a reset through the service and returns the link that the service hands to the email sender. */
    private String requestResetLink(User account) {
        ResetUserPasswordDTO request = forgotPasswordRequest(account);

        StepVerifier.create(userService.forgotPasswordTokenGenerate(request))
                .expectNext(true)
                .verifyComplete();

        ArgumentCaptor<String> resetLink = ArgumentCaptor.forClass(String.class);
        Mockito.verify(emailService).sendForgotPasswordEmail(eq(account.getEmail()), resetLink.capture(), eq(BASE_URL));
        return resetLink.getValue();
    }

    /** Stubs the base URL and the email sender, and returns a forgot-password request for the account. */
    private ResetUserPasswordDTO forgotPasswordRequest(User account) {
        Mockito.doReturn(Mono.just(BASE_URL)).when(secureBaseUrlResolver).resolveSecureBaseUrl(BASE_URL);
        Mockito.doReturn(Mono.just(true)).when(emailService).sendForgotPasswordEmail(any(), any(), any());
        Mockito.clearInvocations(emailService);
        ResetUserPasswordDTO request = new ResetUserPasswordDTO();
        request.setEmail(account.getEmail());
        request.setBaseUrl(BASE_URL);
        return request;
    }

    /**
     * Makes the next read of the account's token document return what is stored now, but only after the other
     * request has finished. So the reader holds a copy from before the other request. Later reads are not held.
     */
    private void runAfterNextTokenRead(User account, Mono<?> otherRequest) {
        // The repository is an interface proxy with no real method to call, so the reads go to the database.
        Mono<PasswordResetToken> read =
                Mono.defer(() -> mongoTemplate.findOne(tokenQuery(account), PasswordResetToken.class));
        AtomicBoolean isNextRead = new AtomicBoolean(true);
        Mockito.doAnswer(invocation -> isNextRead.compareAndSet(true, false)
                        ? read.map(Optional::of)
                                .defaultIfEmpty(Optional.empty())
                                .flatMap(copy -> otherRequest.then(Mono.justOrEmpty(copy)))
                        : read)
                .when(passwordResetTokenRepository)
                .findByEmailAndOrganizationId(eq(account.getEmail()), any());
    }

    private Document storedTokenDocument(User account) {
        Document stored = mongoTemplate
                .findOne(tokenQuery(account), Document.class, TOKEN_COLLECTION)
                .block();
        assertThat(stored).isNotNull();
        return stored;
    }

    private String requestEncryptedToken(User account) {
        return encryptedTokenOf(requestResetLink(account));
    }

    private static String encryptedTokenOf(String resetLink) {
        return resetLink.substring(resetLink.indexOf("token=") + "token=".length());
    }

    private static String rawTokenOf(String encryptedToken) {
        return WWWFormCodec.parse(EncryptionHelper.decrypt(encryptedToken), StandardCharsets.UTF_8).stream()
                .filter(pair -> "token".equals(pair.getName()))
                .map(NameValuePair::getValue)
                .findFirst()
                .orElseThrow();
    }

    /** Writes the stored expiry directly, so a test can place a token in the past. null removes the expiry. */
    private void setExpiry(User account, Instant expiresAt) {
        Update update = expiresAt == null
                ? new Update().unset("expiresAt")
                : new Update().set("expiresAt", Date.from(expiresAt));
        mongoTemplate.updateFirst(tokenQuery(account), update, TOKEN_COLLECTION).block();
    }

    private static Query tokenQuery(User account) {
        return new Query(
                where("email").is(account.getEmail()).and("organizationId").is(account.getOrganizationId()));
    }

    private static User newPassword() {
        User passwordHolder = new User();
        passwordHolder.setPassword(NEW_PASSWORD);
        return passwordHolder;
    }

    /**
     * Holds every reset of the account at the account lookup. The lookup runs after the token is checked and before
     * the token is used up, so a test can decide what happens between those two steps.
     */
    private HeldResets holdResetsAfterTokenCheck(User account) {
        HeldResets held = new HeldResets();
        // The repository is an interface proxy with no real method to call, so the held lookup reads the account
        // by id once it is released.
        Mono<User> lookup = Mono.defer(() -> userRepository.findById(account.getId()));
        Mockito.doAnswer(invocation -> {
                    held.arrivals.incrementAndGet();
                    return held.released.asMono().then(lookup);
                })
                .when(userRepository)
                .findByEmailAndOrganizationId(eq(account.getEmail()), any());
        return held;
    }

    private static class HeldResets {
        private final AtomicInteger arrivals = new AtomicInteger();
        private final Sinks.One<Boolean> released = Sinks.one();

        void awaitArrivals(int expected) {
            Awaitility.await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertThat(arrivals)
                    .hasValue(expected));
        }

        void release() {
            released.tryEmitValue(true);
        }
    }

    private void assertPassword(User account, String expectedPassword) {
        User stored = userRepository.findById(account.getId()).block();
        assertThat(stored).isNotNull();
        assertThat(passwordEncoder.matches(expectedPassword, stored.getPassword()))
                .isTrue();
    }

    private static void assertInvalidPasswordReset(Throwable error) {
        assertThat(error).isInstanceOf(AppsmithException.class);
        assertThat(((AppsmithException) error).getError()).isEqualTo(AppsmithError.INVALID_PASSWORD_RESET);
        assertThat(error).hasMessage(AppsmithError.INVALID_PASSWORD_RESET.getMessage());
    }

    /**
     * Captures every event of the server's loggers at DEBUG. The test profile sets the root logger to error, so
     * without this the debug statements never run and the log assertion could not fail.
     */
    private ListAppender<ILoggingEvent> captureServerLogsAtDebug() {
        serverLogger = (Logger) LoggerFactory.getLogger("com.appsmith.server");
        previousLevel = serverLogger.getLevel();
        logAppender = new ListAppender<>();
        logAppender.start();
        serverLogger.setLevel(Level.DEBUG);
        serverLogger.addAppender(logAppender);
        return logAppender;
    }

    /** Joins the message, the arguments and the error text of one event, so a credential cannot hide in any of them. */
    private static String renderLogEvent(ILoggingEvent event) {
        String arguments = event.getArgumentArray() == null ? "" : Arrays.toString(event.getArgumentArray());
        // The text of the whole error, with every cause and suppressed error, as Logback prints it.
        String error = ThrowableProxyUtil.asString(event.getThrowableProxy());
        return String.join(" ", event.getFormattedMessage(), arguments, error);
    }
}
