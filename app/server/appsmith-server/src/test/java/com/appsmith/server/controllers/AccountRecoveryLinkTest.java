package com.appsmith.server.controllers;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.read.ListAppender;
import com.appsmith.external.helpers.EncryptionHelper;
import com.appsmith.server.configurations.CommonConfig;
import com.appsmith.server.constants.RateLimitConstants;
import com.appsmith.server.domains.LoginSource;
import com.appsmith.server.domains.OrganizationConfiguration;
import com.appsmith.server.domains.PermissionGroup;
import com.appsmith.server.domains.User;
import com.appsmith.server.domains.Workspace;
import com.appsmith.server.dtos.InviteUsersDTO;
import com.appsmith.server.dtos.ResetUserPasswordDTO;
import com.appsmith.server.exceptions.AppsmithError;
import com.appsmith.server.exceptions.AppsmithException;
import com.appsmith.server.helpers.SecureBaseUrlResolver;
import com.appsmith.server.helpers.UserUtils;
import com.appsmith.server.ratelimiting.RateLimitService;
import com.appsmith.server.repositories.PermissionGroupRepository;
import com.appsmith.server.repositories.UserRepository;
import com.appsmith.server.services.EmailService;
import com.appsmith.server.services.OrganizationService;
import com.appsmith.server.services.SessionUserService;
import com.appsmith.server.services.UserService;
import com.appsmith.server.services.WorkspaceService;
import com.appsmith.server.solutions.UserAndAccessManagementService;
import com.fasterxml.jackson.databind.JsonNode;
import org.apache.hc.core5.http.NameValuePair;
import org.apache.hc.core5.net.WWWFormCodec;
import org.bson.Document;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.web.context.reactive.ReactiveWebApplicationContext;
import org.springframework.data.mongodb.core.ReactiveMongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.springframework.data.mongodb.core.query.Criteria.where;
import static org.springframework.security.test.web.reactive.server.SecurityMockServerConfigurers.mockAuthentication;
import static org.springframework.security.test.web.reactive.server.SecurityMockServerConfigurers.springSecurity;

/**
 * An instance administrator generates a one-time recovery link for another active account. No email is sent. The
 * link is a credential: only an instance administrator who re-enters their own password gets one, it stays out of
 * the server log, it stops working when its time is up, and it works once.
 */
@SpringBootTest
class AccountRecoveryLinkTest {

    private static final String RECOVERY_LINKS_PATH = "/api/v1/admin/account-recovery/links";
    private static final String BASE_URL = "https://my-instance.example.com";
    private static final String WORKSPACE_ADMINISTRATOR_EMAIL = "usertest@usertest.com";
    private static final String ADMINISTRATOR_PASSWORD = "Administrator-Password-1234";
    private static final String WRONG_PASSWORD = "Wrong-Password-5678";
    private static final String OLD_PASSWORD = "Old-Password-1234";
    private static final String NEW_PASSWORD = "New-Password-1234";
    private static final String LOG_CAPTURE_CHECK = "account-recovery-log-capture-check";
    private static final String LINK_PATTERN = "/user/resetPassword?token=";
    private static final String TOKEN_COLLECTION = "passwordResetToken";

    // The error codes are part of the contract with the client, so the tests spell them out.
    private static final String WRONG_PASSWORD_CODE = "AE-RCV-4001";
    private static final String PASSWORD_NOT_SET_CODE = "AE-RCV-4002";
    private static final String ACCOUNT_NOT_ELIGIBLE_CODE = "AE-RCV-4003";
    private static final String FORM_LOGIN_DISABLED_CODE = "AE-RCV-4004";
    private static final String BASE_URL_NOT_SET_CODE = "AE-RCV-4005";
    private static final String ORIGIN_MISMATCH_CODE = "AE-RCV-4006";
    private static final String OTHER_ORIGIN = "https://another-address.example.com";

    // RateLimitConfig allows this many sign-in attempts per account in a day. The value is private there.
    private static final int LOGIN_ATTEMPT_LIMIT = 5;

    @Autowired
    private ReactiveWebApplicationContext context;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private UserService userService;

    @Autowired
    private UserUtils userUtils;

    @Autowired
    private OrganizationService organizationService;

    @Autowired
    private WorkspaceService workspaceService;

    @Autowired
    private PermissionGroupRepository permissionGroupRepository;

    @Autowired
    private UserAndAccessManagementService userAndAccessManagementService;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private ReactiveMongoTemplate mongoTemplate;

    @Autowired
    private CommonConfig commonConfig;

    @MockitoSpyBean
    private EmailService emailService;

    @MockitoSpyBean
    private SecureBaseUrlResolver secureBaseUrlResolver;

    @MockitoSpyBean
    private RateLimitService rateLimitService;

    @MockitoSpyBean
    private SessionUserService sessionUserService;

    private WebTestClient webTestClient;
    private String organizationId;
    private User administrator;
    private boolean formLoginTurnedOff;
    private String workspaceId;
    private User workspaceOwner;
    private final List<User> savedAccounts = new ArrayList<>();
    private final List<User> promotedAdministrators = new ArrayList<>();

    private Logger rootLogger;
    private Logger appsmithLogger;
    private Level previousLevel;
    private ListAppender<ILoggingEvent> logAppender;

    @BeforeEach
    void setUp() {
        webTestClient = WebTestClient.bindToApplicationContext(context)
                .apply(springSecurity())
                .build();
        organizationId = organizationService.getCurrentUserOrganizationId().block();
        administrator = saveInstanceAdministrator(passwordEncoder.encode(ADMINISTRATOR_PASSWORD));
        Mockito.doReturn(Mono.just(BASE_URL)).when(secureBaseUrlResolver).getConfiguredBaseUrl();
        Mockito.doReturn(Mono.just(BASE_URL)).when(secureBaseUrlResolver).resolveSecureBaseUrl(BASE_URL);
        Mockito.doReturn(Mono.just(true)).when(emailService).sendForgotPasswordEmail(any(), any(), any());
    }

    /** Every cleanup step runs, also after an earlier step fails. The first failure is reported at the end. */
    @AfterEach
    void tearDown() {
        List<Runnable> steps = new ArrayList<>();
        steps.add(this::stopLogCapture);
        steps.add(() -> commonConfig.setIsCloudHosting(false));
        steps.add(() -> {
            if (formLoginTurnedOff) {
                setFormLoginEnabled(true);
                formLoginTurnedOff = false;
            }
        });
        steps.add(() -> {
            if (workspaceId != null) {
                runAs(workspaceService.archiveById(workspaceId), workspaceOwner).block();
                workspaceId = null;
            }
        });
        promotedAdministrators.forEach(user -> steps.add(() -> rateLimitService
                .resetCounter(RateLimitConstants.BUCKET_KEY_FOR_LOGIN_API, user.getEmail())
                .block()));
        steps.add(() -> {
            if (!promotedAdministrators.isEmpty()) {
                userUtils.removeInstanceAdmin(promotedAdministrators).block();
            }
        });
        savedAccounts.forEach(user -> {
            steps.add(() ->
                    mongoTemplate.remove(tokenQuery(user), TOKEN_COLLECTION).block());
            steps.add(() -> userRepository.deleteById(user.getId()).block());
        });

        RuntimeException firstFailure = null;
        for (Runnable step : steps) {
            try {
                step.run();
            } catch (RuntimeException failure) {
                if (firstFailure == null) {
                    firstFailure = failure;
                } else {
                    firstFailure.addSuppressed(failure);
                }
            }
        }
        promotedAdministrators.clear();
        savedAccounts.clear();
        if (firstFailure != null) {
            throw firstFailure;
        }
    }

