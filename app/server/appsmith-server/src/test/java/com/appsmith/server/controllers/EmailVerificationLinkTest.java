package com.appsmith.server.controllers;

import com.appsmith.external.helpers.EncryptionHelper;
import com.appsmith.server.constants.Url;
import com.appsmith.server.domains.EmailVerificationToken;
import com.appsmith.server.domains.User;
import com.appsmith.server.repositories.EmailVerificationTokenRepository;
import com.appsmith.server.repositories.UserRepository;
import com.appsmith.server.services.OrganizationService;
import org.apache.hc.core5.http.message.BasicNameValuePair;
import org.apache.hc.core5.net.WWWFormCodec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.web.context.reactive.ReactiveWebApplicationContext;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.reactive.function.BodyInserters;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.reactive.server.SecurityMockServerConfigurers.springSecurity;

/** The link in the email verification mail, presented to its endpoint as the browser presents it. */
@SpringBootTest
class EmailVerificationLinkTest {

    private static final String ORIGIN = "http://localhost:8080";
    private static final String SESSION_COOKIE = "SESSION";

    @Autowired
    private ReactiveWebApplicationContext context;

    @MockitoSpyBean
    private UserRepository userRepository;

    @Autowired
    private EmailVerificationTokenRepository emailVerificationTokenRepository;

    @Autowired
    private OrganizationService organizationService;

    @Autowired
    private PasswordEncoder passwordEncoder;

    private WebTestClient webTestClient;
    private final List<User> savedAccounts = new ArrayList<>();

    @BeforeEach
    void setUp() {
        webTestClient = WebTestClient.bindToApplicationContext(context)
                .apply(springSecurity())
                .build();
    }

    @AfterEach
    void tearDown() {
        Mockito.reset(userRepository);
        savedAccounts.forEach(user -> {
            emailVerificationTokenRepository
                    .findByEmail(user.getEmail())
                    .flatMap(emailVerificationTokenRepository::delete)
                    .block();
            userRepository.deleteById(user.getId()).block();
        });
        savedAccounts.clear();
    }

    @Test
    void should_neitherVerifyNorSignIn_when_accountIsBlocked() {
        // Given
        User blocked = saveUnverifiedAccount(true);
        String encryptedToken = issueVerificationToken(blocked);

        // When
        WebTestClient.ResponseSpec response = verify(blocked, encryptedToken);

        // Then
        response.expectStatus().is3xxRedirection().expectCookie().doesNotExist(SESSION_COOKIE);
        User afterVerify = userRepository.findById(blocked.getId()).block();
        assertThat(afterVerify).isNotNull();
        assertThat(afterVerify.getEmailVerified()).isNotEqualTo(Boolean.TRUE);
    }

    @Test
    void should_neitherVerifyNorSignInNorLiftTheBlock_when_accountIsBlockedAfterItWasRead() {
        // Given
        User account = saveUnverifiedAccount(false);
        String encryptedToken = issueVerificationToken(account);
        // The link reads the account before an operator blocks it.
        User readBeforeTheBlock = userRepository.findById(account.getId()).block();
        Mockito.doReturn(Mono.just(readBeforeTheBlock))
                .when(userRepository)
                .findByEmailAndOrganizationId(account.getEmail(), account.getOrganizationId());
        account.setIsBlocked(true);
        userRepository.save(account).block();

        // When
        WebTestClient.ResponseSpec response = verify(account, encryptedToken);

        // Then
        response.expectStatus().is3xxRedirection().expectCookie().doesNotExist(SESSION_COOKIE);
        User afterVerify = userRepository.findById(account.getId()).block();
        assertThat(afterVerify).isNotNull();
        assertThat(afterVerify.isBlocked()).isTrue();
        assertThat(afterVerify.getEmailVerified()).isNotEqualTo(Boolean.TRUE);
    }

    @Test
    void should_verifyTheEmailAndSignIn_when_accountIsNotBlocked() {
        // Given
        User account = saveUnverifiedAccount(false);
        String encryptedToken = issueVerificationToken(account);

        // When
        WebTestClient.ResponseSpec response = verify(account, encryptedToken);

        // Then
        response.expectStatus()
                .is3xxRedirection()
                .expectHeader()
                .value(HttpHeaders.LOCATION, location -> assertThat(location).startsWith("/signup-success"))
                .expectCookie()
                .exists(SESSION_COOKIE);
        User afterVerify = userRepository.findById(account.getId()).block();
        assertThat(afterVerify).isNotNull();
        assertThat(afterVerify.getEmailVerified()).isTrue();
    }

    private User saveUnverifiedAccount(boolean blocked) {
        User user = new User();
        user.setEmail("verify-" + UUID.randomUUID() + "@example.com");
        user.setIsEnabled(true);
        user.setIsBlocked(blocked);
        user.setEmailVerified(false);
        user.setOrganizationId(
                organizationService.getCurrentUserOrganizationId().block());
        User saved = userRepository.save(user).block();
        savedAccounts.add(saved);
        return saved;
    }

    private String issueVerificationToken(User user) {
        String token = UUID.randomUUID().toString();
        EmailVerificationToken verificationToken = new EmailVerificationToken();
        verificationToken.setEmail(user.getEmail());
        verificationToken.setOrganizationId(user.getOrganizationId());
        verificationToken.setTokenHash(passwordEncoder.encode(token));
        verificationToken.setTokenGeneratedAt(Instant.now());
        emailVerificationTokenRepository.save(verificationToken).block();

        return EncryptionHelper.encrypt(WWWFormCodec.format(
                List.of(new BasicNameValuePair("email", user.getEmail()), new BasicNameValuePair("token", token)),
                StandardCharsets.UTF_8));
    }

    private WebTestClient.ResponseSpec verify(User user, String encryptedToken) {
        return webTestClient
                .post()
                .uri(Url.USER_URL + "/verifyEmailVerificationToken")
                .header(HttpHeaders.ORIGIN, ORIGIN)
                .header("X-Requested-By", "Appsmith")
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .body(BodyInserters.fromFormData("email", user.getEmail())
                        .with("token", encryptedToken)
                        .with("organizationId", user.getOrganizationId()))
                .exchange();
    }
}
