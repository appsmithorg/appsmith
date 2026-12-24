package com.appsmith.server.services.ce;

import com.appsmith.external.constants.AnalyticsEvents;
import com.appsmith.server.configurations.CommonConfig;
import com.appsmith.server.domains.LoginSource;
import com.appsmith.server.domains.SsoIdentityLink;
import com.appsmith.server.domains.User;
import com.appsmith.server.dtos.SsoSignIn;
import com.appsmith.server.exceptions.AppsmithError;
import com.appsmith.server.exceptions.AppsmithException;
import com.appsmith.server.helpers.UserOrganizationHelper;
import com.appsmith.server.helpers.UserUtils;
import com.appsmith.server.helpers.ce.bridge.BridgeUpdate;
import com.appsmith.server.repositories.UserRepository;
import com.appsmith.server.services.AnalyticsService;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.mongodb.core.ReactiveMongoTemplate;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A sign-in that reaches an existing account by a verified email, which links the account and removes its unproven
 * password, when the account is blocked.
 */
@ExtendWith(MockitoExtension.class)
class SsoIdentityLinkServiceCEImplTest {

    private static final String ORG_ID = "org-1";
    private static final String ISSUER = "https://accounts.example.test";
    private static final String EMAIL = "user@example.test";

    @Mock
    private ReactiveMongoTemplate mongoTemplate;

    @Mock
    private UserRepository userRepository;

    @Mock
    private UserOrganizationHelper userOrganizationHelper;

    @Mock
    private UserUtils userUtils;

    @Mock
    private CommonConfig commonConfig;

    @Mock
    private AnalyticsService analyticsService;

    @InjectMocks
    private SsoIdentityLinkServiceCEImpl service;