    @Test
    void should_returnWorkingLinkAndSendNoEmail_when_instanceAdministratorConfirmsOwnPassword() {
        // Given
        User account = saveActiveAccount();
        Instant before = Instant.now();

        // When
        JsonNode body = generateLink(administrator, account.getEmail(), ADMINISTRATOR_PASSWORD)
                .expectStatus()
                .isOk()
                .expectBody(JsonNode.class)
                .returnResult()
                .getResponseBody();

        // Then
        assertThat(body).isNotNull();
        String link = body.at("/data/link").asText();
        assertThat(link).startsWith(BASE_URL + "/user/resetPassword?token=");
        assertThat(body.at("/data/expiresAt").isTextual()).isTrue();
        assertThat(Instant.parse(body.at("/data/expiresAt").asText()))
                .isBetween(
                        before.plus(Duration.ofMinutes(15)).minusSeconds(1),
                        Instant.now().plus(Duration.ofMinutes(15)).plusSeconds(1));
        Mockito.verify(emailService, never()).sendForgotPasswordEmail(any(), any(), any());

        StepVerifier.create(userService.resetPasswordAfterForgotPassword(encryptedTokenOf(link), newPassword()))
                .expectNext(true)
                .verifyComplete();
        assertPassword(account, NEW_PASSWORD);
    }

    @Test
    void should_returnOnlyLinkExpiryAndRecoveryType_when_accountIsEnabled() {
        // Given
        User account = saveActiveAccount();

        // When
        JsonNode body = generateLink(administrator, account.getEmail(), ADMINISTRATOR_PASSWORD)
                .expectStatus()
                .isOk()
                .expectBody(JsonNode.class)
                .returnResult()
                .getResponseBody();

        // Then
        assertThat(body).isNotNull();
        List<String> fields = new ArrayList<>();
        body.get("data").fieldNames().forEachRemaining(fields::add);
        assertThat(fields).containsExactlyInAnyOrder("link", "expiresAt", "type");
        assertThat(body.at("/data/type").asText()).isEqualTo("RECOVERY");
        assertThat(storedToken(account).getString("linkType")).isEqualTo("RECOVERY");
    }

    @Test
    void should_issueActivationLinkThatEnablesAccountAndKeepsRole_when_accountWasInvitedToWorkspace() {
        // Given
        String invitedEmail = "invited-" + UUID.randomUUID() + "@example.com";
        String administratorGroupId = inviteAsWorkspaceAdministrator(invitedEmail);
        User invited = userRepository.findByEmail(invitedEmail).block();
        assertThat(invited).isNotNull();
        savedAccounts.add(invited);
        assertThat(invited.isEnabled()).isFalse();
        assertThat(invited.getPassword()).isNull();

        // When
        JsonNode body = generateLink(administrator, invitedEmail, ADMINISTRATOR_PASSWORD)
                .expectStatus()
                .isOk()
                .expectBody(JsonNode.class)
                .returnResult()
                .getResponseBody();

        // Then
        assertThat(body).isNotNull();
        assertThat(body.at("/data/type").asText()).isEqualTo("ACTIVATION");
        List<String> fields = new ArrayList<>();
        body.get("data").fieldNames().forEachRemaining(fields::add);
        assertThat(fields).containsExactlyInAnyOrder("link", "expiresAt", "type");
        Document token = storedToken(invited);
        assertThat(token.getString("issuedBy")).isEqualTo(administrator.getId());
        assertThat(token.getString("linkType")).isEqualTo("ACTIVATION");
        Mockito.verify(emailService, never()).sendForgotPasswordEmail(any(), any(), any());

        String encryptedToken = encryptedTokenOf(body.at("/data/link").asText());
        StepVerifier.create(userService.resetPasswordAfterForgotPassword(encryptedToken, newPassword()))
                .expectNext(true)
                .verifyComplete();
        User activated = userRepository.findById(invited.getId()).block();
        assertThat(activated).isNotNull();
        assertThat(activated.isEnabled()).isTrue();
        assertPassword(invited, NEW_PASSWORD);
        PermissionGroup administratorGroup =
                permissionGroupRepository.findById(administratorGroupId).block();
        assertThat(administratorGroup).isNotNull();
        assertThat(administratorGroup.getAssignedToUserIds()).contains(invited.getId());

        // The link works once.
        assertThat(storedToken(invited)).isNull();
        User secondPassword = new User();
        secondPassword.setPassword("Second-Password-1234");
        StepVerifier.create(userService.resetPasswordAfterForgotPassword(encryptedToken, secondPassword))
                .expectErrorSatisfies(AccountRecoveryLinkTest::assertInvalidPasswordReset)
                .verify();
        assertPassword(invited, NEW_PASSWORD);
    }

    @Test
    void should_issueWorkingActivationLink_when_accountWasLeftBehindByARemovedSignInProvider() {
        // Given
        // Removing a single sign-on provider leaves its accounts like this: form login, not enabled. Such an account
        // never had a password.
        User account = saveAccount(user -> {
            user.setSource(LoginSource.GOOGLE);
            user.setPassword(null);
        });
        updateAccount(
                account, new Update().set("source", LoginSource.FORM.name()).set("isEnabled", false));

        // When
        JsonNode body = generateLink(administrator, account.getEmail(), ADMINISTRATOR_PASSWORD)
                .expectStatus()
                .isOk()
                .expectBody(JsonNode.class)
                .returnResult()
                .getResponseBody();

        // Then
        assertThat(body).isNotNull();
        assertThat(body.at("/data/type").asText()).isEqualTo("ACTIVATION");
        String encryptedToken = encryptedTokenOf(body.at("/data/link").asText());
        StepVerifier.create(userService.resetPasswordAfterForgotPassword(encryptedToken, newPassword()))
                .expectNext(true)
                .verifyComplete();
        User activated = userRepository.findById(account.getId()).block();
        assertThat(activated).isNotNull();
        assertThat(activated.isEnabled()).isTrue();
        assertPassword(account, NEW_PASSWORD);
    }

