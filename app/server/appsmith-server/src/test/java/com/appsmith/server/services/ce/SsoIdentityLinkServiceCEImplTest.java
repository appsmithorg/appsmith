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
import com.appsmith.server.services.McpTokenService;
import com.appsmith.server.services.SessionUserService;
import com.mongodb.client.result.UpdateResult;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.mongodb.core.ReactiveMongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.UpdateDefinition;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.time.Instant;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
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

    @Mock
    private SessionUserService sessionUserService;

    @Mock
    private McpTokenService mcpTokenService;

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
        lenient()
                .when(sessionUserService.logoutSessionsOfUser(anyString(), any()))
                .thenReturn(Mono.empty());
        lenient().when(mcpTokenService.revokeAllOfUser(anyString())).thenReturn(Mono.empty());
        lenient()
                .when(mongoTemplate.updateFirst(any(Query.class), any(UpdateDefinition.class), eq(User.class)))
                .thenReturn(Mono.just(UpdateResult.acknowledged(1, 1L, null)));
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

    @Test
    void should_endTheSessionsThenRevokeTheMcpTokensThenClearTheMark_when_thePasswordIsRemoved() {
        // Given
        User existing = formAccount();
        when(userRepository.updateUnlessBlocked(eq(existing.getId()), any(BridgeUpdate.class)))
                .thenReturn(Mono.just(true));

        // When
        Mono<User> result = signIn(verifiedGoogleSignIn());

        // Then: the removal marks the access reset as pending in its own write, and the reset runs after the link
        StepVerifier.create(result).expectNext(existing).verifyComplete();
        ArgumentCaptor<BridgeUpdate> update = ArgumentCaptor.forClass(BridgeUpdate.class);
        verify(userRepository).updateUnlessBlocked(eq(existing.getId()), update.capture());
        Document set = (Document) update.getValue().getUpdateObject().get("$set");
        Instant pendingSince = (Instant) set.get(User.Fields.accessResetPendingSince);
        assertThat(pendingSince).isNotNull();
        // The same write raises the generation of the account's MCP tokens.
        assertThat((Document) update.getValue().getUpdateObject().get("$inc"))
                .containsEntry(User.Fields.mcpTokenGeneration, 1L);
        assertThat(existing.getMcpTokenGeneration()).isEqualTo(1);
        InOrder order = inOrder(mongoTemplate, sessionUserService, mcpTokenService);
        order.verify(mongoTemplate).insert(any(SsoIdentityLink.class));
        order.verify(sessionUserService).logoutSessionsOfUser(existing.getId(), null);
        order.verify(mcpTokenService).revokeAllOfUser(existing.getId());
        ArgumentCaptor<Query> cleared = ArgumentCaptor.forClass(Query.class);
        order.verify(mongoTemplate).updateFirst(cleared.capture(), any(UpdateDefinition.class), eq(User.class));
        // Only the mark this reset ran for is cleared.
        assertThat(cleared.getValue().getQueryObject())
                .containsEntry(User.Fields.id, existing.getId())
                .containsEntry(User.Fields.accessResetPendingSince, pendingSince);
        assertThat(existing.getAccessResetPendingSince()).isNull();
    }

    @Test
    void should_endNoSessionAndRevokeNoMcpToken_when_theAccountKeepsItsPassword() {
        // Given: an account with a verified email, which keeps its password
        User existing = formAccount();
        existing.setEmailVerified(true);
        when(userRepository.updateUnlessBlocked(eq(existing.getId()), any(BridgeUpdate.class)))
                .thenReturn(Mono.just(true));

        // When
        Mono<User> result = signIn(verifiedGoogleSignIn());

        // Then
        StepVerifier.create(result).expectNext(existing).verifyComplete();
        ArgumentCaptor<BridgeUpdate> update = ArgumentCaptor.forClass(BridgeUpdate.class);
        verify(userRepository).updateUnlessBlocked(eq(existing.getId()), update.capture());
        assertThat(update.getValue().getUpdateObject().get("$inc")).isNull();
        assertThat(existing.getMcpTokenGeneration()).isNull();
        verify(sessionUserService, never()).logoutSessionsOfUser(anyString(), any());
        verify(mcpTokenService, never()).revokeAllOfUser(anyString());
        verify(mongoTemplate, never()).updateFirst(any(Query.class), any(UpdateDefinition.class), eq(User.class));
    }

    @Test
    void should_endNoSessionAndRevokeNoMcpToken_when_theAccountIsBlockedAndThePasswordIsNotRemoved() {
        // Given
        User existing = formAccount();
        when(userRepository.updateUnlessBlocked(eq(existing.getId()), any(BridgeUpdate.class)))
                .thenReturn(Mono.just(false));

        // When
        Mono<User> result = signIn(verifiedGoogleSignIn());

        // Then
        StepVerifier.create(result)
                .expectErrorSatisfies(error -> assertThat(error)
                        .isInstanceOfSatisfying(AppsmithException.class, refused -> assertThat(refused.getError())
                                .isEqualTo(AppsmithError.UNAUTHORIZED_ACCESS))
                        .hasMessage(AppsmithError.UNAUTHORIZED_ACCESS.getMessage()))
                .verify();
        verify(sessionUserService, never()).logoutSessionsOfUser(anyString(), any());
        verify(mcpTokenService, never()).revokeAllOfUser(anyString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"sessions", "tokens", "mark"})
    void should_failTheSignInAndKeepTheMark_when_aStepOfTheAccessResetFails(String failingStep) {
        // Given
        User existing = formAccount();
        when(userRepository.updateUnlessBlocked(eq(existing.getId()), any(BridgeUpdate.class)))
                .thenReturn(Mono.just(true));
        Mono<Void> failure = Mono.error(new IllegalStateException("store is down"));
        switch (failingStep) {
            case "sessions" ->
                when(sessionUserService.logoutSessionsOfUser(existing.getId(), null))
                        .thenReturn(failure);
            case "tokens" ->
                when(mcpTokenService.revokeAllOfUser(existing.getId())).thenReturn(failure);
            default ->
                when(mongoTemplate.updateFirst(any(Query.class), any(UpdateDefinition.class), eq(User.class)))
                        .thenReturn(Mono.error(new IllegalStateException("store is down")));
        }

        // When
        Mono<User> result = signIn(verifiedGoogleSignIn());

        // Then
        StepVerifier.create(result)
                .expectErrorSatisfies(
                        error -> assertThat(error).isInstanceOfSatisfying(AppsmithException.class, failed -> {
                            assertThat(failed.getError()).isEqualTo(AppsmithError.INTERNAL_SERVER_ERROR);
                            assertThat(failed.getMessage()).isEqualTo(AppsmithError.INTERNAL_SERVER_ERROR.getMessage());
                        }))
                .verify();
        assertThat(existing.getAccessResetPendingSince()).isNotNull();
    }

    @Test
    void should_runThePendingAccessReset_when_aLinkedAccountSignsInAgain() {
        // Given: a linked account whose access reset an earlier sign-in left pending
        User linked = formAccount();
        linked.setPassword(null);
        Instant pendingSince = Instant.parse("2026-12-25T00:00:00Z");
        linked.setAccessResetPendingSince(pendingSince);
        SsoIdentityLink link = new SsoIdentityLink();
        link.setId("link-1");
        link.setUserId(linked.getId());
        when(mongoTemplate.findById(anyString(), eq(SsoIdentityLink.class))).thenReturn(Mono.just(link));

        // When
        Mono<User> result = signIn(verifiedGoogleSignIn());

        // Then: the reset runs, and the sign-in writes nothing else to the account
        StepVerifier.create(result).expectNext(linked).verifyComplete();
        verify(sessionUserService).logoutSessionsOfUser(linked.getId(), null);
        verify(mcpTokenService).revokeAllOfUser(linked.getId());
        assertThat(linked.getAccessResetPendingSince()).isNull();
        verify(userRepository, never()).updateUnlessBlocked(anyString(), any(BridgeUpdate.class));
        verify(mongoTemplate, never()).insert(any(SsoIdentityLink.class));
    }

    /** A form account with a password and an email that was never verified, found by its email. */
    private User formAccount() {
        User user = new User();
        user.setId("user-1");
        user.setEmail(EMAIL);
        user.setSource(LoginSource.FORM);
        user.setIsEnabled(true);
        user.setPassword("hash");
        lenient()
                .when(userRepository.findByEmailAndOrganizationId(EMAIL, ORG_ID))
                .thenReturn(Mono.just(user));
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
