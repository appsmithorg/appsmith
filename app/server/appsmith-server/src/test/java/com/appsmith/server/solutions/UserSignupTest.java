package com.appsmith.server.solutions;

import com.appsmith.server.authentication.handlers.AuthenticationSuccessHandler;
import com.appsmith.server.domains.LoginSource;
import com.appsmith.server.domains.Organization;
import com.appsmith.server.domains.OrganizationConfiguration;
import com.appsmith.server.domains.User;
import com.appsmith.server.domains.UserState;
import com.appsmith.server.dtos.UserSignupRequestDTO;
import com.appsmith.server.exceptions.AppsmithError;
import com.appsmith.server.exceptions.AppsmithException;
import com.appsmith.server.helpers.NetworkUtils;
import com.appsmith.server.helpers.UserUtils;
import com.appsmith.server.services.AnalyticsService;
import com.appsmith.server.services.CaptchaService;
import com.appsmith.server.services.ConfigService;
import com.appsmith.server.services.EmailService;
import com.appsmith.server.services.OrganizationService;
import com.appsmith.server.services.UserDataService;
import com.appsmith.server.services.UserService;
import com.appsmith.server.services.ce.UserServiceCE;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mockito;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.mock.web.server.MockWebSession;
import org.springframework.test.context.junit.jupiter.SpringExtension;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.util.concurrent.atomic.AtomicReference;

import static com.appsmith.server.helpers.ValidationUtils.LOGIN_PASSWORD_MAX_LENGTH;
import static com.appsmith.server.helpers.ValidationUtils.LOGIN_PASSWORD_MIN_LENGTH;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

@ExtendWith(SpringExtension.class)
public class UserSignupTest {
    @MockBean
    private UserService userService;

    @MockBean
    private UserDataService userDataService;

    @MockBean
    private CaptchaService captchaService;

    @MockBean
    private AuthenticationSuccessHandler authenticationSuccessHandler;

    @MockBean
    private ConfigService configService;

    @MockBean
    private AnalyticsService analyticsService;

    @MockBean
    private EnvManager envManager;

    @MockBean
    private UserUtils userUtils;

    @MockBean
    private NetworkUtils networkUtils;

    @MockBean
    private EmailService emailService;

    @MockBean
    private OrganizationService organizationService;

    private UserSignup userSignup;

    private static Organization organization;

    private static ServerWebExchange exchange;

    @BeforeEach
    public void setup() {
        userSignup = new UserSignupImpl(
                userService,
                userDataService,
                captchaService,
                authenticationSuccessHandler,
                configService,
                analyticsService,
                envManager,
                userUtils,
                networkUtils,
                emailService,
                organizationService);

        exchange = Mockito.mock(ServerWebExchange.class);
        Mockito.when(exchange.getSession()).thenReturn(Mono.just(new MockWebSession()));

        organization = new Organization();
        OrganizationConfiguration configuration = new OrganizationConfiguration();
        organization.setOrganizationConfiguration(configuration);
        Mockito.when(organizationService.getCurrentUserOrganization()).thenReturn(Mono.just(organization));
    }

    private String createRandomString(int length) {
        return "Z".repeat(Math.max(0, length));
    }

    @Test
    public void signupAndLogin_WhenPasswordTooShort_RaisesException() {
        User user = new User();
        user.setEmail("testemail@test123.com");
        user.setPassword(createRandomString(LOGIN_PASSWORD_MIN_LENGTH - 1));

        Mono<User> userMono = userSignup.signupAndLogin(user, exchange);
        StepVerifier.create(userMono)
                .expectErrorSatisfies(error -> {
                    assertTrue(error instanceof AppsmithException);
                    String expectedErrorMessage = AppsmithError.INVALID_PASSWORD_LENGTH.getMessage(
                            LOGIN_PASSWORD_MIN_LENGTH, LOGIN_PASSWORD_MAX_LENGTH);
                    assertEquals(expectedErrorMessage, error.getMessage());
                })
                .verify();
    }

    @Test
    public void signupAndLogin_WhenPasswordTooLong_RaisesException() {
        User user = new User();
        user.setEmail("testemail@test123.com");
        user.setPassword(createRandomString(LOGIN_PASSWORD_MAX_LENGTH + 1));

        Mono<User> userMono = userSignup.signupAndLogin(user, exchange);
        StepVerifier.create(userMono)
                .expectErrorSatisfies(error -> {
                    assertTrue(error instanceof AppsmithException);

                    String expectedErrorMessage = AppsmithError.INVALID_PASSWORD_LENGTH.getMessage(
                            LOGIN_PASSWORD_MIN_LENGTH, LOGIN_PASSWORD_MAX_LENGTH);
                    assertEquals(expectedErrorMessage, error.getMessage());
                })
                .verify();
    }

    @Test
    public void signupAndLogin_whenStrongPasswordRequirementEnabled_whenPasswordIsWeak_RaisesException() {
        User user = new User();
        user.setEmail("testemail@test123.com");
        user.setPassword(createRandomString(LOGIN_PASSWORD_MAX_LENGTH - 1));

        organization.getOrganizationConfiguration().setIsStrongPasswordPolicyEnabled(true);
        Mockito.when(organizationService.getCurrentUserOrganization()).thenReturn(Mono.just(organization));
        Mono<User> userMono = userSignup.signupAndLogin(user, exchange);
        StepVerifier.create(userMono)
                .expectErrorSatisfies(throwable -> {
                    assertTrue(throwable instanceof AppsmithException);
                    assertEquals(
                            AppsmithError.INSUFFICIENT_PASSWORD_STRENGTH.getMessage(
                                    LOGIN_PASSWORD_MIN_LENGTH, LOGIN_PASSWORD_MAX_LENGTH),
                            throwable.getMessage());
                })
                .verify();

        organization.getOrganizationConfiguration().setIsStrongPasswordPolicyEnabled(false);
    }