    @Test
    void should_refuseActivationLink_when_accountNoLongerSignsInWithPassword() {
        // Given
        User invited = saveInvitedAccount();
        String encryptedToken = generateEncryptedToken(invited);
        updateAccount(invited, new Update().set("source", LoginSource.GOOGLE.name()));

        // When
        Mono<Boolean> reset = userService.resetPasswordAfterForgotPassword(encryptedToken, newPassword());

        // Then
        StepVerifier.create(reset)
                .expectErrorSatisfies(AccountRecoveryLinkTest::assertInvalidPasswordReset)
                .verify();
        User stored = userRepository.findById(invited.getId()).block();
        assertThat(stored).isNotNull();
        assertThat(stored.isEnabled()).isFalse();
        assertThat(stored.getPassword()).isNull();
    }

    @ParameterizedTest(name = "account is enabled at use: {0}")
    @ValueSource(booleans = {true, false})
    void should_onlyResetPasswordOfEnabledAccount_when_tokenHasIssuerButNoLinkType(boolean enabledAtUse) {
        // Given
        User account = enabledAtUse ? saveActiveAccount() : saveInvitedAccount();
        String encryptedToken = generateEncryptedToken(account);
        mongoTemplate
                .updateFirst(tokenQuery(account), new Update().unset("linkType"), TOKEN_COLLECTION)
                .block();
        Document token = storedToken(account);
        assertThat(token.getString("issuedBy")).isEqualTo(administrator.getId());
        assertThat(token.containsKey("linkType")).isFalse();

        // When
        Mono<Boolean> reset = userService.resetPasswordAfterForgotPassword(encryptedToken, newPassword());

        // Then
        if (enabledAtUse) {
            StepVerifier.create(reset).expectNext(true).verifyComplete();
            assertPassword(account, NEW_PASSWORD);
        } else {
            // A token with an issuer and no link type never activates an account.
            StepVerifier.create(reset)
                    .expectErrorSatisfies(AccountRecoveryLinkTest::assertInvalidPasswordReset)
                    .verify();
            User stored = userRepository.findById(account.getId()).block();
            assertThat(stored).isNotNull();
            assertThat(stored.isEnabled()).isFalse();
            assertThat(stored.getPassword()).isNull();
        }
    }

    @Test
    void should_refuseActivationLink_when_accountBecameEnabledAfterLinkWasIssued() {
        // Given
        User invited = saveInvitedAccount();
        String encryptedToken = generateEncryptedToken(invited);
        // The person signed in another way in the meantime, and the account has a password of its own.
        updateAccount(
                invited, new Update().set("isEnabled", true).set("password", passwordEncoder.encode(OLD_PASSWORD)));

        // When
        Mono<Boolean> reset = userService.resetPasswordAfterForgotPassword(encryptedToken, newPassword());

        // Then
        StepVerifier.create(reset)
                .expectErrorSatisfies(AccountRecoveryLinkTest::assertInvalidPasswordReset)
                .verify();
        assertPassword(invited, OLD_PASSWORD);
    }

    @Test
    void should_refuseActivationLink_when_accountBecameSystemGeneratedAfterLinkWasIssued() {
        // Given
        User invited = saveInvitedAccount();
        String encryptedToken = generateEncryptedToken(invited);
        updateAccount(invited, new Update().set("isSystemGenerated", true));

        // When
        Mono<Boolean> reset = userService.resetPasswordAfterForgotPassword(encryptedToken, newPassword());

        // Then
        StepVerifier.create(reset)
                .expectErrorSatisfies(AccountRecoveryLinkTest::assertInvalidPasswordReset)
                .verify();
        User stored = userRepository.findById(invited.getId()).block();
        assertThat(stored).isNotNull();
        assertThat(stored.isEnabled()).isFalse();
        assertThat(stored.getPassword()).isNull();
    }

    @Test
    void should_issueNothingAndKeepActivationLink_when_forgotPasswordIsRequestedWhileLinkIsValid() {
        // Given
        User invited = saveInvitedAccount();
        String encryptedToken = generateEncryptedToken(invited);
        assertThat(storedToken(invited).getString("linkType")).isEqualTo("ACTIVATION");

        // When
        Mono<Boolean> forgotPassword = userService.forgotPasswordTokenGenerate(forgotPasswordRequest(invited));

        // Then
        StepVerifier.create(forgotPassword).expectNext(true).verifyComplete();
        Mockito.verify(emailService, never()).sendForgotPasswordEmail(any(), any(), any());
        StepVerifier.create(userService.verifyPasswordResetToken(encryptedToken))
                .expectNext(true)
                .verifyComplete();
    }

    @Test
    void should_logActivationTypeAndNoCredentialOrEmail_when_invitedAccountIsActivated() {
        // Given
        User invited = saveInvitedAccount();
        startLogCapture();

        // When
        String encryptedToken = generateEncryptedToken(invited);
        StepVerifier.create(userService.resetPasswordAfterForgotPassword(encryptedToken, newPassword()))
                .expectNext(true)
                .verifyComplete();

        // Then
        List<String> logged = capturedLogLines();
        assertThat(logged).anyMatch(line -> line.contains(LOG_CAPTURE_CHECK));
        assertThat(logged)
                .anyMatch(line -> line.contains("Account recovery link generated")
                        && line.contains("ACTIVATION")
                        && line.contains(administrator.getId())
                        && line.contains(invited.getId()));
        assertThat(logged)
                .anyMatch(line -> line.contains("Account recovery link used")
                        && line.contains("ACTIVATION")
                        && line.contains(administrator.getId())
                        && line.contains(invited.getId()));
        assertThat(logged).noneMatch(line -> line.contains(rawTokenOf(encryptedToken)));
        assertThat(logged).noneMatch(line -> line.contains(encryptedToken));
        assertThat(logged).noneMatch(line -> line.contains(LINK_PATTERN));
        assertThat(logged).noneMatch(line -> line.contains(ADMINISTRATOR_PASSWORD));
        assertThat(logged).noneMatch(line -> line.contains(NEW_PASSWORD));
        assertThat(logged).noneMatch(line -> line.contains(invited.getEmail()));
        assertThat(logged).noneMatch(line -> line.contains(administrator.getEmail()));
    }

    @Test
    void should_issueLinkForTheAccount_when_emailIsSentInDifferentLetterCase() {
        // Given
        User account = saveActiveAccount();
        String upperCaseEmail = account.getEmail().toUpperCase(Locale.ROOT);
        assertThat(upperCaseEmail).isNotEqualTo(account.getEmail());

        // When
        JsonNode body = generateLink(administrator, upperCaseEmail, ADMINISTRATOR_PASSWORD)
                .expectStatus()
                .isOk()
                .expectBody(JsonNode.class)
                .returnResult()
                .getResponseBody();

        // Then
        assertThat(body).isNotNull();
        assertThat(storedToken(account)).isNotNull();
        String encryptedToken = encryptedTokenOf(body.at("/data/link").asText());
        StepVerifier.create(userService.resetPasswordAfterForgotPassword(encryptedToken, newPassword()))
                .expectNext(true)
                .verifyComplete();
        assertPassword(account, NEW_PASSWORD);
    }

