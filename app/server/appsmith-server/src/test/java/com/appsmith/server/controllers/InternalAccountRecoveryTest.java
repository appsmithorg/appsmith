package com.appsmith.server.controllers;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.read.ListAppender;
import com.appsmith.external.helpers.EncryptionHelper;
import com.appsmith.server.configurations.CommonConfig;
import com.appsmith.server.domains.LoginSource;
import com.appsmith.server.domains.OrganizationConfiguration;
import com.appsmith.server.domains.User;
import com.appsmith.server.exceptions.AppsmithError;
import com.appsmith.server.helpers.SecureBaseUrlResolver;
import com.appsmith.server.helpers.UserUtils;
import com.appsmith.server.repositories.UserRepository;
import com.appsmith.server.services.OrganizationService;
import com.appsmith.server.services.SessionUserService;
import com.fasterxml.jackson.databind.JsonNode;
import org.apache.hc.core5.http.NameValuePair;
import org.apache.hc.core5.net.WWWFormCodec;
import org.bson.Document;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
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
import org.springframework.web.reactive.function.BodyInserters;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.never;
import static org.springframework.data.mongodb.core.query.Criteria.where;

/**
 * The emergency account recovery route that {@code appsmithctl recover-account} calls on the loopback address when
 * no instance administrator can sign in. The tests call the real HTTP listener of the server, as the command does.
 * <ul>
 *   <li>A request gets a link only with a valid one-time proof. Every other request gets one generic refusal.</li>
 *   <li>Only an instance administrator gets a link.</li>
 *   <li>An administrator who signs in with single sign-on gets a link only after an explicit confirmation.</li>
 * </ul>
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = AccountRecoveryProofFile.DIRECTORY_PROPERTY)
class InternalAccountRecoveryTest {

    private static final String RECOVERY_PATH = "/internal/v1/account-recovery";
    private static final String RESET_PASSWORD_PATH = "/api/v1/users/resetPassword";
    private static final String LOGIN_PATH = "/api/v1/login";
    private static final String FORGOT_PASSWORD_PATH = "/api/v1/users/forgotPassword";
    private static final String BASE_URL = "https://my-instance.example.com";
    private static final String OPERATOR_ADDRESS = "https://address-from-the-operator.example.com:8443";
    private static final String OLD_PASSWORD = "Old-Password-1234";
    private static final String NEW_PASSWORD = "New-Password-1234";
    private static final String EMERGENCY_COMMAND_ISSUER = "appsmithctl";
    private static final String LOG_CAPTURE_CHECK = "emergency-account-recovery-log-capture-check";
    private static final String LINK_PATTERN = "/user/resetPassword?token=";
    private static final String TOKEN_COLLECTION = "passwordResetToken";

    // The error codes are part of the contract with the command, so the tests spell them out.
    private static final String ACCOUNT_NOT_ELIGIBLE_CODE = "AE-RCV-4003";
    private static final String FORM_LOGIN_DISABLED_CODE = "AE-RCV-4004";
    private static final String BASE_URL_NOT_SET_CODE = "AE-RCV-4005";
    private static final String PROOF_REJECTED_CODE = "AE-RCV-4007";
    private static final String SSO_CONFIRMATION_REQUIRED_CODE = "AE-RCV-4008";

    @LocalServerPort
    private int port;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private UserUtils userUtils;

    @Autowired
    private OrganizationService organizationService;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private ReactiveMongoTemplate mongoTemplate;

    @Autowired
    private CommonConfig commonConfig;

    @MockitoSpyBean
    private SecureBaseUrlResolver secureBaseUrlResolver;

    @MockitoSpyBean
    private SessionUserService sessionUserService;

    private WebTestClient webTestClient;
    private String organizationId;
    private User formLoginSwitcher;
    private final List<User> savedAccounts = new ArrayList<>();
    private final List<User> promotedAdministrators = new ArrayList<>();

    private Logger rootLogger;
    private Logger appsmithLogger;
    private Level previousLevel;
    private ListAppender<ILoggingEvent> logAppender;

    @BeforeEach
    void setUp() {
        webTestClient = WebTestClient.bindToServer()
                .baseUrl("http://127.0.0.1:" + port)
                .responseTimeout(Duration.ofSeconds(30))
                .build();
        organizationId = organizationService.getCurrentUserOrganizationId().block();
        AccountRecoveryProofFile.clear();
        Mockito.doReturn(Mono.just(BASE_URL)).when(secureBaseUrlResolver).getConfiguredBaseUrl();
    }

    /** Every cleanup step runs, also after an earlier step fails. The first failure is reported at the end. */
    @AfterEach
    void tearDown() {
        List<Runnable> steps = new ArrayList<>();
        steps.add(this::stopLogCapture);
        steps.add(AccountRecoveryProofFile::clear);
        steps.add(() -> commonConfig.setIsCloudHosting(false));
        steps.add(() -> {
            if (formLoginSwitcher != null) {
                setFormLoginEnabled(true);
                formLoginSwitcher = null;
            }
        });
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
    void should_returnRecoveryLinkThatWorksOnce_when_proofIsValidAndAdministratorSignsInWithPassword() {
        // Given
        User administrator = saveAdministrator(account -> {});
        Instant before = Instant.now();

        // When
        WebTestClient.ResponseSpec response = recoverWithValidProof(administrator.getEmail());

        // Then
        JsonNode body = response.expectStatus()
                .isOk()
                .expectHeader()
                .value(HttpHeaders.CACHE_CONTROL, cacheControl -> assertThat(cacheControl)
                        .contains("no-store"))
                .expectBody(JsonNode.class)
                .returnResult()
                .getResponseBody();
        assertThat(body).isNotNull();
        List<String> fields = new ArrayList<>();
        body.get("data").fieldNames().forEachRemaining(fields::add);
        assertThat(fields).containsExactlyInAnyOrder("link", "expiresAt", "type");
        String link = body.at("/data/link").asText();
        assertThat(link).startsWith(BASE_URL + LINK_PATTERN);
        assertThat(body.at("/data/type").asText()).isEqualTo("RECOVERY");
        assertThat(Instant.parse(body.at("/data/expiresAt").asText()))
                .isBetween(
                        before.plus(Duration.ofMinutes(15)).minusSeconds(1),
                        Instant.now().plus(Duration.ofMinutes(15)).plusSeconds(1));
        Document token = storedToken(administrator);
        assertThat(token.getString("issuedBy")).isEqualTo(EMERGENCY_COMMAND_ISSUER);
        assertThat(token.getString("linkType")).isEqualTo("RECOVERY");

        String encryptedToken = encryptedTokenOf(link);
        resetPassword(encryptedToken, NEW_PASSWORD)
                .expectStatus()
                .isOk()
                .expectBody()
                .jsonPath("$.data")
                .isEqualTo(true);
        assertPassword(administrator, NEW_PASSWORD);
        Mockito.verify(sessionUserService).logoutAllSessions(administrator.getEmail());

        // The link works once.
        resetPassword(encryptedToken, "Second-Password-1234")
                .expectStatus()
                .isBadRequest()
                .expectBody()
                .jsonPath("$.responseMeta.error.code")
                .isEqualTo(AppsmithError.INVALID_PASSWORD_RESET.getAppErrorCode());
        assertPassword(administrator, NEW_PASSWORD);
    }

    @Test
    void should_returnActivationLinkThatEnablesAccount_when_administratorWasInvitedAndNeverSignedIn() {
        // Given
        User invited = saveAdministrator(account -> {
            account.setIsEnabled(false);
            account.setPassword(null);
        });

        // When
        WebTestClient.ResponseSpec response = recoverWithValidProof(invited.getEmail());

        // Then
        JsonNode body = response.expectStatus()
                .isOk()
                .expectBody(JsonNode.class)
                .returnResult()
                .getResponseBody();
        assertThat(body).isNotNull();
        assertThat(body.at("/data/type").asText()).isEqualTo("ACTIVATION");
        Document token = storedToken(invited);
        assertThat(token.getString("issuedBy")).isEqualTo(EMERGENCY_COMMAND_ISSUER);
        assertThat(token.getString("linkType")).isEqualTo("ACTIVATION");

        resetPassword(encryptedTokenOf(body.at("/data/link").asText()), NEW_PASSWORD)
                .expectStatus()
                .isOk();
        User activated = userRepository.findById(invited.getId()).block();
        assertThat(activated).isNotNull();
        assertThat(activated.isEnabled()).isTrue();
        assertPassword(invited, NEW_PASSWORD);
    }

    @Test
    void should_issueLinkForTheAdministrator_when_emailIsSentInDifferentLetterCase() {
        // Given
        User administrator = saveAdministrator(account -> {});

        // When
        WebTestClient.ResponseSpec response =
                recoverWithValidProof(administrator.getEmail().toUpperCase(Locale.ROOT));

        // Then
        response.expectStatus().isOk().expectBody().jsonPath("$.data.type").isEqualTo("RECOVERY");
        assertThat(storedToken(administrator)).isNotNull();
    }

    @ParameterizedTest(name = "proof case is {0}")
    @ValueSource(
            strings = {
                "WRONG_PROOF",
                "PROOF_NOT_HEX",
                "PROOF_MISSING",
                "DEADLINE_PASSED",
                "DEADLINE_TOO_FAR_AHEAD",
                "FILE_MODE_NOT_0600",
                "FILE_IS_SYMBOLIC_LINK",
                "FILE_IS_NOT_JSON"
            })
    void should_answerExactlyAsWithoutProofFile_when_proofIsNotValid(String proofCase) throws IOException {
        // Given
        User administrator = saveAdministrator(account -> {});
        String proof = AccountRecoveryProofFile.newProof();
        String refusalWithoutProofFile = refusalWithoutProofFile(administrator);

        Map<String, Object> request = requestBody(administrator.getEmail(), proof);
        AccountRecoveryProofFile.write(proof, Instant.now().plusSeconds(30));
        switch (proofCase) {
            case "WRONG_PROOF" -> request.put("proof", AccountRecoveryProofFile.newProof());
            case "PROOF_NOT_HEX" -> request.put("proof", "not-a-proof");
            case "PROOF_MISSING" -> request.remove("proof");
            case "DEADLINE_PASSED" ->
                AccountRecoveryProofFile.write(proof, Instant.now().minusSeconds(1));
            case "DEADLINE_TOO_FAR_AHEAD" ->
                AccountRecoveryProofFile.write(proof, Instant.now().plusSeconds(120));
            case "FILE_MODE_NOT_0600" ->
                Files.setPosixFilePermissions(
                        AccountRecoveryProofFile.FILE, PosixFilePermissions.fromString("rw-r--r--"));
            case "FILE_IS_SYMBOLIC_LINK" -> {
                Path target = AccountRecoveryProofFile.DIRECTORY.resolve("target.json");
                Files.move(AccountRecoveryProofFile.FILE, target);
                Files.createSymbolicLink(AccountRecoveryProofFile.FILE, target);
            }
            default -> AccountRecoveryProofFile.writeContent("not json");
        }

        // When
        WebTestClient.ResponseSpec response = postRecovery(request);

        // Then
        // The whole body is compared as text. No field is left out, so no case can be told from another.
        String refusal = response.expectStatus()
                .isForbidden()
                .expectBody(String.class)
                .returnResult()
                .getResponseBody();
        assertThat(refusal).isEqualTo(refusalWithoutProofFile);
        assertThat(storedToken(administrator)).isNull();
    }

    @Test
    void should_refuseSecondRequest_when_sameValidProofIsSentAgain() {
        // Given
        User administrator = saveAdministrator(account -> {});
        String proof = AccountRecoveryProofFile.newProof();
        String refusalWithoutProofFile = refusalWithoutProofFile(administrator);
        AccountRecoveryProofFile.write(proof, Instant.now().plusSeconds(30));
        postRecovery(requestBody(administrator.getEmail(), proof))
                .expectStatus()
                .isOk();
        assertThat(AccountRecoveryProofFile.FILE).doesNotExist();
        Document firstToken = storedToken(administrator);

        // When
        WebTestClient.ResponseSpec response = postRecovery(requestBody(administrator.getEmail(), proof));

        // Then
        String refusal = response.expectStatus()
                .isForbidden()
                .expectBody(String.class)
                .returnResult()
                .getResponseBody();
        assertThat(refusal).isEqualTo(refusalWithoutProofFile);
        assertThat(storedToken(administrator).getString("tokenHashV2")).isEqualTo(firstToken.getString("tokenHashV2"));
    }

    @Test
    void should_useUpProofFile_when_wrongProofIsSent() {
        // Given
        User administrator = saveAdministrator(account -> {});
        String proof = AccountRecoveryProofFile.newProof();
        AccountRecoveryProofFile.write(proof, Instant.now().plusSeconds(30));
        postRecovery(requestBody(administrator.getEmail(), AccountRecoveryProofFile.newProof()))
                .expectStatus()
                .isForbidden();
        assertThat(AccountRecoveryProofFile.FILE).doesNotExist();

        // When
        WebTestClient.ResponseSpec response = postRecovery(requestBody(administrator.getEmail(), proof));

        // Then
        response.expectStatus()
                .isForbidden()
                .expectBody()
                .jsonPath("$.responseMeta.error.code")
                .isEqualTo(PROOF_REJECTED_CODE);
        assertThat(storedToken(administrator)).isNull();
    }

    @ParameterizedTest(name = "header is {0}")
    @ValueSource(
            strings = {
                "X-Forwarded-For: 127.0.0.1",
                "X-Forwarded-For: 203.0.113.7",
                "Forwarded: for=127.0.0.1",
                // The server removes these headers from the request the controller sees, and they leave the
                // remote address of that request as it is. Only the headers on the socket show them.
                "X-Forwarded-Host: my-instance.example.com",
                "X-Forwarded-Proto: https"
            })
    void should_refuseAndKeepProofFile_when_requestCarriesAForwardingHeader(String header) {
        // Given
        User administrator = saveAdministrator(account -> {});
        String proof = AccountRecoveryProofFile.newProof();
        String refusalWithoutProofFile = refusalWithoutProofFile(administrator);
        AccountRecoveryProofFile.write(proof, Instant.now().plusSeconds(30));
        String[] nameAndValue = header.split(": ");

        // When
        WebTestClient.ResponseSpec response = webTestClient
                .post()
                .uri(RECOVERY_PATH)
                .header(nameAndValue[0], nameAndValue[1])
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(requestBody(administrator.getEmail(), proof))
                .exchange();

        // Then
        String refusal = response.expectStatus()
                .isForbidden()
                .expectBody(String.class)
                .returnResult()
                .getResponseBody();
        assertThat(refusal).isEqualTo(refusalWithoutProofFile);
        assertThat(storedToken(administrator)).isNull();
        // Such a request is refused before the proof file is looked at.
        assertThat(AccountRecoveryProofFile.FILE).exists();
    }

    @ParameterizedTest(name = "account is {0}")
    @ValueSource(
            strings = {
                "ORDINARY_USER",
                "ORDINARY_USER_WHO_SIGNS_IN_WITH_SINGLE_SIGN_ON",
                "SYSTEM_GENERATED_ADMINISTRATOR",
                "ADMINISTRATOR_NOT_ENABLED_WHO_SIGNS_IN_WITH_SINGLE_SIGN_ON"
            })
    void should_answerExactlyAsForUnknownEmail_when_accountCannotBeRecovered(String accountCase) {
        // Given
        String unknownEmail = "unknown-" + UUID.randomUUID() + "@example.com";
        String unknownEmailRefusal = recoverWithValidProof(unknownEmail, true)
                .expectStatus()
                .isBadRequest()
                .expectBody(String.class)
                .returnResult()
                .getResponseBody();
        assertThat(unknownEmailRefusal).contains(ACCOUNT_NOT_ELIGIBLE_CODE);
        User account =
                switch (accountCase) {
                    case "ORDINARY_USER" -> saveAccount(user -> {});
                    case "ORDINARY_USER_WHO_SIGNS_IN_WITH_SINGLE_SIGN_ON" ->
                        saveAccount(user -> {
                            user.setSource(LoginSource.GOOGLE);
                            user.setPassword(null);
                        });
                    case "SYSTEM_GENERATED_ADMINISTRATOR" -> saveAdministrator(user -> user.setIsSystemGenerated(true));
                    default ->
                        saveAdministrator(user -> {
                            user.setSource(LoginSource.GOOGLE);
                            user.setPassword(null);
                            user.setIsEnabled(false);
                        });
                };

        // When
        WebTestClient.ResponseSpec response = recoverWithValidProof(account.getEmail(), true);

        // Then
        String refusal = response.expectStatus()
                .isBadRequest()
                .expectBody(String.class)
                .returnResult()
                .getResponseBody();
        assertThat(refusal).isEqualTo(unknownEmailRefusal);
        assertThat(storedToken(account)).isNull();
    }

    @ParameterizedTest(name = "allowSsoLocalPassword is {0}")
    @ValueSource(strings = {"false", "absent"})
    void should_askForConfirmation_when_administratorSignsInWithSingleSignOn(String allowSsoLocalPassword) {
        // Given
        User ssoAdministrator = saveSsoAdministrator();
        String proof = AccountRecoveryProofFile.newProof();
        AccountRecoveryProofFile.write(proof, Instant.now().plusSeconds(30));
        Map<String, Object> request = requestBody(ssoAdministrator.getEmail(), proof);
        if ("false".equals(allowSsoLocalPassword)) {
            request.put("allowSsoLocalPassword", false);
        }

        // When
        WebTestClient.ResponseSpec response = postRecovery(request);

        // Then
        response.expectStatus()
                .isBadRequest()
                .expectBody()
                .jsonPath("$.responseMeta.error.code")
                .isEqualTo(SSO_CONFIRMATION_REQUIRED_CODE);
        assertThat(storedToken(ssoAdministrator)).isNull();
    }

    @ParameterizedTest(name = "administrator signs in with {0}")
    @EnumSource(
            value = LoginSource.class,
            names = {"GOOGLE", "KEYCLOAK", "OIDC"})
    void should_letSsoAdministratorSetPasswordAndSignInWithIt_when_localPasswordIsConfirmed(LoginSource source) {
        // Given
        User ssoAdministrator = saveSsoAdministrator(source);

        // When
        JsonNode body = recoverWithValidProof(ssoAdministrator.getEmail(), true)
                .expectStatus()
                .isOk()
                .expectBody(JsonNode.class)
                .returnResult()
                .getResponseBody();

        // Then
        assertThat(body).isNotNull();
        assertThat(body.at("/data/type").asText()).isEqualTo("SSO_LOCAL_PASSWORD");
        Document token = storedToken(ssoAdministrator);
        assertThat(token.getString("issuedBy")).isEqualTo(EMERGENCY_COMMAND_ISSUER);
        assertThat(token.getString("linkType")).isEqualTo("SSO_LOCAL_PASSWORD");
        // The account has no password yet, so form login refuses it.
        assertThat(signInRedirect(ssoAdministrator.getEmail(), NEW_PASSWORD)).contains("error=true");

        String encryptedToken = encryptedTokenOf(body.at("/data/link").asText());
        resetPassword(encryptedToken, NEW_PASSWORD).expectStatus().isOk();

        assertPassword(ssoAdministrator, NEW_PASSWORD);
        Mockito.verify(sessionUserService).logoutAllSessions(ssoAdministrator.getEmail());
        // The account keeps its sign-in source. Single sign-on works as before.
        User stored = userRepository.findById(ssoAdministrator.getId()).block();
        assertThat(stored).isNotNull();
        assertThat(stored.getSource()).isEqualTo(source);
        assertThat(signInRedirect(ssoAdministrator.getEmail(), NEW_PASSWORD)).doesNotContain("error");
        assertThat(signInRedirect(ssoAdministrator.getEmail(), "Wrong-Password-5678"))
                .contains("error=true");

        // The link works once.
        resetPassword(encryptedToken, "Second-Password-1234")
                .expectStatus()
                .isBadRequest()
                .expectBody()
                .jsonPath("$.responseMeta.error.code")
                .isEqualTo(AppsmithError.INVALID_PASSWORD_RESET.getAppErrorCode());
    }

    @Test
    void should_refuseSsoAdministratorLink_when_accountStoppedBeingInstanceAdministrator() {
        // Given
        User ssoAdministrator = saveSsoAdministrator();
        String encryptedToken = recoveryToken(ssoAdministrator, true);
        userUtils.removeInstanceAdmin(List.of(ssoAdministrator)).block();
        promotedAdministrators.remove(ssoAdministrator);

        // When
        WebTestClient.ResponseSpec response = resetPassword(encryptedToken, NEW_PASSWORD);

        // Then
        response.expectStatus()
                .isBadRequest()
                .expectBody()
                .jsonPath("$.responseMeta.error.code")
                .isEqualTo(AppsmithError.INVALID_PASSWORD_RESET.getAppErrorCode());
        User stored = userRepository.findById(ssoAdministrator.getId()).block();
        assertThat(stored).isNotNull();
        assertThat(stored.getPassword()).isNull();
        Mockito.verify(sessionUserService, never()).logoutAllSessions(ssoAdministrator.getEmail());
    }

    @Test
    void should_refuseSsoAdministratorLink_when_accountWasDisabledAfterLinkWasIssued() {
        // Given
        User ssoAdministrator = saveSsoAdministrator();
        String encryptedToken = recoveryToken(ssoAdministrator, true);
        updateAccount(ssoAdministrator, new Update().set("isEnabled", false));

        // When
        WebTestClient.ResponseSpec response = resetPassword(encryptedToken, NEW_PASSWORD);

        // Then
        response.expectStatus()
                .isBadRequest()
                .expectBody()
                .jsonPath("$.responseMeta.error.code")
                .isEqualTo(AppsmithError.INVALID_PASSWORD_RESET.getAppErrorCode());
        User stored = userRepository.findById(ssoAdministrator.getId()).block();
        assertThat(stored).isNotNull();
        assertThat(stored.getPassword()).isNull();
        assertThat(stored.isEnabled()).isFalse();
    }

    @Test
    void should_refuseSsoAdministratorLink_when_tokenWasNotIssuedByTheEmergencyCommand() {
        // Given
        User ssoAdministrator = saveSsoAdministrator();
        User otherAdministrator = saveAdministrator(account -> {});
        String encryptedToken = recoveryToken(ssoAdministrator, true);
        assertThat(storedToken(ssoAdministrator).getString("linkType")).isEqualTo("SSO_LOCAL_PASSWORD");
        // Only the emergency command may issue this type. Here the stored token names another issuer.
        updateToken(ssoAdministrator, new Update().set("issuedBy", otherAdministrator.getId()));

        // When
        WebTestClient.ResponseSpec response = resetPassword(encryptedToken, NEW_PASSWORD);

        // Then
        response.expectStatus()
                .isBadRequest()
                .expectBody()
                .jsonPath("$.responseMeta.error.code")
                .isEqualTo(AppsmithError.INVALID_PASSWORD_RESET.getAppErrorCode());
        User stored = userRepository.findById(ssoAdministrator.getId()).block();
        assertThat(stored).isNotNull();
        assertThat(stored.getPassword()).isNull();
    }

    @Test
    void should_refuseSsoAdministratorLink_when_itsExpiryHasPassed() {
        // Given
        User ssoAdministrator = saveSsoAdministrator();
        String encryptedToken = recoveryToken(ssoAdministrator, true);
        updateToken(
                ssoAdministrator,
                new Update().set("expiresAt", Date.from(Instant.now().minusSeconds(1))));

        // When
        WebTestClient.ResponseSpec response = resetPassword(encryptedToken, NEW_PASSWORD);

        // Then
        response.expectStatus()
                .isBadRequest()
                .expectBody()
                .jsonPath("$.responseMeta.error.code")
                .isEqualTo(AppsmithError.INVALID_PASSWORD_RESET.getAppErrorCode());
        User stored = userRepository.findById(ssoAdministrator.getId()).block();
        assertThat(stored).isNotNull();
        assertThat(stored.getPassword()).isNull();
    }

    @ParameterizedTest(name = "administrator signs in with {0}")
    @EnumSource(
            value = LoginSource.class,
            names = {"FORM", "GOOGLE"})
    void should_keepEmergencyLink_when_forgotPasswordIsRequestedWhileLinkIsValid(LoginSource source) {
        // Given
        User administrator =
                LoginSource.FORM.equals(source) ? saveAdministrator(account -> {}) : saveSsoAdministrator();
        String encryptedToken = recoveryToken(administrator, true);
        Document issued = storedToken(administrator);

        // When
        WebTestClient.ResponseSpec response = webTestClient
                .post()
                .uri(FORGOT_PASSWORD_PATH)
                .header(HttpHeaders.ORIGIN, BASE_URL)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("email", administrator.getEmail()))
                .exchange();

        // Then
        response.expectStatus().isOk();
        Document stored = storedToken(administrator);
        assertThat(stored.getString("tokenHashV2")).isEqualTo(issued.getString("tokenHashV2"));
        assertThat(stored.getString("issuedBy")).isEqualTo(EMERGENCY_COMMAND_ISSUER);
        assertThat(stored.getString("linkType")).isEqualTo(issued.getString("linkType"));
        // The link from the command still works.
        resetPassword(encryptedToken, NEW_PASSWORD).expectStatus().isOk();
        assertPassword(administrator, NEW_PASSWORD);
    }

    @Test
    void should_refuseRecoveryLink_when_administratorSwitchedToSingleSignOnAfterLinkWasIssued() {
        // Given
        User administrator = saveAdministrator(account -> {});
        String encryptedToken = recoveryToken(administrator, false);
        assertThat(storedToken(administrator).getString("linkType")).isEqualTo("RECOVERY");
        updateAccount(administrator, new Update().set("source", LoginSource.GOOGLE.name()));

        // When
        WebTestClient.ResponseSpec response = resetPassword(encryptedToken, NEW_PASSWORD);

        // Then
        response.expectStatus()
                .isBadRequest()
                .expectBody()
                .jsonPath("$.responseMeta.error.code")
                .isEqualTo(AppsmithError.INVALID_PASSWORD_RESET.getAppErrorCode());
        assertPassword(administrator, OLD_PASSWORD);
    }

    @Test
    void should_return400WithFormLoginDisabledCode_when_formLoginIsTurnedOff() {
        // Given
        User administrator = saveAdministrator(account -> {});
        formLoginSwitcher = administrator;
        setFormLoginEnabled(false);

        // When
        WebTestClient.ResponseSpec response = recoverWithValidProof(administrator.getEmail());

        // Then
        response.expectStatus()
                .isBadRequest()
                .expectBody()
                .jsonPath("$.responseMeta.error.code")
                .isEqualTo(FORM_LOGIN_DISABLED_CODE);
        assertThat(storedToken(administrator)).isNull();
        // The route never turns form login on.
        OrganizationConfiguration configuration =
                organizationService.getCurrentUserOrganization().block().getOrganizationConfiguration();
        assertThat(configuration.getIsFormLoginEnabled()).isFalse();
    }

    @ParameterizedTest(name = "administrator signs in with {0}")
    @ValueSource(strings = {"FORM", "GOOGLE"})
    void should_return400WithBaseUrlNotSetCode_when_baseUrlIsNotConfigured(String source) {
        // Given
        User administrator = "FORM".equals(source) ? saveAdministrator(account -> {}) : saveSsoAdministrator();
        Mockito.doReturn(Mono.empty()).when(secureBaseUrlResolver).getConfiguredBaseUrl();

        // When
        WebTestClient.ResponseSpec response = webTestClient
                .post()
                .uri(RECOVERY_PATH)
                // The link is never built from a request header.
                .header(HttpHeaders.ORIGIN, BASE_URL)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(requestWithValidProof(administrator.getEmail(), true))
                .exchange();

        // Then
        response.expectStatus()
                .isBadRequest()
                .expectBody()
                .jsonPath("$.responseMeta.error.code")
                .isEqualTo(BASE_URL_NOT_SET_CODE);
        assertThat(storedToken(administrator)).isNull();
    }

    @ParameterizedTest(name = "administrator signs in with {0}")
    @ValueSource(strings = {"FORM", "GOOGLE"})
    void should_issueLinkOnTheAddressFromTheOperator_when_baseUrlIsNotConfigured(String source) {
        // Given
        User administrator = "FORM".equals(source) ? saveAdministrator(account -> {}) : saveSsoAdministrator();
        Mockito.doReturn(Mono.empty()).when(secureBaseUrlResolver).getConfiguredBaseUrl();
        Map<String, Object> request = requestWithValidProof(administrator.getEmail(), true);
        request.put("baseUrl", OPERATOR_ADDRESS + "/");

        // When
        JsonNode body = postRecovery(request)
                .expectStatus()
                .isOk()
                .expectBody(JsonNode.class)
                .returnResult()
                .getResponseBody();

        // Then
        assertThat(body).isNotNull();
        String link = body.at("/data/link").asText();
        assertThat(link).startsWith(OPERATOR_ADDRESS + "/user/resetPassword?token=");
        resetPassword(encryptedTokenOf(link), NEW_PASSWORD).expectStatus().isOk();
    }

    @ParameterizedTest(name = "address is \"{0}\"")
    @ValueSource(
            strings = {
                " ",
                "not an address",
                "appsmith.example.com",
                "//appsmith.example.com",
                "https://",
                "ftp://appsmith.example.com",
                "javascript:alert(1)",
                "https://appsmith.example.com/a-path",
                "https://appsmith.example.com?a=query",
                "https://appsmith.example.com#a-fragment",
                "https://someone@appsmith.example.com",
                "https://appsmith.example.com\\@another.example.com",
                "https://appsmith.example.com\u0000.another.example.com",
                "https://appsmith.example.com\u001b[2J",
                "https://appsmith.example.com:123456",
                "https://appsmith.example.com:65536",
                "https://appsmith.example.com:0",
                "https://-appsmith.example.com"
            })
    void should_return400WithBaseUrlNotSetCode_when_addressFromTheOperatorIsNotAnOrigin(String address) {
        // Given
        User administrator = saveSsoAdministrator();
        Mockito.doReturn(Mono.empty()).when(secureBaseUrlResolver).getConfiguredBaseUrl();
        Map<String, Object> request = requestWithValidProof(administrator.getEmail(), true);
        request.put("baseUrl", address);

        // When
        WebTestClient.ResponseSpec response = postRecovery(request);

        // Then
        response.expectStatus()
                .isBadRequest()
                .expectBody()
                .jsonPath("$.responseMeta.error.code")
                .isEqualTo(BASE_URL_NOT_SET_CODE);
        assertThat(storedToken(administrator)).isNull();
    }

    @ParameterizedTest(name = "address is \"{0}\"")
    @ValueSource(
            strings = {
                "http://appsmith_1",
                "https://my_appsmith:8080",
                "https://appsmith.example.com:8443",
                "https://appsmith.example.com:65535",
                "https://[::1]:8080",
                "http://192.168.1.20",
                "https://appsmith.example.com.",
                "HTTPS://Appsmith.Example.COM"
            })
    void should_issueLinkOnTheAddressInLowerCase_when_addressFromTheOperatorIsAnOrigin(String address) {
        // Given
        User administrator = saveAdministrator(account -> {});
        Mockito.doReturn(Mono.empty()).when(secureBaseUrlResolver).getConfiguredBaseUrl();
        Map<String, Object> request = requestWithValidProof(administrator.getEmail(), false);
        request.put("baseUrl", address);

        // When
        JsonNode body = postRecovery(request)
                .expectStatus()
                .isOk()
                .expectBody(JsonNode.class)
                .returnResult()
                .getResponseBody();

        // Then
        assertThat(body).isNotNull();
        assertThat(body.at("/data/link").asText())
                .startsWith(address.toLowerCase(Locale.ROOT) + "/user/resetPassword?token=");
    }

    @ParameterizedTest(name = "administrator signs in with {0}")
    @ValueSource(strings = {"FORM", "GOOGLE"})
    void should_issueLinkOnTheConfiguredBaseUrl_when_requestAlsoCarriesAnAddress(String source) {
        // Given
        User administrator = "FORM".equals(source) ? saveAdministrator(account -> {}) : saveSsoAdministrator();
        Map<String, Object> request = requestWithValidProof(administrator.getEmail(), true);
        request.put("baseUrl", OPERATOR_ADDRESS);

        // When
        JsonNode body = postRecovery(request)
                .expectStatus()
                .isOk()
                .expectBody(JsonNode.class)
                .returnResult()
                .getResponseBody();

        // Then
        assertThat(body).isNotNull();
        assertThat(body.at("/data/link").asText()).startsWith(BASE_URL + "/user/resetPassword?token=");
    }

    @Test
    void should_returnUnsupportedOperation_when_instanceIsAppsmithCloud() {
        // Given
        User administrator = saveAdministrator(account -> {});
        commonConfig.setIsCloudHosting(true);

        // When
        WebTestClient.ResponseSpec response = recoverWithValidProof(administrator.getEmail());

        // Then
        response.expectStatus()
                .isBadRequest()
                .expectBody()
                .jsonPath("$.responseMeta.error.code")
                .isEqualTo(AppsmithError.UNSUPPORTED_OPERATION.getAppErrorCode());
        assertThat(storedToken(administrator)).isNull();
    }

    @Test
    void should_logUserIdAndNoProofCredentialOrEmail_when_requestsAreRefusedAndALinkIsIssuedAndUsed() {
        // Given
        User administrator = saveAdministrator(account -> {});
        String wrongProof = AccountRecoveryProofFile.newProof();
        String proof = AccountRecoveryProofFile.newProof();
        startLogCapture();

        // When
        AccountRecoveryProofFile.write(proof, Instant.now().plusSeconds(30));
        postRecovery(requestBody(administrator.getEmail(), wrongProof))
                .expectStatus()
                .isForbidden();
        AccountRecoveryProofFile.write(proof, Instant.now().plusSeconds(30));
        JsonNode body = postRecovery(requestBody(administrator.getEmail(), proof))
                .expectStatus()
                .isOk()
                .expectBody(JsonNode.class)
                .returnResult()
                .getResponseBody();
        assertThat(body).isNotNull();
        String encryptedToken = encryptedTokenOf(body.at("/data/link").asText());
        resetPassword(encryptedToken, NEW_PASSWORD).expectStatus().isOk();

        // Then
        String rawToken = rawTokenOf(encryptedToken);
        List<ILoggingEvent> events = capturedLogEvents();
        List<String> logged =
                events.stream().map(InternalAccountRecoveryTest::renderLogEvent).toList();
        assertThat(logged).anyMatch(line -> line.contains(LOG_CAPTURE_CHECK));
        assertThat(events)
                .anyMatch(event -> event.getLevel() == Level.WARN
                        && renderLogEvent(event).contains("Emergency account recovery request refused"));
        assertThat(events)
                .anyMatch(event -> event.getLevel() == Level.INFO
                        && renderLogEvent(event).contains("Account recovery link generated")
                        && renderLogEvent(event).contains("emergency command")
                        && renderLogEvent(event).contains("RECOVERY")
                        && renderLogEvent(event).contains(administrator.getId()));
        assertThat(logged)
                .anyMatch(line -> line.contains("Account recovery link used")
                        && line.contains(EMERGENCY_COMMAND_ISSUER)
                        && line.contains(administrator.getId()));
        assertThat(logged).noneMatch(line -> line.contains(proof));
        assertThat(logged).noneMatch(line -> line.contains(wrongProof));
        assertThat(logged).noneMatch(line -> line.contains(rawToken));
        assertThat(logged).noneMatch(line -> line.contains(encryptedToken));
        // The same token encrypts to a different text each time, so no line may hold a link of any form.
        assertThat(logged).noneMatch(line -> line.contains(LINK_PATTERN));
        assertThat(logged).noneMatch(line -> line.contains(NEW_PASSWORD));
        assertThat(logged).noneMatch(line -> line.contains(administrator.getEmail()));
    }

    @Test
    void should_keepOtherInternalRoutesBehindSignIn_when_callerHasNoSession() {
        // Given
        String proof = AccountRecoveryProofFile.newProof();
        AccountRecoveryProofFile.write(proof, Instant.now().plusSeconds(30));
        Map<String, Object> request = requestBody("unknown-" + UUID.randomUUID() + "@example.com", proof);

        // When
        WebTestClient.ResponseSpec otherInternalRoute =
                webTestClient.get().uri("/internal/v1/tenants/users-usergroups").exchange();
        WebTestClient.ResponseSpec pathBelowTheRoute = webTestClient
                .post()
                .uri(RECOVERY_PATH + "/links")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(request)
                .exchange();
        WebTestClient.ResponseSpec otherMethod =
                webTestClient.get().uri(RECOVERY_PATH).exchange();
        WebTestClient.ResponseSpec route = postRecovery(request);

        // Then
        otherInternalRoute.expectStatus().isUnauthorized();
        pathBelowTheRoute.expectStatus().isUnauthorized();
        otherMethod.expectStatus().isUnauthorized();
        // The route itself answers without a session. Here the proof is valid and the email is unknown.
        route.expectStatus()
                .isBadRequest()
                .expectBody()
                .jsonPath("$.responseMeta.error.code")
                .isEqualTo(ACCOUNT_NOT_ELIGIBLE_CODE);
    }

    /** Returns the body of the refusal that a request gets when no proof file exists. */
    private String refusalWithoutProofFile(User administrator) {
        assertThat(AccountRecoveryProofFile.FILE).doesNotExist();
        String refusal = postRecovery(requestBody(administrator.getEmail(), AccountRecoveryProofFile.newProof()))
                .expectStatus()
                .isForbidden()
                .expectBody(String.class)
                .returnResult()
                .getResponseBody();
        assertThat(refusal).contains(PROOF_REJECTED_CODE);
        return refusal;
    }

    private WebTestClient.ResponseSpec recoverWithValidProof(String email) {
        return recoverWithValidProof(email, false);
    }

    private WebTestClient.ResponseSpec recoverWithValidProof(String email, boolean allowSsoLocalPassword) {
        return postRecovery(requestWithValidProof(email, allowSsoLocalPassword));
    }

    /** Writes a new valid proof file and returns the request that matches it. */
    private static Map<String, Object> requestWithValidProof(String email, boolean allowSsoLocalPassword) {
        String proof = AccountRecoveryProofFile.newProof();
        AccountRecoveryProofFile.write(proof, Instant.now().plusSeconds(30));
        Map<String, Object> request = requestBody(email, proof);
        if (allowSsoLocalPassword) {
            request.put("allowSsoLocalPassword", true);
        }
        return request;
    }

    private static Map<String, Object> requestBody(String email, String proof) {
        Map<String, Object> request = new HashMap<>();
        request.put("email", email);
        request.put("proof", proof);
        return request;
    }

    private WebTestClient.ResponseSpec postRecovery(Map<String, Object> request) {
        return webTestClient
                .post()
                .uri(RECOVERY_PATH)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(request)
                .exchange();
    }

    /** Generates a link through the route and returns the encrypted token of the link. */
    private String recoveryToken(User account, boolean allowSsoLocalPassword) {
        JsonNode body = recoverWithValidProof(account.getEmail(), allowSsoLocalPassword)
                .expectStatus()
                .isOk()
                .expectBody(JsonNode.class)
                .returnResult()
                .getResponseBody();
        assertThat(body).isNotNull();
        return encryptedTokenOf(body.at("/data/link").asText());
    }

    /** Uses a link through the route that the reset password page calls. */
    private WebTestClient.ResponseSpec resetPassword(String encryptedToken, String password) {
        return webTestClient
                .put()
                .uri(RESET_PASSWORD_PATH)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("token", encryptedToken, "password", password))
                .exchange();
    }

    /** Signs in through form login and returns the address the server redirects to. */
    private String signInRedirect(String email, String password) {
        HttpHeaders headers = webTestClient
                .post()
                .uri(LOGIN_PATH)
                .header("X-Requested-By", "Appsmith")
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .body(BodyInserters.fromFormData("username", email).with("password", password))
                .exchange()
                .expectStatus()
                .is3xxRedirection()
                .returnResult(String.class)
                .getResponseHeaders();
        assertThat(headers.getLocation()).isNotNull();
        return headers.getLocation().toString();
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

    /** Saves an account, after the given change is applied to it, and makes it an instance administrator. */
    private User saveAdministrator(Consumer<User> change) {
        User saved = saveAccount(change);
        userUtils.makeInstanceAdministrator(List.of(saved)).block();
        promotedAdministrators.add(saved);
        assertThat(userUtils.isSuperUser(saved).block()).isTrue();
        return saved;
    }

    /** Saves an instance administrator as single sign-on leaves the account: enabled, and with no password. */
    private User saveSsoAdministrator() {
        return saveSsoAdministrator(LoginSource.GOOGLE);
    }

    private User saveSsoAdministrator(LoginSource source) {
        return saveAdministrator(account -> {
            account.setSource(source);
            account.setPassword(null);
        });
    }

    /** Saves an active form-login account, after the given change is applied to it. */
    private User saveAccount(Consumer<User> change) {
        User user = new User();
        user.setEmail("emergency-recovery-" + UUID.randomUUID() + "@example.com");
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

    /** Changes the stored token directly, so a test can change it after a link was issued. */
    private void updateToken(User account, Update update) {
        mongoTemplate.updateFirst(tokenQuery(account), update, TOKEN_COLLECTION).block();
    }

    private void setFormLoginEnabled(boolean enabled) {
        OrganizationConfiguration changes = new OrganizationConfiguration();
        changes.setIsFormLoginEnabled(enabled);
        organizationService
                .updateOrganizationConfiguration(changes)
                .contextWrite(reactorContext -> {
                    SecurityContext securityContext = new SecurityContextImpl(new UsernamePasswordAuthenticationToken(
                            formLoginSwitcher, "password", formLoginSwitcher.getAuthorities()));
                    return reactorContext.put(SecurityContext.class, Mono.just(securityContext));
                })
                .block();
    }

    private Document storedToken(User account) {
        return mongoTemplate
                .findOne(tokenQuery(account), Document.class, TOKEN_COLLECTION)
                .block();
    }

    private static Query tokenQuery(User account) {
        return new Query(
                where("email").is(account.getEmail()).and("organizationId").is(account.getOrganizationId()));
    }

    private void assertPassword(User account, String expectedPassword) {
        User stored = userRepository.findById(account.getId()).block();
        assertThat(stored).isNotNull();
        assertThat(passwordEncoder.matches(expectedPassword, stored.getPassword()))
                .isTrue();
    }

    /**
     * Captures the events of every logger. The loggers under {@code com.appsmith} log at DEBUG during the capture.
     * The test profile sets the root logger to error, so without this the statements below error never run and a
     * log assertion could not fail. The capture writes a marker line, and the test checks that the marker arrived.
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

    /** Joins the message, the arguments and the error text of one event, so a credential cannot hide in any of them. */
    private static String renderLogEvent(ILoggingEvent event) {
        String arguments = event.getArgumentArray() == null ? "" : Arrays.toString(event.getArgumentArray());
        // The text of the whole error, with every cause and suppressed error, as Logback prints it.
        String error = ThrowableProxyUtil.asString(event.getThrowableProxy());
        return String.join(" ", event.getFormattedMessage(), arguments, error);
    }
}