    @Test
    public void signupAndLoginSuper_WhenSlotNotClaimed_RaisesUnauthorized() {
        Mockito.when(userService.claimSuperUserCreationSlot()).thenReturn(Mono.just(false));

        UserSignupRequestDTO request = new UserSignupRequestDTO();
        request.setEmail("admin@test.com");
        request.setPassword("ValidP@ssw0rd!");
        request.setName("Admin");
        request.setSource(LoginSource.FORM);
        request.setState(UserState.ACTIVATED);
        request.setIsEnabled(true);
        request.setAllowCollectingAnonymousData(false);

        Mono<User> result = userSignup.signupAndLoginSuper(request, "http://localhost", exchange);

        StepVerifier.create(result)
                .expectErrorSatisfies(error -> {
                    assertTrue(error instanceof AppsmithException);
                    assertEquals(AppsmithError.UNAUTHORIZED_ACCESS.getMessage(), error.getMessage());
                })
                .verify();

        verify(userService, never()).isUsersEmpty();
    }

    @Test
    public void signupAndLoginSuper_WhenSlotClaimedButUsersExist_RaisesUnauthorized() {
        Mockito.when(userService.claimSuperUserCreationSlot()).thenReturn(Mono.just(true));
        Mockito.when(userService.isUsersEmpty()).thenReturn(Mono.just(false));
        Mockito.when(userService.releaseSuperUserCreationSlot()).thenReturn(Mono.empty());

        UserSignupRequestDTO request = new UserSignupRequestDTO();
        request.setEmail("admin@test.com");
        request.setPassword("ValidP@ssw0rd!");
        request.setName("Admin");
        request.setSource(LoginSource.FORM);
        request.setState(UserState.ACTIVATED);
        request.setIsEnabled(true);
        request.setAllowCollectingAnonymousData(false);

        Mono<User> result = userSignup.signupAndLoginSuper(request, "http://localhost", exchange);

        StepVerifier.create(result)
                .expectErrorSatisfies(error -> {
                    assertTrue(error instanceof AppsmithException);
                    assertEquals(AppsmithError.UNAUTHORIZED_ACCESS.getMessage(), error.getMessage());
                })
                .verify();

        verify(userService).isUsersEmpty();
        verify(userService).releaseSuperUserCreationSlot();
    }

    @Test
    void should_markTheSignupAsFirstAccountSetup_when_setupPageCreatesTheFirstAccount() {
        // Given
        AtomicReference<Object> marker = new AtomicReference<>();
        Mockito.when(userService.claimSuperUserCreationSlot()).thenReturn(Mono.just(true));
        Mockito.when(userService.isUsersEmpty()).thenReturn(Mono.just(true));
        Mockito.when(userService.releaseSuperUserCreationSlot()).thenReturn(Mono.empty());
        Mockito.when(userService.createUser(Mockito.any())).thenReturn(Mono.deferContextual(context -> {
            marker.set(context.getOrDefault(UserServiceCE.FIRST_ACCOUNT_SETUP_CONTEXT_KEY, false));
            return Mono.error(new AppsmithException(AppsmithError.INVALID_CREDENTIALS));
        }));
        UserSignupRequestDTO request = new UserSignupRequestDTO();
        request.setEmail("admin@test.com");
        request.setPassword("ValidP@ssw0rd!");
        request.setSource(LoginSource.FORM);

        // When
        Mono<User> result = userSignup.signupAndLoginSuper(request, "http://localhost", exchange);

        // Then
        StepVerifier.create(result)
                .expectErrorSatisfies(error -> assertThat(error)
                        .isInstanceOf(AppsmithException.class)
                        .hasMessage(AppsmithError.INVALID_CREDENTIALS.getMessage()))
                .verify();
        assertThat(marker.get()).isEqualTo(true);
    }

    @Test
    void should_notMarkTheSignupAsFirstAccountSetup_when_signupPageCreatesTheAccount() {
        // Given
        AtomicReference<Object> marker = new AtomicReference<>();
        Mockito.when(userService.createUser(Mockito.any())).thenReturn(Mono.deferContextual(context -> {
            marker.set(context.getOrDefault(UserServiceCE.FIRST_ACCOUNT_SETUP_CONTEXT_KEY, false));
            return Mono.error(new AppsmithException(AppsmithError.INVALID_CREDENTIALS));
        }));
        User user = new User();
        user.setEmail("someone@test.com");
        user.setPassword("ValidP@ssw0rd!");

        // When
        Mono<User> result = userSignup.signupAndLogin(user, exchange);

        // Then
        StepVerifier.create(result)
                .expectErrorSatisfies(error -> assertThat(error)
                        .isInstanceOf(AppsmithException.class)
                        .hasMessage(AppsmithError.INVALID_CREDENTIALS.getMessage()))
                .verify();
        assertThat(marker.get()).isEqualTo(false);
    }
}