    @Test
    void should_issueLink_when_administratorTargetsOwnAccount() {
        // Given
        String ownEmail = administrator.getEmail();

        // When
        JsonNode body = generateLink(administrator, ownEmail, ADMINISTRATOR_PASSWORD)
                .expectStatus()
                .isOk()
                .expectBody(JsonNode.class)
                .returnResult()
                .getResponseBody();

        // Then
        assertThat(body).isNotNull();
        assertThat(body.at("/data/link").asText()).contains(LINK_PATTERN);
        assertThat(storedToken(administrator).getString("issuedBy")).isEqualTo(administrator.getId());
    }

    @Test
    void should_return401_when_unauthenticated() {
        // Given
        User account = saveActiveAccount();

        // When
        WebTestClient.ResponseSpec response = generateLink(null, account.getEmail(), ADMINISTRATOR_PASSWORD);

        // Then
        response.expectStatus().isUnauthorized();
        assertThat(storedToken(account)).isNull();
    }

    @Test
    void should_return403AndIssueNoToken_when_callerAdministersAWorkspaceButNotTheInstance() {
        // Given
        workspaceOwner =
                userRepository.findByEmail(WORKSPACE_ADMINISTRATOR_EMAIL).block();
        assertThat(workspaceOwner).isNotNull();
        assertThat(userUtils.isSuperUser(workspaceOwner).block()).isFalse();
        Workspace workspace = new Workspace();
        workspace.setName("account-recovery-" + UUID.randomUUID());
        workspaceId = runAs(workspaceService.create(workspace), workspaceOwner)
                .block()
                .getId();
        User account = saveActiveAccount();

        // When
        WebTestClient.ResponseSpec response = generateLink(workspaceOwner, account.getEmail(), ADMINISTRATOR_PASSWORD);

        // Then
        response.expectStatus()
                .isForbidden()
                .expectBody()
                .jsonPath("$.responseMeta.error.code")
                .isEqualTo(AppsmithError.UNAUTHORIZED_ACCESS.getAppErrorCode());
        assertThat(storedToken(account)).isNull();
    }

    @Test
    void should_return400WithWrongPasswordCode_when_currentPasswordIsWrong() {
        // Given
        User account = saveActiveAccount();

        // When
        WebTestClient.ResponseSpec response = generateLink(administrator, account.getEmail(), WRONG_PASSWORD);

        // Then
        response.expectStatus()
                .isBadRequest()
                .expectBody()
                .jsonPath("$.responseMeta.error.code")
                .isEqualTo(WRONG_PASSWORD_CODE)
                .jsonPath("$.data")
                .doesNotExist();
        assertThat(storedToken(account)).isNull();
    }

    @ParameterizedTest(name = "body is {0}")
    @ValueSource(
            strings = {
                "{\"email\":\"%s\",\"currentPassword\":\"\"}",
                "{\"email\":\"%s\",\"currentPassword\":\"   \"}",
                "{\"email\":\"%s\"}",
                "{\"email\":\"\",\"currentPassword\":\"Administrator-Password-1234\"}",
                "{\"currentPassword\":\"Administrator-Password-1234\"}"
            })
    void should_return400WithoutUsingAnAttempt_when_emailOrCurrentPasswordIsBlankOrMissing(String bodyTemplate) {
        // Given
        User account = saveActiveAccount();
        String body = String.format(bodyTemplate, account.getEmail());

        // When
        WebTestClient.ResponseSpec response = postLinkRequest(administrator, body, true);

        // Then
        response.expectStatus()
                .isBadRequest()
                .expectBody()
                .jsonPath("$.responseMeta.error.code")
                .isEqualTo(AppsmithError.VALIDATION_FAILURE.getAppErrorCode());
        assertThat(storedToken(account)).isNull();
        Mockito.verify(rateLimitService, never())
                .tryIncreaseCounter(eq(RateLimitConstants.BUCKET_KEY_FOR_LOGIN_API), any());
    }

    @Test
    void should_return400AndIssueNoToken_when_originHeaderIsMissing() {
        // Given
        User account = saveActiveAccount();
        String body = String.format(
                "{\"email\":\"%s\",\"currentPassword\":\"%s\"}", account.getEmail(), ADMINISTRATOR_PASSWORD);

        // When
        WebTestClient.ResponseSpec response = postLinkRequest(administrator, body, false);

        // Then
        response.expectStatus().isBadRequest();
        assertThat(storedToken(account)).isNull();
    }

    @Test
    void should_return400AndKeepBodyOutOfLog_when_bodyIsMalformedJson() {
        // Given
        String passwordInBody = "Malformed-Body-Password-4321";
        // The closing brace is missing.
        String body = "{\"email\":\"someone@example.com\",\"currentPassword\":\"" + passwordInBody + "\"";
        startLogCapture();

        // When
        WebTestClient.ResponseSpec response = postLinkRequest(administrator, body, true);

        // Then
        response.expectStatus().isBadRequest();
        List<String> logged = capturedLogLines();
        assertThat(logged).anyMatch(line -> line.contains(LOG_CAPTURE_CHECK));
        assertThat(logged).noneMatch(line -> line.contains(passwordInBody));
    }

    @Test
    void should_startAttemptsOver_when_correctPasswordFollowsWrongAttempts() {
        // Given
        User account = saveActiveAccount();
        int oneBelowLimit = LOGIN_ATTEMPT_LIMIT - 1;
        for (int attempt = 0; attempt < oneBelowLimit; attempt++) {
            generateLink(administrator, account.getEmail(), WRONG_PASSWORD)
                    .expectStatus()
                    .isBadRequest();
        }
        generateLink(administrator, account.getEmail(), ADMINISTRATOR_PASSWORD)
                .expectStatus()
                .isOk();

        // When
        List<Integer> statuses = new ArrayList<>();
        for (int attempt = 0; attempt < oneBelowLimit; attempt++) {
            statuses.add(generateLink(administrator, account.getEmail(), WRONG_PASSWORD)
                    .returnResult(Void.class)
                    .getStatus()
                    .value());
        }

        // Then
        assertThat(statuses).hasSize(oneBelowLimit).containsOnly(400);
        generateLink(administrator, account.getEmail(), ADMINISTRATOR_PASSWORD)
                .expectStatus()
                .isOk();
    }

    @Test
    void should_return429ForCorrectPassword_when_wrongAttemptsReachedTheLimit() {
        // Given
        User account = saveActiveAccount();
        for (int attempt = 0; attempt < LOGIN_ATTEMPT_LIMIT; attempt++) {
            generateLink(administrator, account.getEmail(), WRONG_PASSWORD)
                    .expectStatus()
                    .isBadRequest();
        }

        // When
        WebTestClient.ResponseSpec response = generateLink(administrator, account.getEmail(), ADMINISTRATOR_PASSWORD);

        // Then
        response.expectStatus()
                .isEqualTo(429)
                .expectBody()
                .jsonPath("$.responseMeta.error.code")
                .isEqualTo(AppsmithError.TOO_MANY_REQUESTS.getAppErrorCode());
        assertThat(storedToken(account)).isNull();
    }

