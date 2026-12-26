package com.appsmith.server.authentication.handlers;

import com.appsmith.server.domains.User;
import com.appsmith.server.helpers.UserOrganizationHelper;
import com.appsmith.server.repositories.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mockito;
import org.springframework.security.authentication.LockedException;
import org.springframework.security.authentication.UserDetailsRepositoryReactiveAuthenticationManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.userdetails.ReactiveUserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.junit.jupiter.SpringExtension;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import static org.assertj.core.api.Assertions.assertThat;

@ExtendWith(SpringExtension.class)
public class CustomFormLoginServiceImplUnitTest {
    private static final String SIGN_IN_EMAIL = "form-login@example.com";
    private static final String SIGN_IN_PASSWORD = "Correct-Password-1234";
    private static final PasswordEncoder PASSWORD_ENCODER = new BCryptPasswordEncoder();

    @MockitoBean
    private UserRepository repository;

    private ReactiveUserDetailsService reactiveUserDetailsService;

    @MockitoBean
    UserOrganizationHelper userOrganizationHelper;

    @BeforeEach
    public void setUp() {
        reactiveUserDetailsService = new CustomFormLoginServiceImpl(repository, userOrganizationHelper);
    }

    @Test
    public void findByUsername_WhenUserNameNotFound_ThrowsException() {
        String sampleEmail = "sample-email@example.com";
        Mockito.when(userOrganizationHelper.getCurrentUserOrganizationId()).thenReturn(Mono.just("default-org-id"));
        Mockito.when(repository.findByEmail(sampleEmail)).thenReturn(Mono.empty());
        Mockito.when(repository.findByEmailAndOrganizationId(Mockito.eq(sampleEmail), Mockito.eq("default-org-id")))
                .thenReturn(Mono.empty());
        Mockito.when(repository.findFirstByEmailIgnoreCaseAndOrganizationIdOrderByCreatedAtDesc(
                        Mockito.eq(sampleEmail), Mockito.any()))
                .thenReturn(Mono.empty());

        StepVerifier.create(reactiveUserDetailsService.findByUsername(sampleEmail))
                .expectError(UsernameNotFoundException.class)
                .verify();
    }

    @Test
    public void findByUsername_WhenUserNameExistsWithOtherCase_ReturnsUser() {
        String sampleEmail2 = "sampleEmail@example.com";
        User user = new User();
        user.setPassword("1234");
        user.setEmail(sampleEmail2.toLowerCase());

        Mockito.when(userOrganizationHelper.getCurrentUserOrganizationId()).thenReturn(Mono.just("default-org-id"));
        Mockito.when(repository.findByEmail(sampleEmail2)).thenReturn(Mono.empty());
        Mockito.when(repository.findByEmailAndOrganizationId(Mockito.eq(sampleEmail2), Mockito.eq("default-org-id")))
                .thenReturn(Mono.empty());
        Mockito.when(repository.findFirstByEmailIgnoreCaseAndOrganizationIdOrderByCreatedAtDesc(
                        Mockito.eq(sampleEmail2), Mockito.any()))
                .thenReturn(Mono.just(user));

        StepVerifier.create(reactiveUserDetailsService.findByUsername(sampleEmail2))
                .assertNext(userDetails -> {
                    assertThat(userDetails.getUsername()).isEqualTo(sampleEmail2.toLowerCase());
                    assertThat(userDetails.getPassword()).isEqualTo("1234");
                })
                .verifyComplete();
    }

    @Test
    void should_refuseAsLocked_when_accountIsBlocked() {
        // Given
        User user = enabledUserWithPassword(SIGN_IN_EMAIL, SIGN_IN_PASSWORD);
        user.setIsBlocked(true);
        stubLookup(user);

        // When
        Mono<Authentication> result = formLoginManager()
                .authenticate(UsernamePasswordAuthenticationToken.unauthenticated(SIGN_IN_EMAIL, SIGN_IN_PASSWORD));

        // Then
        StepVerifier.create(result)
                .expectErrorSatisfies(error ->
                        assertThat(error).isInstanceOf(LockedException.class).hasMessage("User account is locked"))
                .verify();
    }

    @Test
    void should_authenticate_when_accountIsEnabledAndNotBlocked() {
        // Given
        User user = enabledUserWithPassword(SIGN_IN_EMAIL, SIGN_IN_PASSWORD);
        stubLookup(user);

        // When
        Mono<Authentication> result = formLoginManager()
                .authenticate(UsernamePasswordAuthenticationToken.unauthenticated(SIGN_IN_EMAIL, SIGN_IN_PASSWORD));

        // Then
        StepVerifier.create(result)
                .assertNext(authentication ->
                        assertThat(authentication.getPrincipal()).isSameAs(user))
                .verifyComplete();
    }

    private static User enabledUserWithPassword(String email, String password) {
        User user = new User();
        user.setEmail(email);
        user.setPassword(PASSWORD_ENCODER.encode(password));
        user.setIsEnabled(true);
        return user;
    }

    private void stubLookup(User user) {
        Mockito.when(userOrganizationHelper.getCurrentUserOrganizationId()).thenReturn(Mono.just("default-org-id"));
        Mockito.when(repository.findByEmailAndOrganizationId(user.getEmail(), "default-org-id"))
                .thenReturn(Mono.just(user));
        Mockito.when(repository.findFirstByEmailIgnoreCaseAndOrganizationIdOrderByCreatedAtDesc(
                        Mockito.eq(user.getEmail()), Mockito.any()))
                .thenReturn(Mono.empty());
    }

    /** The form login manager as SecurityConfig builds it. */
    private UserDetailsRepositoryReactiveAuthenticationManager formLoginManager() {
        UserDetailsRepositoryReactiveAuthenticationManager manager =
                new UserDetailsRepositoryReactiveAuthenticationManager(reactiveUserDetailsService);
        manager.setPasswordEncoder(PASSWORD_ENCODER);
        return manager;
    }
}
