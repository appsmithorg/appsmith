package com.appsmith.server.services;

import com.appsmith.server.configurations.WithMockAppsmithUser;
import com.appsmith.server.domains.LoginSource;
import com.appsmith.server.domains.User;
import com.appsmith.server.exceptions.AppsmithError;
import com.appsmith.server.exceptions.AppsmithException;
import com.appsmith.server.repositories.UserRepository;
import com.appsmith.server.services.ce.UserServiceCE;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * New accounts through {@code UserService#create}, the entry point that form signup and every single sign-on provider
 * use, under separate form signup and single sign-on signup settings.
 */
@SpringBootTest
class UserServiceSignupBySourceTest {

    @Autowired
    UserService userService;

    @Autowired
    UserRepository userRepository;

    @Autowired
    OrganizationService organizationService;

    private final AtomicReference<Boolean> formSignupDisabledBefore = new AtomicReference<>();
    private final AtomicReference<Boolean> ssoSignupDisabledBefore = new AtomicReference<>();
    private final List<String> emails = new ArrayList<>();

    @BeforeEach
    void recordSignupSettings() {
        StepVerifier.create(organizationService.getCurrentUserOrganization())
                .assertNext(organization -> {
                    formSignupDisabledBefore.set(
                            organization.getOrganizationConfiguration().getIsSignupDisabled());
                    ssoSignupDisabledBefore.set(
                            organization.getOrganizationConfiguration().getIsSsoSignupDisabled());
                })
                .verifyComplete();
    }

    @AfterEach
    void restoreSignupSettingsAndDeleteAccounts() {
        setSignupSettings(formSignupDisabledBefore.get(), ssoSignupDisabledBefore.get());
        for (String email : emails) {
            StepVerifier.create(
                            userRepository.findByEmail(email).flatMap(user -> userRepository.deleteById(user.getId())))
                    .verifyComplete();
        }
        emails.clear();
    }

    private void setSignupSettings(Boolean formSignupDisabled, Boolean ssoSignupDisabled) {
        StepVerifier.create(organizationService.getCurrentUserOrganization().flatMap(organization -> {
                    organization.getOrganizationConfiguration().setIsSignupDisabled(formSignupDisabled);
                    organization.getOrganizationConfiguration().setIsSsoSignupDisabled(ssoSignupDisabled);
                    return organizationService.save(organization);
                }))
                .expectNextCount(1)
                .verifyComplete();
    }

    private static Boolean parse(String value) {
        return "unset".equals(value) ? null : Boolean.valueOf(value);
    }

    private User newUser(LoginSource source) {
        String email = "signup-" + source.name().toLowerCase() + "-" + UUID.randomUUID() + "@example.com";
        emails.add(email);
        User user = new User();
        user.setEmail(email);
        user.setSource(source);
        if (source == LoginSource.FORM) {
            user.setPassword("signup-password");
        }
        return user;
    }

    @Test
    @WithMockAppsmithUser
    void should_createSsoAccount_when_ssoSignupIsOnAndFormSignupIsOff() {
        // Given
        setSignupSettings(true, false);
        User user = newUser(LoginSource.GOOGLE);

        // When
        Mono<User> created = userService.create(user);

        // Then
        StepVerifier.create(created)
                .assertNext(account -> {
                    assertThat(account.getEmail()).isEqualTo(user.getEmail());
                    assertThat(account.getSource()).isEqualTo(LoginSource.GOOGLE);
                })
                .verifyComplete();
    }

    @Test
    @WithMockAppsmithUser
    void should_createAccount_when_setupPageCreatesTheFirstAccountAndSignupIsOff() {
        // Given
        setSignupSettings(true, true);
        User user = newUser(LoginSource.FORM);

        // When
        Mono<User> created = userService
                .signupIfAllowed(user)
                .contextWrite(context -> context.put(UserServiceCE.FIRST_ACCOUNT_SETUP_CONTEXT_KEY, true));

        // Then
        StepVerifier.create(created)
                .assertNext(account -> assertThat(account.getEmail()).isEqualTo(user.getEmail()))
                .verifyComplete();
    }

    @ParameterizedTest(name = "form disabled {0}, SSO disabled {1}, source {2}")
    @CsvSource({
        // Single sign-on signup off refuses every single sign-on source, while form signup stays open.
        "false, true,  GOOGLE",
        "false, true,  OIDC",
        "false, true,  KEYCLOAK",
        // Form signup off refuses form signup, while single sign-on signup stays open.
        "true,  false, FORM",
        // An unset single sign-on setting follows form signup, as before the two were split.
        "true,  unset, GITHUB",
    })
    @WithMockAppsmithUser
    void should_refuseAccount_when_signupIsOffForItsSource(
            String formSignupDisabled, String ssoSignupDisabled, LoginSource source) {
        // Given
        setSignupSettings(parse(formSignupDisabled), parse(ssoSignupDisabled));
        User user = newUser(source);
        String email = user.getEmail();

        // When
        Mono<User> created = userService.create(user);

        // Then
        StepVerifier.create(created)
                .expectErrorSatisfies(error -> {
                    assertThat(error).isInstanceOf(AppsmithException.class);
                    assertThat(((AppsmithException) error).getError()).isEqualTo(AppsmithError.SIGNUP_DISABLED);
                    assertThat(error.getMessage()).isEqualTo(AppsmithError.SIGNUP_DISABLED.getMessage(email));
                })
                .verify();
        StepVerifier.create(userRepository.findByEmail(email)).verifyComplete();
    }
}