    @Test
    void should_return400WithPasswordNotSetCode_when_administratorHasNoStoredPassword() {
        // Given
        User singleSignOnAdministrator = saveInstanceAdministrator(null);
        User account = saveActiveAccount();

        // When
        WebTestClient.ResponseSpec response =
                generateLink(singleSignOnAdministrator, account.getEmail(), ADMINISTRATOR_PASSWORD);

        // Then
        response.expectStatus()
                .isBadRequest()
                .expectBody()
                .jsonPath("$.responseMeta.error.code")
                .isEqualTo(PASSWORD_NOT_SET_CODE)
                .jsonPath("$.responseMeta.error.message")
                .value(message -> assertThat((String) message).contains("single sign-on"));
        assertThat(storedToken(account)).isNull();
    }

    @ParameterizedTest(name = "target is {0}")
    @ValueSource(
            strings = {"SYSTEM_GENERATED", "SYSTEM_GENERATED_AND_NOT_ENABLED", "NOT_FORM", "NOT_FORM_AND_NOT_ENABLED"})
    void should_answerExactlyAsForUnknownEmail_when_targetAccountIsNotEligible(String targetCase) {
        // Given
        String unknownEmail = "unknown-" + UUID.randomUUID() + "@example.com";
        JsonNode unknownEmailBody = generateLink(administrator, unknownEmail, ADMINISTRATOR_PASSWORD)
                .expectStatus()
                .isBadRequest()
                .expectBody(JsonNode.class)
                .returnResult()
                .getResponseBody();
        assertThat(unknownEmailBody).isNotNull();
        assertThat(unknownEmailBody.at("/responseMeta/error/code").asText()).isEqualTo(ACCOUNT_NOT_ELIGIBLE_CODE);
        User account =
                switch (targetCase) {
                    case "SYSTEM_GENERATED" -> saveAccount(user -> user.setIsSystemGenerated(true));
                    case "SYSTEM_GENERATED_AND_NOT_ENABLED" ->
                        saveAccount(user -> {
                            user.setIsSystemGenerated(true);
                            user.setIsEnabled(false);
                        });
                    case "NOT_FORM" -> saveAccount(user -> user.setSource(LoginSource.GOOGLE));
                    default ->
                        saveAccount(user -> {
                            user.setSource(LoginSource.GOOGLE);
                            user.setIsEnabled(false);
                        });
                };

        // When
        JsonNode body = generateLink(administrator, account.getEmail(), ADMINISTRATOR_PASSWORD)
                .expectStatus()
                .isBadRequest()
                .expectBody(JsonNode.class)
                .returnResult()
                .getResponseBody();

        // Then
        // The whole body is compared. No field is left out.
        assertThat(body).isEqualTo(unknownEmailBody);
        assertThat(storedToken(account)).isNull();
    }

    @Test
    void should_answerExactlyAsForUnknownEmail_when_targetIsAnInstanceAdministratorWhoSignsInWithSingleSignOn() {
        // Given
        String unknownEmail = "unknown-" + UUID.randomUUID() + "@example.com";
        JsonNode unknownEmailBody = generateLink(administrator, unknownEmail, ADMINISTRATOR_PASSWORD)
                .expectStatus()
                .isBadRequest()
                .expectBody(JsonNode.class)
                .returnResult()
                .getResponseBody();
        User ssoAdministrator = saveInstanceAdministrator(null);
        updateAccount(ssoAdministrator, new Update().set("source", LoginSource.GOOGLE.name()));

        // When
        // Only the emergency command can give such an account a link. This route has no field that allows it.
        JsonNode body = postLinkRequest(
                        administrator,
                        Map.of(
                                "email",
                                ssoAdministrator.getEmail(),
                                "currentPassword",
                                ADMINISTRATOR_PASSWORD,
                                "allowSsoLocalPassword",
                                true),
                        true)
                .expectStatus()
                .isBadRequest()
                .expectBody(JsonNode.class)
                .returnResult()
                .getResponseBody();

        // Then
        assertThat(body).isNotNull();
        assertThat(body.at("/responseMeta/error/code").asText()).isEqualTo(ACCOUNT_NOT_ELIGIBLE_CODE);
        assertThat(body).isEqualTo(unknownEmailBody);
        assertThat(storedToken(ssoAdministrator)).isNull();
    }

    @Test
    void should_return400WithFormLoginDisabledCode_when_formLoginIsTurnedOff() {
        // Given
        User account = saveActiveAccount();
        formLoginTurnedOff = true;
        setFormLoginEnabled(false);

        // When
        WebTestClient.ResponseSpec response = generateLink(administrator, account.getEmail(), ADMINISTRATOR_PASSWORD);

        // Then
        response.expectStatus()
                .isBadRequest()
                .expectBody()
                .jsonPath("$.responseMeta.error.code")
                .isEqualTo(FORM_LOGIN_DISABLED_CODE);
        assertThat(storedToken(account)).isNull();
    }

    @Test
    void should_returnUnsupportedOperation_when_instanceIsAppsmithCloud() {
        // Given
        User account = saveActiveAccount();
        commonConfig.setIsCloudHosting(true);

        // When
        WebTestClient.ResponseSpec response = generateLink(administrator, account.getEmail(), ADMINISTRATOR_PASSWORD);

        // Then
        response.expectStatus()
                .isBadRequest()
                .expectBody()
                .jsonPath("$.responseMeta.error.code")
                .isEqualTo(AppsmithError.UNSUPPORTED_OPERATION.getAppErrorCode());
        assertThat(storedToken(account)).isNull();
    }

    @Test
    void should_return400WithBaseUrlNotSetCode_when_baseUrlCannotBeResolved() {
        // Given
        User account = saveActiveAccount();
        Mockito.doReturn(Mono.empty()).when(secureBaseUrlResolver).getConfiguredBaseUrl();
        Mockito.doReturn(Mono.empty()).when(secureBaseUrlResolver).resolveSecureBaseUrl(BASE_URL);

        // When
        WebTestClient.ResponseSpec response = generateLink(administrator, account.getEmail(), ADMINISTRATOR_PASSWORD);

        // Then
        response.expectStatus()
                .isBadRequest()
                .expectBody()
                .jsonPath("$.responseMeta.error.code")
                .isEqualTo(BASE_URL_NOT_SET_CODE)
                .jsonPath("$.responseMeta.error.message")
                .value(message -> assertThat((String) message).contains("APPSMITH_BASE_URL"));
        assertThat(storedToken(account)).isNull();
    }

    @Test
    void should_return400WithBaseUrlNotSetCode_when_baseUrlIsNotSetAndLinksFromTheOriginAreAllowed() {
        // Given
        User account = saveActiveAccount();
        // With APPSMITH_ALLOW_INSECURE_ORIGIN_BASED_LINKS=true and no base URL, the resolver returns the origin.
        Mockito.doReturn(Mono.empty()).when(secureBaseUrlResolver).getConfiguredBaseUrl();
        Mockito.doReturn(Mono.just(BASE_URL)).when(secureBaseUrlResolver).resolveSecureBaseUrl(BASE_URL);

        // When
        WebTestClient.ResponseSpec response = generateLink(administrator, account.getEmail(), ADMINISTRATOR_PASSWORD);

        // Then
        response.expectStatus()
                .isBadRequest()
                .expectBody()
                .jsonPath("$.responseMeta.error.code")
                .isEqualTo(BASE_URL_NOT_SET_CODE);
        assertThat(storedToken(account)).isNull();
    }