    @BeforeEach
    void setUp() {
        lenient().when(userOrganizationHelper.getCurrentUserOrganizationId()).thenReturn(Mono.just(ORG_ID));
        lenient().when(commonConfig.getAdminEmails()).thenReturn(Set.of("admin@example.test"));
        lenient().when(userUtils.isSuperUser(any())).thenReturn(Mono.just(false));
        lenient()
                .when(mongoTemplate.findById(anyString(), eq(SsoIdentityLink.class)))
                .thenReturn(Mono.empty());
        lenient()
                .when(mongoTemplate.insert(any(SsoIdentityLink.class)))
                .thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));
        lenient()
                .when(analyticsService.sendObjectEvent(any(), any(User.class), anyMap()))
                .thenAnswer(invocation -> Mono.just(invocation.getArgument(1)));
    }

    @Test
    void should_refuseWithoutLinkingOrRemovingThePassword_when_theAdmitCheckRefusesTheAccount() {
        // Given: a verified email that would link the account and remove its unproven password, and an admit check
        // that refuses the account, as the OAuth2 and OIDC sign-ins refuse a blocked one
        User existing = formAccount();
        AppsmithException refusal = new AppsmithException(AppsmithError.UNAUTHORIZED_ACCESS);

        // When
        Mono<User> result = service.findOrCreateUser(
                verifiedGoogleSignIn(),
                account -> Mono.error(refusal),
                () -> Mono.error(new IllegalStateException("no create")));

        // Then
        StepVerifier.create(result)
                .expectErrorSatisfies(error -> assertThat(error).isSameAs(refusal))
                .verify();
        assertThat(existing.getPassword()).isEqualTo("hash");
        verify(mongoTemplate, never()).insert(any(SsoIdentityLink.class));
        verify(userRepository, never()).updateUnlessBlocked(anyString(), any(BridgeUpdate.class));
        verify(userRepository, never()).save(any(User.class));
        verify(analyticsService, never())
                .sendObjectEvent(eq(AnalyticsEvents.SSO_ACCOUNT_LINKED), any(User.class), anyMap());
    }

    @Test
    void should_refuseWithoutLinkingOrRemovingThePassword_when_theAccountIsBlockedAfterItWasRead() {
        // Given
        User existing = formAccount();
        when(userRepository.updateUnlessBlocked(eq(existing.getId()), any(BridgeUpdate.class)))
                .thenReturn(Mono.just(false));

        // When
        Mono<User> result = signIn(verifiedGoogleSignIn());

        // Then
        StepVerifier.create(result)
                .expectErrorSatisfies(error -> {
                    assertThat(error).isInstanceOf(AppsmithException.class);
                    assertThat(((AppsmithException) error).getError()).isEqualTo(AppsmithError.UNAUTHORIZED_ACCESS);
                    assertThat(error.getMessage()).isEqualTo(AppsmithError.UNAUTHORIZED_ACCESS.getMessage());
                })
                .verify();
        assertThat(existing.getPassword()).isEqualTo("hash");
        assertThat(existing.getSource()).isEqualTo(LoginSource.FORM);
        verify(mongoTemplate, never()).insert(any(SsoIdentityLink.class));
        verify(userRepository, never()).save(any(User.class));
        verify(analyticsService, never())
                .sendObjectEvent(eq(AnalyticsEvents.SSO_ACCOUNT_LINKED), any(User.class), anyMap());
    }

    @Test
    void should_removeThePasswordInOneWriteAndLink_when_theAccountIsNotBlocked() {
        // Given
        User existing = formAccount();
        when(userRepository.updateUnlessBlocked(eq(existing.getId()), any(BridgeUpdate.class)))
                .thenReturn(Mono.just(true));

        // When
        Mono<User> result = signIn(verifiedGoogleSignIn());

        // Then
        StepVerifier.create(result).expectNext(existing).verifyComplete();
        assertThat(existing.getPassword()).isNull();
        assertThat(existing.getSource()).isEqualTo(LoginSource.GOOGLE);
        ArgumentCaptor<BridgeUpdate> update = ArgumentCaptor.forClass(BridgeUpdate.class);
        verify(userRepository).updateUnlessBlocked(eq(existing.getId()), update.capture());
        Document set = (Document) update.getValue().getUpdateObject().get("$set");
        assertThat(set).containsEntry(User.Fields.password, null).containsEntry(User.Fields.source, LoginSource.GOOGLE);
        verify(userRepository, never()).save(any(User.class));
        verify(mongoTemplate).insert(any(SsoIdentityLink.class));
    }

    @Test
    void should_enableAndRemoveThePasswordInOneWrite_when_theAccountIsNotEnabled() {
        // Given
        User existing = formAccount();
        existing.setIsEnabled(false);
        when(userRepository.updateUnlessBlocked(eq(existing.getId()), any(BridgeUpdate.class)))
                .thenReturn(Mono.just(true));

        // When
        Mono<User> result = signIn(verifiedGoogleSignIn());

        // Then
        StepVerifier.create(result).expectNext(existing).verifyComplete();
        assertThat(existing.getIsEnabled()).isTrue();
        ArgumentCaptor<BridgeUpdate> update = ArgumentCaptor.forClass(BridgeUpdate.class);
        verify(userRepository).updateUnlessBlocked(eq(existing.getId()), update.capture());
        Document set = (Document) update.getValue().getUpdateObject().get("$set");
        assertThat(set)
                .containsEntry(User.Fields.password, null)
                .containsEntry(User.Fields.source, LoginSource.GOOGLE)
                .containsEntry(User.Fields.isEnabled, true);
        verify(userRepository, never()).save(any(User.class));
    }

    @Test
    void should_writeToTheAccountAndKeepItsPassword_when_theAccountNeedsNoChange() {
        // Given: an enabled account with a verified email, which keeps its password
        User existing = formAccount();
        existing.setEmailVerified(true);
        when(userRepository.updateUnlessBlocked(eq(existing.getId()), any(BridgeUpdate.class)))
                .thenReturn(Mono.just(true));

        // When
        Mono<User> result = signIn(verifiedGoogleSignIn());

        // Then: the write is made, and sets nothing of its own
        StepVerifier.create(result).expectNext(existing).verifyComplete();
        assertThat(existing.getPassword()).isEqualTo("hash");
        ArgumentCaptor<BridgeUpdate> update = ArgumentCaptor.forClass(BridgeUpdate.class);
        verify(userRepository).updateUnlessBlocked(eq(existing.getId()), update.capture());
        assertThat(update.getValue().getUpdateObject().get("$set")).isNull();
        verify(mongoTemplate).insert(any(SsoIdentityLink.class));
    }

    /** A form account with a password and an email that was never verified, found by its email. */
    private User formAccount() {
        User user = new User();
        user.setId("user-1");
        user.setEmail(EMAIL);
        user.setSource(LoginSource.FORM);
        user.setIsEnabled(true);
        user.setPassword("hash");
        when(userRepository.findByEmailAndOrganizationId(EMAIL, ORG_ID)).thenReturn(Mono.just(user));
        // The account is read again when it is linked.
        lenient().when(userRepository.findById(user.getId())).thenReturn(Mono.just(user));
        return user;
    }

    private Mono<User> signIn(SsoSignIn signIn) {
        return service.findOrCreateUser(signIn, Mono::just, () -> Mono.error(new IllegalStateException("no create")));
    }

    private static SsoSignIn verifiedGoogleSignIn() {
        return new SsoSignIn("google", ISSUER, "subject-1", EMAIL, true);
    }
}