    @Test
    void should_return400WithBaseUrlNotSetCode_when_baseUrlIsNotSetAndTheBodyCarriesAnAddress() {
        // Given
        User account = saveActiveAccount();
        Mockito.doReturn(Mono.empty()).when(secureBaseUrlResolver).getConfiguredBaseUrl();

        // When
        // Only the emergency command may name the address. This route ignores the field.
        WebTestClient.ResponseSpec response = postLinkRequest(
                administrator,
                Map.of("email", account.getEmail(), "currentPassword", ADMINISTRATOR_PASSWORD, "baseUrl", OTHER_ORIGIN),
                true);

        // Then
        response.expectStatus()
                .isBadRequest()
                .expectBody()
                .jsonPath("$.responseMeta.error.code")
                .isEqualTo(BASE_URL_NOT_SET_CODE);
        assertThat(storedToken(account)).isNull();
    }

    @Test
    void should_return400WithOriginMismatchCode_when_originDiffersFromConfiguredBaseUrl() {
        // Given
        User account = saveActiveAccount();
        // This is the error the resolver returns when the request origin is not the configured base URL. Only the
        // other origin is refused, so the test fails if the route passes anything else to the resolver.
        Mockito.doReturn(Mono.error(new AppsmithException(
                        AppsmithError.GENERIC_BAD_REQUEST,
                        "Origin header does not match APPSMITH_BASE_URL configuration.")))
                .when(secureBaseUrlResolver)
                .resolveSecureBaseUrl(OTHER_ORIGIN);

        // When
        WebTestClient.ResponseSpec response = postLinkRequest(
                administrator,
                Map.of("email", account.getEmail(), "currentPassword", ADMINISTRATOR_PASSWORD),
                OTHER_ORIGIN);

        // Then
        response.expectStatus()
                .isBadRequest()
                .expectBody()
                .jsonPath("$.responseMeta.error.code")
                .isEqualTo(ORIGIN_MISMATCH_CODE);
        assertThat(storedToken(account)).isNull();
    }

    @Test
    void should_refuseAdministratorLink_when_itsExpiryHasPassed() {
        // Given
        User account = saveActiveAccount();
        String encryptedToken = generateEncryptedToken(account);
        setExpiry(account, Instant.now().minusSeconds(1));

        // When
        Mono<Boolean> verification = userService.verifyPasswordResetToken(encryptedToken);
        Mono<Boolean> reset = userService.resetPasswordAfterForgotPassword(encryptedToken, newPassword());

        // Then
        StepVerifier.create(verification).expectNext(false).verifyComplete();
        StepVerifier.create(reset)
                .expectErrorSatisfies(AccountRecoveryLinkTest::assertInvalidPasswordReset)
                .verify();
        assertPassword(account, OLD_PASSWORD);
    }

    @Test
    void should_refuseSecondReset_when_administratorLinkWasAlreadyUsed() {
        // Given
        User account = saveActiveAccount();
        String encryptedToken = generateEncryptedToken(account);
        StepVerifier.create(userService.resetPasswordAfterForgotPassword(encryptedToken, newPassword()))
                .expectNext(true)
                .verifyComplete();

        // When
        User secondPassword = new User();
        secondPassword.setPassword("Second-Password-1234");
        Mono<Boolean> secondReset = userService.resetPasswordAfterForgotPassword(encryptedToken, secondPassword);

        // Then
        StepVerifier.create(secondReset)
                .expectErrorSatisfies(AccountRecoveryLinkTest::assertInvalidPasswordReset)
                .verify();
        assertPassword(account, NEW_PASSWORD);
    }

    @Test
    void should_notActivateAccount_when_accountWasDisabledAfterAdministratorLinkWasIssued() {
        // Given
        User account = saveActiveAccount();
        String encryptedToken = generateEncryptedToken(account);
        updateAccount(account, new Update().set("isEnabled", false));

        // When
        Mono<Boolean> reset = userService.resetPasswordAfterForgotPassword(encryptedToken, newPassword());

        // Then
        StepVerifier.create(reset)
                .expectErrorSatisfies(AccountRecoveryLinkTest::assertInvalidPasswordReset)
                .verify();
        User stored = userRepository.findById(account.getId()).block();
        assertThat(stored).isNotNull();
        assertThat(stored.isEnabled()).isFalse();
        assertPassword(account, OLD_PASSWORD);
    }

    @Test
    void should_refuseAdministratorLink_when_accountNoLongerSignsInWithPassword() {
        // Given
        User account = saveActiveAccount();
        String encryptedToken = generateEncryptedToken(account);
        updateAccount(account, new Update().set("source", LoginSource.GOOGLE.name()));

        // When
        Mono<Boolean> reset = userService.resetPasswordAfterForgotPassword(encryptedToken, newPassword());

        // Then
        StepVerifier.create(reset)
                .expectErrorSatisfies(AccountRecoveryLinkTest::assertInvalidPasswordReset)
                .verify();
        assertPassword(account, OLD_PASSWORD);
        assertThat(storedToken(account)).isNotNull();
    }

    @Test
    void should_issueNothingAndKeepAdministratorLink_when_forgotPasswordIsRequestedWhileLinkIsValid() {
        // Given
        User account = saveActiveAccount();
        String encryptedToken = generateEncryptedToken(account);
        int requestCountBefore = storedToken(account).getInteger("requestCount");

        // When
        Mono<Boolean> forgotPassword = userService.forgotPasswordTokenGenerate(forgotPasswordRequest(account));

        // Then
        StepVerifier.create(forgotPassword).expectNext(true).verifyComplete();
        Mockito.verify(emailService, never()).sendForgotPasswordEmail(any(), any(), any());
        assertThat(storedToken(account).getInteger("requestCount")).isEqualTo(requestCountBefore);
        StepVerifier.create(userService.verifyPasswordResetToken(encryptedToken))
                .expectNext(true)
                .verifyComplete();
    }

    @Test
    void should_issueEmailedLinkWithNoIssuer_when_forgotPasswordIsRequestedAfterAdministratorLinkExpired() {
        // Given
        User account = saveActiveAccount();
        generateEncryptedToken(account);
        assertThat(storedToken(account).getString("issuedBy")).isEqualTo(administrator.getId());
        setExpiry(account, Instant.now().minusSeconds(1));

        // When
        Mono<Boolean> forgotPassword = userService.forgotPasswordTokenGenerate(forgotPasswordRequest(account));

        // Then
        StepVerifier.create(forgotPassword).expectNext(true).verifyComplete();
        Mockito.verify(emailService).sendForgotPasswordEmail(any(), any(), any());
        assertThat(storedToken(account).getString("issuedBy")).isNull();
    }

    @Test
    void should_issueLinkAndKeepRequestCount_when_accountIsOverForgotPasswordLimit() {
        // Given
        User account = saveActiveAccount();
        for (int request = 0; request < 3; request++) {
            StepVerifier.create(userService.forgotPasswordTokenGenerate(forgotPasswordRequest(account)))
                    .expectNext(true)
                    .verifyComplete();
        }
        Document before = storedToken(account);
        assertThat(before.getInteger("requestCount")).isEqualTo(3);

        // When
        String encryptedToken = generateEncryptedToken(account);

        // Then
        Document after = storedToken(account);
        assertThat(after.getInteger("requestCount")).isEqualTo(3);
        assertThat(after.getDate("firstRequestTime")).isEqualTo(before.getDate("firstRequestTime"));
        StepVerifier.create(userService.verifyPasswordResetToken(encryptedToken))
                .expectNext(true)
                .verifyComplete();
    }

    @Test
    void should_recordUsedLink_when_passwordIsChangedButSessionsCannotBeEnded() {
        // Given
        User account = saveActiveAccount();
        String encryptedToken = encryptedTokenOf(generateLinkUrl(account));
        Mockito.doReturn(Mono.error(new IllegalStateException("session store is down")))
                .when(sessionUserService)
                .logoutAllSessions(account.getEmail());
        startLogCapture();

        // When
        Mono<Boolean> reset = userService.resetPasswordAfterForgotPassword(encryptedToken, newPassword());

        // Then
        StepVerifier.create(reset)
                .expectErrorSatisfies(error -> {
                    assertThat(error).isInstanceOf(AppsmithException.class);
                    assertThat(((AppsmithException) error).getError()).isEqualTo(AppsmithError.INTERNAL_SERVER_ERROR);
                })
                .verify();
        assertPassword(account, NEW_PASSWORD);
        // The password is changed at this point, so the used link is on record even though the reset failed.
        assertThat(capturedLogLines())
                .anyMatch(line -> line.contains("Account recovery link used")
                        && line.contains(administrator.getId())
                        && line.contains(account.getId()));
    }

    @Test
    void should_forbidCachingOfResponse_when_linkIsGenerated() {
        // Given
        User account = saveActiveAccount();

        // When
        WebTestClient.ResponseSpec response = generateLink(administrator, account.getEmail(), ADMINISTRATOR_PASSWORD);

        // Then
        // The security headers of the server send this for every route. The response holds a credential, so this
        // test fails if that default is ever turned off.
        response.expectStatus().isOk().expectHeader().value(HttpHeaders.CACHE_CONTROL, cacheControl -> assertThat(
                        cacheControl)
                .contains("no-store"));
    }

    @Test
    void should_logUserIdsAndNoCredentialOrEmail_when_linkIsGeneratedAndUsed() {
        // Given
        User account = saveActiveAccount();
        startLogCapture();

        // When
        String link = generateLinkUrl(account);
        String encryptedToken = encryptedTokenOf(link);
        StepVerifier.create(userService.resetPasswordAfterForgotPassword(encryptedToken, newPassword()))
                .expectNext(true)
                .verifyComplete();

        // Then
        String rawToken = rawTokenOf(encryptedToken);
        List<String> logged = capturedLogLines();
        assertThat(logged).anyMatch(line -> line.contains(LOG_CAPTURE_CHECK));
        assertThat(logged)
                .anyMatch(line -> line.contains("Account recovery link generated")
                        && line.contains("RECOVERY")
                        && line.contains(administrator.getId())
                        && line.contains(account.getId()));
        assertThat(logged)
                .anyMatch(line -> line.contains("Account recovery link used")
                        && line.contains("RECOVERY")
                        && line.contains(administrator.getId())
                        && line.contains(account.getId()));
        assertThat(logged).noneMatch(line -> line.contains(rawToken));
        assertThat(logged).noneMatch(line -> line.contains(encryptedToken));
        // The same token encrypts to a different text each time, so no line may hold a link of any form.
        assertThat(logged).noneMatch(line -> line.contains(LINK_PATTERN));
        assertThat(logged).noneMatch(line -> line.contains(ADMINISTRATOR_PASSWORD));
        assertThat(logged).noneMatch(line -> line.contains(NEW_PASSWORD));
        assertThat(logged).noneMatch(line -> line.contains(account.getEmail()));
        assertThat(logged).noneMatch(line -> line.contains(administrator.getEmail()));
    }

    @Test
    void should_logWarningWithAdministratorIdAndNoPassword_when_currentPasswordIsWrong() {
        // Given
        User account = saveActiveAccount();
        startLogCapture();

        // When
        generateLink(administrator, account.getEmail(), WRONG_PASSWORD)
                .expectStatus()
                .isBadRequest();

        // Then
        List<ILoggingEvent> events = capturedLogEvents();
        assertThat(events)
                .anyMatch(event -> event.getLevel() == Level.WARN
                        && renderLogEvent(event).contains("Account recovery reauthentication failed")
                        && renderLogEvent(event).contains(administrator.getId()));
        List<String> logged =
                events.stream().map(AccountRecoveryLinkTest::renderLogEvent).toList();
        assertThat(logged).noneMatch(line -> line.contains(WRONG_PASSWORD));
        assertThat(logged).noneMatch(line -> line.contains(ADMINISTRATOR_PASSWORD));
        assertThat(logged).noneMatch(line -> line.contains(account.getEmail()));
        assertThat(logged).noneMatch(line -> line.contains(administrator.getEmail()));
    }

    private WebTestClient.ResponseSpec generateLink(User caller, String email, String currentPassword) {
        return postLinkRequest(caller, Map.of("email", email, "currentPassword", currentPassword), true);
    }

    /** Posts the body as JSON. A text body is sent as it is, so a test can send a body that is not valid JSON. */
    private WebTestClient.ResponseSpec postLinkRequest(User caller, Object body, boolean withOriginHeader) {
        return postLinkRequest(caller, body, withOriginHeader ? BASE_URL : null);
    }

    /** Sends the origin as the Origin header. null sends no Origin header. */
    private WebTestClient.ResponseSpec postLinkRequest(User caller, Object body, String origin) {
        WebTestClient client = caller == null
                ? webTestClient
                : webTestClient.mutateWith(mockAuthentication(
                        new UsernamePasswordAuthenticationToken(caller, "password", caller.getAuthorities())));
        WebTestClient.RequestBodySpec request =
                client.post().uri(RECOVERY_LINKS_PATH).contentType(MediaType.APPLICATION_JSON);
        if (origin != null) {
            request = request.header(HttpHeaders.ORIGIN, origin);
        }
        return request.bodyValue(body).exchange();
    }

    /** Generates a link as the instance administrator and returns its URL. */
    private String generateLinkUrl(User account) {
        JsonNode body = generateLink(administrator, account.getEmail(), ADMINISTRATOR_PASSWORD)
                .expectStatus()
                .isOk()
                .expectBody(JsonNode.class)
                .returnResult()
                .getResponseBody();
        assertThat(body).isNotNull();
        return body.at("/data/link").asText();
    }

    private String generateEncryptedToken(User account) {
        return encryptedTokenOf(generateLinkUrl(account));
    }

    private static String encryptedTokenOf(String resetLink) {
        assertThat(resetLink).contains("token=");
        return resetLink.substring(resetLink.indexOf("token=") + "token=".length());
    }

    private static String rawTokenOf(String encryptedToken) {
        return WWWFormCodec.parse(EncryptionHelper.decrypt(encryptedToken), StandardCharsets.UTF_8).stream()
                .filter(pair -> "token".equals(pair.getName()))
                .map(NameValuePair::getValue)
                .findFirst()
                .orElseThrow();
    }

    /** Saves a real account in the organization and makes it an instance administrator. null means no password. */
    private User saveInstanceAdministrator(String encodedPassword) {
        User user = new User();
        user.setEmail("recovery-admin-" + UUID.randomUUID() + "@example.com");
        user.setIsEnabled(true);
        user.setSource(LoginSource.FORM);
        user.setPassword(encodedPassword);
        user.setOrganizationId(organizationId);
        User saved = userRepository.save(user).block();
        savedAccounts.add(saved);
        userUtils.makeInstanceAdministrator(List.of(saved)).block();
        promotedAdministrators.add(saved);
        assertThat(userUtils.isSuperUser(saved).block()).isTrue();
        return saved;
    }

    private User saveActiveAccount() {
        return saveAccount(account -> {});
    }

    /** Saves an account as an invitation leaves it: not enabled, and with no password. */
    private User saveInvitedAccount() {
        return saveAccount(account -> {
            account.setIsEnabled(false);
            account.setPassword(null);
        });
    }

    /**
     * Creates a workspace as the instance administrator and invites the email to it as a workspace administrator.
     * Returns the id of the workspace administrator role.
     */
    private String inviteAsWorkspaceAdministrator(String email) {
        workspaceOwner = administrator;
        Workspace workspace = new Workspace();
        workspace.setName("account-recovery-" + UUID.randomUUID());
        Workspace created =
                runAs(workspaceService.create(workspace), workspaceOwner).block();
        workspaceId = created.getId();
        String administratorGroupId = permissionGroupRepository
                .findAllById(created.getDefaultPermissionGroups())
                .filter(group -> group.getName().startsWith("Administrator"))
                .map(PermissionGroup::getId)
                .blockFirst();
        assertThat(administratorGroupId).isNotNull();

        InviteUsersDTO invite = new InviteUsersDTO();
        invite.setUsernames(List.of(email));
        invite.setPermissionGroupId(administratorGroupId);
        runAs(userAndAccessManagementService.inviteUsers(invite, BASE_URL), workspaceOwner)
                .block();
        return administratorGroupId;
    }

    /** Saves an active form-login account, after the given change is applied to it. */
    private User saveAccount(Consumer<User> change) {
        User user = new User();
        user.setEmail("recovery-" + UUID.randomUUID() + "@example.com");
        user.setIsEnabled(true);
        user.setSource(LoginSource.FORM);
        user.setPassword(passwordEncoder.encode(OLD_PASSWORD));
        user.setOrganizationId(organizationId);
        change.accept(user);
        User saved = userRepository.save(user).block();
        savedAccounts.add(saved);
        return saved;
    }

    /** Changes the stored account directly, so a test can change it after a link was issued. */
    private void updateAccount(User account, Update update) {
        mongoTemplate
                .updateFirst(new Query(where("_id").is(account.getId())), update, User.class)
                .block();
    }

    private void setFormLoginEnabled(boolean enabled) {
        OrganizationConfiguration changes = new OrganizationConfiguration();
        changes.setIsFormLoginEnabled(enabled);
        runAs(organizationService.updateOrganizationConfiguration(changes), administrator)
                .block();
    }

    private static ResetUserPasswordDTO forgotPasswordRequest(User account) {
        ResetUserPasswordDTO request = new ResetUserPasswordDTO();
        request.setEmail(account.getEmail());
        request.setBaseUrl(BASE_URL);
        return request;
    }

    private Document storedToken(User account) {
        return mongoTemplate
                .findOne(tokenQuery(account), Document.class, TOKEN_COLLECTION)
                .block();
    }

    /** Writes the stored expiry directly, so a test can place a token in the past. */
    private void setExpiry(User account, Instant expiresAt) {
        mongoTemplate
                .updateFirst(tokenQuery(account), new Update().set("expiresAt", Date.from(expiresAt)), TOKEN_COLLECTION)
                .block();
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

    private <T> Mono<T> runAs(Mono<T> publisher, User user) {
        return publisher.contextWrite(reactorContext -> {
            SecurityContext securityContext = new SecurityContextImpl(
                    new UsernamePasswordAuthenticationToken(user, "password", user.getAuthorities()));
            return reactorContext.put(SecurityContext.class, Mono.just(securityContext));
        });
    }

    /**
     * Captures the events of every logger. The loggers under {@code com.appsmith} log at DEBUG during the capture.
     * The test profile sets the root logger to error, so without this the statements below error never run and a
     * log assertion could not fail. The capture writes a marker line, and each test checks that the marker arrived.
     */
    private void startLogCapture() {
        rootLogger = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        appsmithLogger = (Logger) LoggerFactory.getLogger("com.appsmith");
        previousLevel = appsmithLogger.getLevel();
        logAppender = new ListAppender<>();
        logAppender.start();
        appsmithLogger.setLevel(Level.DEBUG);
        rootLogger.addAppender(logAppender);
        LoggerFactory.getLogger("com.appsmith.server.services.ce.AccountRecoveryServiceCEImpl")
                .debug(LOG_CAPTURE_CHECK);
    }

    private void stopLogCapture() {
        if (rootLogger != null) {
            rootLogger.detachAppender(logAppender);
            appsmithLogger.setLevel(previousLevel);
            rootLogger = null;
        }
    }

    /** Copies the captured events. The appender adds events under its own lock, so the copy takes the same lock. */
    private List<ILoggingEvent> capturedLogEvents() {
        synchronized (logAppender) {
            return List.copyOf(logAppender.list);
        }
    }

    private List<String> capturedLogLines() {
        return capturedLogEvents().stream()
                .map(AccountRecoveryLinkTest::renderLogEvent)
                .toList();
    }

    /** Joins the message, the arguments and the error text of one event, so a credential cannot hide in any of them. */
    private static String renderLogEvent(ILoggingEvent event) {
        String arguments = event.getArgumentArray() == null ? "" : Arrays.toString(event.getArgumentArray());
        // The text of the whole error, with every cause and suppressed error, as Logback prints it.
        String error = ThrowableProxyUtil.asString(event.getThrowableProxy());
        return String.join(" ", event.getFormattedMessage(), arguments, error);
    }
}
