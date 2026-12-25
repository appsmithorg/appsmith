package com.appsmith.server.services;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.appsmith.external.constants.AnalyticsEvents;
import com.appsmith.server.domains.McpConfig;
import com.appsmith.server.domains.McpKey;
import com.appsmith.server.domains.McpToken;
import com.appsmith.server.domains.Organization;
import com.appsmith.server.domains.OrganizationConfiguration;
import com.appsmith.server.domains.User;
import com.appsmith.server.dtos.McpTokenResponseDTO;
import com.appsmith.server.enums.McpKeyStatus;
import com.appsmith.server.enums.McpTokenStatus;
import com.appsmith.server.exceptions.AppsmithError;
import com.appsmith.server.exceptions.AppsmithException;
import com.appsmith.server.helpers.McpTokenCache;
import com.appsmith.server.helpers.McpTokenUtils;
import com.appsmith.server.helpers.McpUserKeyCodec;
import com.appsmith.server.repositories.McpKeyRepository;
import com.appsmith.server.repositories.McpTokenRepository;
import com.appsmith.server.repositories.UserRepository;
import com.appsmith.server.services.ce.McpTokenServiceCEImpl;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.slf4j.LoggerFactory;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.transaction.reactive.TransactionalOperator;
import org.springframework.web.filter.reactive.ServerWebExchangeContextFilter;
import org.springframework.web.server.WebSession;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Unit tests for {@link McpTokenServiceImpl}. Create and rotate wrap Mongo writes in
 * {@link TransactionalOperator}; cache put/evict stay outside that transaction.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class McpTokenServiceImplTest {

    @Mock
    OrganizationService organizationService;

    @Mock
    private McpKeyRepository mcpKeyRepository;

    @Mock
    private McpTokenRepository mcpTokenRepository;

    @Mock
    private UserRepository userRepository;

    @Mock
    private AnalyticsService analyticsService;

    @Mock
    private McpTokenCache mcpTokenCache;

    @Mock
    private TransactionalOperator transactionalOperator;

    @Mock
    private SessionUserService sessionUserService;

    @Captor
    private ArgumentCaptor<McpKey> mcpKeyCaptor;

    @Captor
    private ArgumentCaptor<McpToken> mcpTokenCaptor;

    @Captor
    private ArgumentCaptor<Map<String, Object>> analyticsPropsCaptor;

    private McpTokenServiceImpl service;
    private User user;
    private McpKey persistedKey;
    private McpToken persistedToken;
    private Logger serviceLogger;
    private ListAppender<ILoggingEvent> logAppender;

    private static final Organization organization = new Organization();
    private static final OrganizationConfiguration organizationConfiguration = new OrganizationConfiguration();
    private static final McpConfig mcpConfig = new McpConfig();

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        mcpConfig.setEnabled(true);
        organizationConfiguration.setMcpConfig(mcpConfig);
        organization.setOrganizationConfiguration(organizationConfiguration);

        when(organizationService.getCurrentUserOrganization()).thenReturn(Mono.just(organization));
        when(transactionalOperator.transactional(any(Mono.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(mcpTokenCache.put(anyString(), any())).thenReturn(Mono.empty());
        when(mcpTokenCache.evict(anyString())).thenReturn(Mono.empty());
        when(mcpTokenCache.get(anyString())).thenReturn(Mono.empty());
        when(analyticsService.sendEvent(anyString(), anyString(), anyMap())).thenReturn(Mono.empty());

        service = new McpTokenServiceImpl(
                organizationService,
                userRepository,
                analyticsService,
                mcpKeyRepository,
                mcpTokenRepository,
                mcpTokenCache,
                transactionalOperator,
                sessionUserService);

        user = new User();
        user.setId("user-id");
        user.setEmail("actor@example.com");
        user.setOrganizationId("orgId");
        user.setIsEnabled(true);
        // A token is issued for the account as it is stored when it is issued.
        when(userRepository.findById(user.getId())).thenReturn(Mono.just(user));
    }

    // Detaches the log capture that captureServiceLogs attached, so it never leaks into another test.
    @AfterEach
    void tearDownLogCapture() {
        if (serviceLogger != null && logAppender != null) {
            serviceLogger.detachAppender(logAppender);
        }
    }

    @Test
    void should_returnPresentedKeyAndStoreOnlyHash_whenCreateSucceeds() {
        stubCreatePersistence();

        StepVerifier.create(service.create(user, "Claude Desktop", 90))
                .assertNext(response -> {
                    assertThat(response.id()).isEqualTo(persistedKey.getId());
                    assertThat(response.token()).startsWith("mcp_" + response.id() + "_");
                    assertThat(response.name()).isEqualTo("Claude Desktop");
                    assertThat(response.status()).isEqualTo(McpKeyStatus.ACTIVE);
                })
                .verifyComplete();

        verify(mcpTokenRepository).save(mcpTokenCaptor.capture());
        McpToken stored = mcpTokenCaptor.getValue();
        assertThat(stored.getTokenHash()).doesNotStartWith("mcp_");
        assertThat(stored.getStatus()).isEqualTo(McpTokenStatus.ACTIVE);
        assertThat(stored.getMcpKeyId()).isEqualTo(persistedKey.getId());
    }

    @Test
    void should_runCreateInsideMongoTransaction_whenCreateSucceeds() {
        stubCreatePersistence();

        service.create(user, null, 30).block();

        verify(transactionalOperator).transactional(any(Mono.class));
        verify(mcpTokenCache).put(eq(persistedKey.getId()), any(McpTokenCache.Entry.class));
    }

    @Test
    void should_storeSha256HashNotBcrypt_whenCreateSucceeds() {
        McpTokenResponseDTO generated = createToken("Claude Desktop", 30);

        assertThat(persistedToken.getTokenHash()).doesNotStartWith("$2");
        assertThat(persistedToken.getTokenHash()).isEqualTo(McpTokenUtils.hash(generated.token()));
    }

    @Test
    void should_setExpiryFromKeySpanDays_whenCreateSucceeds() {
        createToken("Claude Desktop", 90);

        assertThat(persistedToken.getExpiresAt())
                .isAfter(Instant.now().plus(Duration.ofDays(89)))
                .isBefore(Instant.now().plus(Duration.ofDays(91)));
        assertThat(persistedKey.getKeySpanDays()).isEqualTo(90);
    }

    @Test
    void should_defaultKeySpanDaysTo30_whenKeySpanDaysIsNull() {
        createToken("Claude Desktop", null);

        assertThat(persistedKey.getKeySpanDays()).isEqualTo(30);
        assertThat(persistedToken.getExpiresAt())
                .isAfter(Instant.now().plus(Duration.ofDays(29)))
                .isBefore(Instant.now().plus(Duration.ofDays(31)));
    }

    @Test
    void should_rejectCreate_whenKeySpanDaysIsNotAllowed() {
        StepVerifier.create(service.create(user, "Claude Desktop", 7))
                .expectErrorSatisfies(error ->
                        assertThat(error).isInstanceOf(AppsmithException.class).hasMessageContaining("keySpanDays"))
                .verify();

        verify(transactionalOperator, never()).transactional(any(Mono.class));
        verify(mcpKeyRepository, never()).save(any());
    }

    @Test
    void should_rejectCreate_whenUserAlreadyHasMaxActiveKeys() {
        Long maxPossibleKeysPerUser = Long.valueOf(service.getMaxActiveKeysPerUser());
        when(mcpKeyRepository.countByUserIdAndRevokedAtIsNull(user.getId()))
                .thenReturn(Mono.just(maxPossibleKeysPerUser));

        StepVerifier.create(service.create(user, "Claude Desktop", 30))
                .expectErrorSatisfies(error -> assertThat(error)
                        .isInstanceOf(AppsmithException.class)
                        .hasMessageContaining("maximum of " + maxPossibleKeysPerUser))
                .verify();
    }

    @Test
    void should_storeAndReturnProvidedName_whenNameIsPresent() {
        assertThat(createToken("Claude Desktop", 30).name()).isEqualTo("Claude Desktop");
        assertThat(persistedKey.getName()).isEqualTo("Claude Desktop");
    }

    @Test
    void should_trimProvidedName_whenNameHasWhitespace() {
        createToken("  CI pipeline  ", 30);
        assertThat(persistedKey.getName()).isEqualTo("CI pipeline");
    }

    @Test
    void should_defaultNameToTokenCreatedDate_whenNameIsBlank() {
        assertThat(createToken(null, 30).name()).startsWith("Token created ");
        assertThat(createToken("   ", 30).name()).startsWith("Token created ");
    }

    @Test
    void should_acceptName_whenLengthIsFifty() {
        String maxName = "x".repeat(50);
        assertThat(createToken(maxName, 30).name()).isEqualTo(maxName);
    }

    @Test
    void should_rejectCreate_whenNameExceedsFiftyCharacters() {
        StepVerifier.create(service.create(user, "x".repeat(51), 30))
                .expectErrorSatisfies(error ->
                        assertThat(error).isInstanceOf(AppsmithException.class).hasMessageContaining("at most"))
                .verify();

        verify(transactionalOperator, never()).transactional(any(Mono.class));
    }

    @Test
    void should_stripControlCharsThenDefaultName_whenNameIsOnlyInvisible() {
        assertThat(createToken("Claude\nDesktop", 30).name()).isEqualTo("ClaudeDesktop");
        assertThat(createToken("\u200B\u200B", 30).name()).startsWith("Token created ");
    }

    @Test
    void should_emitCreateAnalyticsWithoutSecret_whenCreateSucceeds() {
        McpTokenResponseDTO response = createToken("Claude Desktop", 90);

        verify(analyticsService)
                .sendEvent(
                        eq(AnalyticsEvents.CREATE_MCP_TOKEN.getEventName()),
                        eq(user.getUsername()),
                        analyticsPropsCaptor.capture());

        Map<String, Object> props = analyticsPropsCaptor.getValue();
        assertThat(props).containsOnlyKeys("mcpKeyId", "userId", "keySpanDays");
        assertThat(props).containsEntry("mcpKeyId", response.id());
        assertThat(props).containsEntry("userId", user.getId());
        assertThat(props).containsEntry("keySpanDays", 90);
        assertThat(props.values()).doesNotContain(response.token());
        assertThat(props.values().stream().map(String::valueOf)).noneMatch(value -> value.startsWith("mcp_"));
    }

    @Test
    void should_returnLiveKeysWithoutSecrets_whenListSucceeds() {
        McpKey key = liveKey("key-1", "Claude Desktop");
        McpToken token = activeToken(key);
        when(mcpKeyRepository.findAllByUserId(user.getId())).thenReturn(Flux.just(key));
        when(mcpTokenRepository.findByMcpKeyIdInAndStatusIn(
                        any(), eq(List.of(McpTokenStatus.ACTIVE, McpTokenStatus.REVOKED))))
                .thenReturn(Flux.just(token));

        StepVerifier.create(service.list(user))
                .assertNext(dto -> {
                    assertThat(dto.id()).isEqualTo("key-1");
                    assertThat(dto.name()).isEqualTo("Claude Desktop");
                    assertThat(dto.token()).isNull();
                    assertThat(dto.expiresAt()).isEqualTo(token.getExpiresAt());
                    assertThat(dto.status()).isEqualTo(McpKeyStatus.ACTIVE);
                })
                .verifyComplete();
    }

    @Test
    void should_returnExpiredStatus_whenListedKeyHasPastExpiresAt() {
        McpKey key = liveKey("key-1", "Claude Desktop");
        McpToken token = activeToken(key);
        token.setExpiresAt(Instant.now().minusSeconds(60));
        when(mcpKeyRepository.findAllByUserId(user.getId())).thenReturn(Flux.just(key));
        when(mcpTokenRepository.findByMcpKeyIdInAndStatusIn(
                        any(), eq(List.of(McpTokenStatus.ACTIVE, McpTokenStatus.REVOKED))))
                .thenReturn(Flux.just(token));

        StepVerifier.create(service.list(user))
                .assertNext(dto -> assertThat(dto.status()).isEqualTo(McpKeyStatus.EXPIRED))
                .verifyComplete();
    }

    @Test
    void should_returnRevokedStatus_whenKeyHasRevokedAtEvenIfAlsoExpired() {
        McpKey key = liveKey("key-1", "Claude Desktop");
        key.setRevokedAt(Instant.now());
        McpToken token = activeToken(key);
        token.setExpiresAt(Instant.now().minusSeconds(60));
        when(mcpKeyRepository.findAllByUserId(user.getId())).thenReturn(Flux.just(key));
        when(mcpTokenRepository.findByMcpKeyIdInAndStatusIn(
                        any(), eq(List.of(McpTokenStatus.ACTIVE, McpTokenStatus.REVOKED))))
                .thenReturn(Flux.just(token));

        StepVerifier.create(service.list(user))
                .assertNext(dto -> assertThat(dto.status()).isEqualTo(McpKeyStatus.REVOKED))
                .verifyComplete();
    }

    @Test
    void should_completeEmpty_whenUserHasNoLiveKeys() {
        when(mcpKeyRepository.findAllByUserId(user.getId())).thenReturn(Flux.empty());

        StepVerifier.create(service.list(user)).verifyComplete();
        verify(mcpTokenRepository, never()).findByMcpKeyIdInAndStatusIn(any(), anyList());
    }

    @Test
    void should_rejectRotate_whenKeyIdIsBlank() {
        StepVerifier.create(service.rotate(user, "  "))
                .expectError(AppsmithException.class)
                .verify();

        verify(transactionalOperator, never()).transactional(any(Mono.class));
        verify(mcpTokenCache, never()).evict(anyString());
    }

    @Test
    void should_errorNotFound_whenRotatingMissingOrRevokedKey() {
        when(mcpKeyRepository.findByIdAndUserIdAndRevokedAtIsNull("missing", user.getId()))
                .thenReturn(Mono.empty());

        StepVerifier.create(service.rotate(user, "missing"))
                .expectErrorSatisfies(error ->
                        assertThat(error).isInstanceOf(AppsmithException.class).hasMessageContaining("MCP key"))
                .verify();

        verify(transactionalOperator, never()).transactional(any(Mono.class));
    }

    @Test
    void should_evictCacheThenOpenTransactionThenPutCache_whenRotateSucceeds() {
        McpKey key = liveKey(new ObjectId().toString(), "CI pipeline");
        stubRotatePersistence(key);

        McpTokenResponseDTO rotated = service.rotate(user, key.getId()).block();

        assertThat(rotated).isNotNull();
        assertThat(rotated.id()).isEqualTo(key.getId());
        assertThat(rotated.name()).isEqualTo("CI pipeline");
        assertThat(rotated.token()).startsWith("mcp_" + key.getId() + "_");
        assertThat(rotated.status()).isEqualTo(McpKeyStatus.ACTIVE);

        InOrder inOrder = inOrder(mcpTokenCache, transactionalOperator);
        inOrder.verify(mcpTokenCache).evict(key.getId());
        inOrder.verify(transactionalOperator).transactional(any(Mono.class));
        inOrder.verify(mcpTokenCache).put(eq(key.getId()), any(McpTokenCache.Entry.class));

        verify(mcpTokenRepository)
                .updateByMcpKeyIdAndStatus(eq(key.getId()), eq(McpTokenStatus.ACTIVE), any(Update.class));
        verify(mcpTokenRepository).save(mcpTokenCaptor.capture());
        assertThat(mcpTokenCaptor.getValue().getStatus()).isEqualTo(McpTokenStatus.ACTIVE);
    }

    @Test
    void should_rejectOldSecretAndAcceptNewSecret_whenAuthenticateAfterRotate() {
        McpTokenResponseDTO original = createToken("CI pipeline", 30);
        String originalSecret = original.token();
        stubRotatePersistence(persistedKey);

        McpTokenResponseDTO rotated = service.rotate(user, persistedKey.getId()).block();
        when(mcpTokenRepository.findByMcpKeyIdAndStatus(persistedKey.getId(), McpTokenStatus.ACTIVE))
                .thenReturn(Flux.just(persistedToken));
        when(userRepository.findById(user.getId())).thenReturn(Mono.just(user));

        StepVerifier.create(service.authenticate(originalSecret)).verifyComplete();
        StepVerifier.create(service.authenticate(rotated.token()))
                .expectNext(user)
                .verifyComplete();
    }

    @Test
    void should_rejectRevoke_whenKeyIdIsBlank() {
        StepVerifier.create(service.revoke(user, ""))
                .expectError(AppsmithException.class)
                .verify();
        verify(transactionalOperator, never()).transactional(any(Mono.class));
    }

    @Test
    void should_returnFalse_whenRevokingMissingOrForeignKey() {
        when(mcpKeyRepository.findByIdAndUserIdAndRevokedAtIsNull("missing", user.getId()))
                .thenReturn(Mono.empty());

        StepVerifier.create(service.revoke(user, "missing")).expectNext(false).verifyComplete();
        verify(transactionalOperator, never()).transactional(any(Mono.class));
        verify(mcpTokenCache, never()).evict(anyString());
    }

    @Test
    void should_setKeyRevokedAtAndTokenRevoked_whenRevokeSucceeds() {
        McpKey key = liveKey("key-1", "Claude Desktop");
        McpToken token = activeToken(key);
        when(mcpKeyRepository.findByIdAndUserIdAndRevokedAtIsNull("key-1", user.getId()))
                .thenReturn(Mono.just(key));
        when(mcpKeyRepository.save(any(McpKey.class))).thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));
        when(mcpTokenRepository.findFirstByMcpKeyIdAndStatusOrderByCreatedAtDesc("key-1", McpTokenStatus.ACTIVE))
                .thenReturn(Mono.just(token));
        when(mcpTokenRepository.save(any(McpToken.class)))
                .thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));

        StepVerifier.create(service.revoke(user, "key-1")).expectNext(true).verifyComplete();

        verify(mcpKeyRepository).save(mcpKeyCaptor.capture());
        assertThat(mcpKeyCaptor.getValue().getRevokedAt()).isNotNull();
        verify(mcpTokenRepository).save(mcpTokenCaptor.capture());
        assertThat(mcpTokenCaptor.getValue().getStatus()).isEqualTo(McpTokenStatus.REVOKED);
        assertThat(mcpTokenCaptor.getValue().getActedAt()).isNotNull();
        verify(mcpTokenCache).evict("key-1");
        verify(transactionalOperator, never()).transactional(any(Mono.class));
    }

    @Test
    void should_completeEmpty_whenUserKeyIsBlankOrMalformed() {
        StepVerifier.create(service.authenticate(null)).verifyComplete();
        StepVerifier.create(service.authenticate("")).verifyComplete();
        StepVerifier.create(service.authenticate("not-an-mcp-key")).verifyComplete();
        verify(mcpTokenRepository, never()).findByMcpKeyIdAndStatus(anyString(), any());
    }

    @Test
    void should_returnOwner_whenCacheHashMatchesAndUserIsEnabled() {
        McpTokenResponseDTO generated = createToken("Claude Desktop", 30);
        when(mcpTokenCache.get(generated.id()))
                .thenReturn(Mono.just(new McpTokenCache.Entry(
                        user.getId(), persistedToken.getTokenHash(), persistedToken.getExpiresAt(), null)));
        when(userRepository.findById(user.getId())).thenReturn(Mono.just(user));

        StepVerifier.create(service.authenticate(generated.token()))
                .expectNext(user)
                .verifyComplete();

        verify(mcpTokenRepository, never()).findByMcpKeyIdAndStatus(anyString(), any());
    }

    @Test
    void should_throwError_whenMCPDisabledCacheHashMatchesAndUserIsEnabled() {
        McpTokenResponseDTO generated = createToken("Claude Desktop", 30);
        when(mcpTokenCache.get(generated.id()))
                .thenReturn(Mono.just(new McpTokenCache.Entry(
                        user.getId(), persistedToken.getTokenHash(), persistedToken.getExpiresAt(), null)));
        when(userRepository.findById(user.getId())).thenReturn(Mono.just(user));
        mcpConfig.setEnabled(false);
        when(organizationService.getCurrentUserOrganization()).thenReturn(Mono.just(organization));

        StepVerifier.create(service.authenticate(generated.token())).expectErrorSatisfies(error -> {
            assertThat(error).isInstanceOf(AppsmithException.class);
            assertThat(((AppsmithException) error).getError().getAppErrorCode())
                    .isEqualTo(AppsmithError.INTERNAL_SERVER_ERROR.getAppErrorCode());
        });

        verify(mcpTokenRepository, never()).findByMcpKeyIdAndStatus(anyString(), any());
    }

    @Test
    void should_throwError_whenMCPDisabledAndStoreHashMatches() {
        McpTokenResponseDTO generated = createToken("Claude Desktop", 30);
        when(mcpTokenCache.get(generated.id())).thenReturn(Mono.empty());
        when(mcpTokenRepository.findByMcpKeyIdAndStatus(generated.id(), McpTokenStatus.ACTIVE))
                .thenReturn(Flux.just(persistedToken));
        when(userRepository.findById(user.getId())).thenReturn(Mono.just(user));
        mcpConfig.setEnabled(false);
        when(organizationService.getCurrentUserOrganization()).thenReturn(Mono.just(organization));

        StepVerifier.create(service.authenticate(generated.token())).expectErrorSatisfies(error -> {
            assertThat(error).isInstanceOf(AppsmithException.class);
            assertThat(((AppsmithException) error).getError().getAppErrorCode())
                    .isEqualTo(AppsmithError.INTERNAL_SERVER_ERROR.getAppErrorCode());
        });
    }

    @Test
    void should_returnOwnerWithoutStoreRead_whenAuthenticateCachedHashMatches() {
        McpTokenResponseDTO generated = createToken("Claude Desktop", 30);
        when(mcpTokenCache.get(generated.id()))
                .thenReturn(Mono.just(new McpTokenCache.Entry(
                        user.getId(), persistedToken.getTokenHash(), persistedToken.getExpiresAt(), null)));
        when(userRepository.findById(user.getId())).thenReturn(Mono.just(user));

        StepVerifier.create(service.authenticateCached(generated.token()))
                .expectNext(user)
                .verifyComplete();

        verify(mcpTokenRepository, never()).findByMcpKeyIdAndStatus(anyString(), any());
    }

    // authenticateCached never reads the store, so a cache miss, a wrong secret, an expired entry or a disabled user
    // completes empty and leaves the decision to the charged path.
    @Test
    void should_completeEmptyWithoutStoreRead_whenAuthenticateCachedCannotAccept() {
        McpTokenResponseDTO generated = createToken("Claude Desktop", 30);
        McpTokenCache.Entry live = new McpTokenCache.Entry(
                user.getId(), persistedToken.getTokenHash(), persistedToken.getExpiresAt(), null);
        McpTokenCache.Entry expired = new McpTokenCache.Entry(
                user.getId(), persistedToken.getTokenHash(), Instant.now().minusSeconds(60), null);

        // Cache miss.
        when(mcpTokenCache.get(generated.id())).thenReturn(Mono.empty());
        StepVerifier.create(service.authenticateCached(generated.token())).verifyComplete();

        // Wrong secret for a live entry.
        when(mcpTokenCache.get(generated.id())).thenReturn(Mono.just(live));
        StepVerifier.create(service.authenticateCached("mcp_" + generated.id() + "_wrong-secret"))
                .verifyComplete();

        // Expired entry.
        when(mcpTokenCache.get(generated.id())).thenReturn(Mono.just(expired));
        StepVerifier.create(service.authenticateCached(generated.token())).verifyComplete();

        // Disabled user.
        user.setIsEnabled(false);
        when(mcpTokenCache.get(generated.id())).thenReturn(Mono.just(live));
        when(userRepository.findById(user.getId())).thenReturn(Mono.just(user));
        StepVerifier.create(service.authenticateCached(generated.token())).verifyComplete();

        // Blank or malformed keys.
        StepVerifier.create(service.authenticateCached(null)).verifyComplete();
        StepVerifier.create(service.authenticateCached("not-an-mcp-key")).verifyComplete();

        verify(mcpTokenRepository, never()).findByMcpKeyIdAndStatus(anyString(), any());
    }

    // The fast path trusts the cache alone, so revoke must remove the entry it reads. This backs the cache with a map
    // so the same put, get and evict calls the service makes decide the outcome.
    @Test
    void should_refuseFastPath_whenTokenIsRevoked() {
        Map<String, McpTokenCache.Entry> cache = new HashMap<>();
        when(mcpTokenCache.put(anyString(), any())).thenAnswer(invocation -> {
            cache.put(invocation.getArgument(0), invocation.getArgument(1));
            return Mono.empty();
        });
        when(mcpTokenCache.get(anyString()))
                .thenAnswer(invocation -> Mono.justOrEmpty(cache.get(invocation.<String>getArgument(0))));
        when(mcpTokenCache.evict(anyString())).thenAnswer(invocation -> {
            cache.remove(invocation.<String>getArgument(0));
            return Mono.empty();
        });
        when(userRepository.findById(user.getId())).thenReturn(Mono.just(user));
        McpTokenResponseDTO generated = createToken("Claude Desktop", 30);

        StepVerifier.create(service.authenticateCached(generated.token()))
                .expectNext(user)
                .verifyComplete();

        when(mcpKeyRepository.findByIdAndUserIdAndRevokedAtIsNull(generated.id(), user.getId()))
                .thenReturn(Mono.just(persistedKey));
        when(mcpTokenRepository.findFirstByMcpKeyIdAndStatusOrderByCreatedAtDesc(generated.id(), McpTokenStatus.ACTIVE))
                .thenReturn(Mono.just(persistedToken));
        StepVerifier.create(service.revoke(user, generated.id()))
                .expectNext(true)
                .verifyComplete();

        StepVerifier.create(service.authenticateCached(generated.token())).verifyComplete();
        assertThat(cache).doesNotContainKey(generated.id());
    }

    @Test
    void should_fallBackToStoreAndRefillCache_whenCacheMisses() {
        McpTokenResponseDTO generated = createToken("Claude Desktop", 30);
        when(mcpTokenCache.get(generated.id())).thenReturn(Mono.empty());
        when(mcpTokenRepository.findByMcpKeyIdAndStatus(generated.id(), McpTokenStatus.ACTIVE))
                .thenReturn(Flux.just(persistedToken));
        when(userRepository.findById(user.getId())).thenReturn(Mono.just(user));

        StepVerifier.create(service.authenticate(generated.token()))
                .expectNext(user)
                .verifyComplete();

        verify(mcpTokenCache, times(2)).put(eq(generated.id()), any(McpTokenCache.Entry.class));
    }

    @Test
    void should_completeEmpty_whenSecretDoesNotMatchHash() {
        McpTokenResponseDTO generated = createToken("Claude Desktop", 30);
        when(mcpTokenRepository.findByMcpKeyIdAndStatus(generated.id(), McpTokenStatus.ACTIVE))
                .thenReturn(Flux.just(persistedToken));

        StepVerifier.create(service.authenticate("mcp_" + generated.id() + "_wrong-secret"))
                .verifyComplete();
        verify(userRepository, never()).findById(anyString());
    }

    @Test
    void should_completeEmpty_whenTokenIsExpired() {
        McpTokenResponseDTO generated = createToken("Claude Desktop", 30);
        persistedToken.setExpiresAt(Instant.now().minusSeconds(60));
        when(mcpTokenRepository.findByMcpKeyIdAndStatus(generated.id(), McpTokenStatus.ACTIVE))
                .thenReturn(Flux.just(persistedToken));

        StepVerifier.create(service.authenticate(generated.token())).verifyComplete();
        verify(userRepository, never()).findById(anyString());
    }

    @Test
    void should_completeEmpty_whenUserIsDisabled() {
        McpTokenResponseDTO generated = createToken("Claude Desktop", 30);
        user.setIsEnabled(false);
        when(mcpTokenRepository.findByMcpKeyIdAndStatus(generated.id(), McpTokenStatus.ACTIVE))
                .thenReturn(Flux.just(persistedToken));
        when(userRepository.findById(user.getId())).thenReturn(Mono.just(user));

        StepVerifier.create(service.authenticate(generated.token())).verifyComplete();
    }

    @Test
    void should_completeEmpty_when_tokenOwnerIsBlocked() {
        // Given
        McpTokenResponseDTO generated = createToken("Claude Desktop", 30);
        user.setIsBlocked(true);
        when(mcpTokenRepository.findByMcpKeyIdAndStatus(generated.id(), McpTokenStatus.ACTIVE))
                .thenReturn(Flux.just(persistedToken));
        when(userRepository.findById(user.getId())).thenReturn(Mono.just(user));

        // When
        Mono<User> result = service.authenticate(generated.token());

        // Then
        StepVerifier.create(result).verifyComplete();
    }

    @Test
    void should_refuseFastPath_when_tokenOwnerIsBlocked() {
        // Given
        McpTokenResponseDTO generated = createToken("Claude Desktop", 30);
        user.setIsBlocked(true);
        when(mcpTokenCache.get(generated.id()))
                .thenReturn(Mono.just(new McpTokenCache.Entry(
                        user.getId(), persistedToken.getTokenHash(), persistedToken.getExpiresAt(), null)));
        when(userRepository.findById(user.getId())).thenReturn(Mono.just(user));

        // When
        Mono<User> result = service.authenticateCached(generated.token());

        // Then
        StepVerifier.create(result).verifyComplete();
    }

    @Test
    void should_completeEmpty_when_tokenIsOfAnEarlierGenerationThanItsOwner() {
        // Given: a token issued before the owner's generation was raised
        McpTokenResponseDTO generated = createToken("Claude Desktop", 30);
        user.setMcpTokenGeneration(1);
        when(mcpTokenRepository.findByMcpKeyIdAndStatus(generated.id(), McpTokenStatus.ACTIVE))
                .thenReturn(Flux.just(persistedToken));

        // When
        Mono<User> result = service.authenticate(generated.token());

        // Then
        StepVerifier.create(result).verifyComplete();
    }

    @Test
    void should_refuseFastPath_when_cacheEntryIsOfAnEarlierGenerationThanItsOwner() {
        // Given: a cache entry written for a token issued before the owner's generation was raised
        McpTokenResponseDTO generated = createToken("Claude Desktop", 30);
        when(mcpTokenCache.get(generated.id()))
                .thenReturn(Mono.just(new McpTokenCache.Entry(
                        user.getId(),
                        persistedToken.getTokenHash(),
                        persistedToken.getExpiresAt(),
                        persistedToken.getGeneration())));
        user.setMcpTokenGeneration(1);

        // When
        Mono<User> result = service.authenticateCached(generated.token());

        // Then
        StepVerifier.create(result).verifyComplete();
    }

    @Test
    void should_issueTheTokenAndItsCacheEntryWithTheOwnersGeneration_when_createSucceeds() {
        // Given
        user.setMcpTokenGeneration(3);

        // When
        McpTokenResponseDTO generated = createToken("Claude Desktop", 30);

        // Then: the token is accepted from the cache and from the store
        assertThat(persistedToken.getGeneration()).isEqualTo(3);
        ArgumentCaptor<McpTokenCache.Entry> entry = ArgumentCaptor.forClass(McpTokenCache.Entry.class);
        verify(mcpTokenCache).put(eq(generated.id()), entry.capture());
        assertThat(entry.getValue().generation()).isEqualTo(3);
        when(mcpTokenCache.get(generated.id())).thenReturn(Mono.just(entry.getValue()));
        StepVerifier.create(service.authenticateCached(generated.token()))
                .expectNext(user)
                .verifyComplete();
    }

    @Test
    void should_issueNoToken_when_theOwnerHasAnAccessResetPendingAtCreate() {
        // Given
        stubCreatePersistence();
        user.setAccessResetPendingSince(Instant.now());

        // When
        Mono<McpTokenResponseDTO> result = service.create(user, "Claude Desktop", 30);

        // Then
        StepVerifier.create(result)
                .expectErrorSatisfies(error -> assertThat(error)
                        .isInstanceOfSatisfying(AppsmithException.class, refused -> assertThat(refused.getError())
                                .isEqualTo(AppsmithError.UNAUTHORIZED_ACCESS))
                        .hasMessage(AppsmithError.UNAUTHORIZED_ACCESS.getMessage()))
                .verify();
        verify(mcpKeyRepository, never()).save(any(McpKey.class));
        verify(mcpTokenRepository, never()).save(any(McpToken.class));
    }

    @Test
    void should_issueNoToken_when_theSessionOfTheRequestIsNoLongerStored() {
        // Given: a request authenticated with a session that the session store no longer holds
        stubCreatePersistence();
        MockServerWebExchange exchange = exchangeWithStartedSession();
        when(sessionUserService.isSessionStored(sessionIdOf(exchange))).thenReturn(Mono.just(false));

        // When
        Mono<McpTokenResponseDTO> result = service.create(user, "Claude Desktop", 30)
                .contextWrite(
                        context -> context.put(ServerWebExchangeContextFilter.EXCHANGE_CONTEXT_ATTRIBUTE, exchange));

        // Then
        StepVerifier.create(result)
                .expectErrorSatisfies(error -> assertThat(error)
                        .isInstanceOfSatisfying(AppsmithException.class, refused -> assertThat(refused.getError())
                                .isEqualTo(AppsmithError.UNAUTHORIZED_ACCESS))
                        .hasMessage(AppsmithError.UNAUTHORIZED_ACCESS.getMessage()))
                .verify();
        verify(mcpKeyRepository, never()).save(any(McpKey.class));
        verify(mcpTokenRepository, never()).save(any(McpToken.class));
    }

    @Test
    void should_issueTheToken_when_theSessionOfTheRequestIsStored() {
        // Given
        stubCreatePersistence();
        MockServerWebExchange exchange = exchangeWithStartedSession();
        when(sessionUserService.isSessionStored(sessionIdOf(exchange))).thenReturn(Mono.just(true));

        // When
        Mono<McpTokenResponseDTO> result = service.create(user, "Claude Desktop", 30)
                .contextWrite(
                        context -> context.put(ServerWebExchangeContextFilter.EXCHANGE_CONTEXT_ATTRIBUTE, exchange));

        // Then
        StepVerifier.create(result).expectNextCount(1).verifyComplete();
        verify(mcpTokenRepository).save(any(McpToken.class));
    }

    @Test
    void should_issueNoToken_when_theRequestWasSignedInWithAPasswordAndTheOwnerHoldsNone() {
        // Given: a request without a session, signed in with a password that the account no longer holds
        stubCreatePersistence();
        user.setPassword(null);
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.post("/api/v1/mcp/tokens"));

        // When
        Mono<McpTokenResponseDTO> result = service.create(user, "Claude Desktop", 30)
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(
                        UsernamePasswordAuthenticationToken.authenticated(user, null, List.of())))
                .contextWrite(
                        context -> context.put(ServerWebExchangeContextFilter.EXCHANGE_CONTEXT_ATTRIBUTE, exchange));

        // Then
        StepVerifier.create(result)
                .expectErrorSatisfies(error -> assertThat(error)
                        .isInstanceOfSatisfying(AppsmithException.class, refused -> assertThat(refused.getError())
                                .isEqualTo(AppsmithError.UNAUTHORIZED_ACCESS))
                        .hasMessage(AppsmithError.UNAUTHORIZED_ACCESS.getMessage()))
                .verify();
        verify(mcpKeyRepository, never()).save(any(McpKey.class));
        verify(mcpTokenRepository, never()).save(any(McpToken.class));
    }

    @Test
    void should_issueNoToken_when_aStoredSessionWasSignedInWithAPasswordAndTheOwnerHoldsNone() {
        // Given: a request with a session that is still stored, signed in with a password the account no longer holds
        stubCreatePersistence();
        user.setPassword(null);
        MockServerWebExchange exchange = exchangeWithStartedSession();
        lenient()
                .when(sessionUserService.isSessionStored(sessionIdOf(exchange)))
                .thenReturn(Mono.just(true));

        // When
        Mono<McpTokenResponseDTO> result = service.create(user, "Claude Desktop", 30)
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(
                        UsernamePasswordAuthenticationToken.authenticated(user, null, List.of())))
                .contextWrite(
                        context -> context.put(ServerWebExchangeContextFilter.EXCHANGE_CONTEXT_ATTRIBUTE, exchange));

        // Then
        StepVerifier.create(result)
                .expectErrorSatisfies(error -> assertThat(error)
                        .isInstanceOfSatisfying(AppsmithException.class, refused -> assertThat(refused.getError())
                                .isEqualTo(AppsmithError.UNAUTHORIZED_ACCESS))
                        .hasMessage(AppsmithError.UNAUTHORIZED_ACCESS.getMessage()))
                .verify();
        verify(mcpTokenRepository, never()).save(any(McpToken.class));
    }

    @Test
    void should_rotateNoToken_when_theRequestWasSignedInWithAPasswordAndTheOwnerHoldsNone() {
        // Given
        createToken("CI pipeline", 30);
        stubRotatePersistence(persistedKey);
        clearInvocations(mcpTokenRepository);
        user.setPassword(null);
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.post("/api/v1/mcp/tokens"));

        // When
        Mono<McpTokenResponseDTO> result = service.rotate(user, persistedKey.getId())
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(
                        UsernamePasswordAuthenticationToken.authenticated(user, null, List.of())))
                .contextWrite(
                        context -> context.put(ServerWebExchangeContextFilter.EXCHANGE_CONTEXT_ATTRIBUTE, exchange));

        // Then: the active token is not retired, and no new one is issued
        StepVerifier.create(result)
                .expectErrorSatisfies(error -> assertThat(error)
                        .isInstanceOfSatisfying(AppsmithException.class, refused -> assertThat(refused.getError())
                                .isEqualTo(AppsmithError.UNAUTHORIZED_ACCESS))
                        .hasMessage(AppsmithError.UNAUTHORIZED_ACCESS.getMessage()))
                .verify();
        verify(mcpTokenRepository, never())
                .updateByMcpKeyIdAndStatus(anyString(), any(McpTokenStatus.class), any(Update.class));
        verify(mcpTokenRepository, never()).save(any(McpToken.class));
    }

    @Test
    void should_issueTheToken_when_theRequestWasSignedInWithAPasswordTheOwnerHolds() {
        // Given
        stubCreatePersistence();
        user.setPassword("stored-password-hash");
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.post("/api/v1/mcp/tokens"));

        // When
        Mono<McpTokenResponseDTO> result = service.create(user, "Claude Desktop", 30)
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(
                        UsernamePasswordAuthenticationToken.authenticated(user, null, List.of())))
                .contextWrite(
                        context -> context.put(ServerWebExchangeContextFilter.EXCHANGE_CONTEXT_ATTRIBUTE, exchange));

        // Then
        StepVerifier.create(result).expectNextCount(1).verifyComplete();
        verify(mcpTokenRepository).save(any(McpToken.class));
    }

    @Test
    void should_issueTheToken_when_theRequestWasSignedInThroughSsoAndTheOwnerHoldsNoPassword() {
        // Given
        stubCreatePersistence();
        user.setPassword(null);
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.post("/api/v1/mcp/tokens"));

        // When
        Mono<McpTokenResponseDTO> result = service.create(user, "Claude Desktop", 30)
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(
                        new OAuth2AuthenticationToken(user, List.of(), "google")))
                .contextWrite(
                        context -> context.put(ServerWebExchangeContextFilter.EXCHANGE_CONTEXT_ATTRIBUTE, exchange));

        // Then
        StepVerifier.create(result).expectNextCount(1).verifyComplete();
        verify(mcpTokenRepository).save(any(McpToken.class));
    }

    @Test
    void should_issueTheRotatedTokenWithTheOwnersGeneration_when_rotateSucceeds() {
        // Given
        createToken("CI pipeline", 30);
        stubRotatePersistence(persistedKey);
        user.setMcpTokenGeneration(3);

        // When
        Mono<McpTokenResponseDTO> result = service.rotate(user, persistedKey.getId());

        // Then
        StepVerifier.create(result).expectNextCount(1).verifyComplete();
        assertThat(persistedToken.getGeneration()).isEqualTo(3);
    }

    @Test
    void should_issueNoToken_when_theOwnerHasAnAccessResetPendingAtRotate() {
        // Given
        createToken("CI pipeline", 30);
        stubRotatePersistence(persistedKey);
        clearInvocations(mcpTokenRepository);
        user.setAccessResetPendingSince(Instant.now());

        // When
        Mono<McpTokenResponseDTO> result = service.rotate(user, persistedKey.getId());

        // Then: the active token is not retired, and no new one is issued
        StepVerifier.create(result)
                .expectErrorSatisfies(error -> assertThat(error)
                        .isInstanceOfSatisfying(AppsmithException.class, refused -> assertThat(refused.getError())
                                .isEqualTo(AppsmithError.UNAUTHORIZED_ACCESS))
                        .hasMessage(AppsmithError.UNAUTHORIZED_ACCESS.getMessage()))
                .verify();
        verify(mcpTokenRepository, never())
                .updateByMcpKeyIdAndStatus(anyString(), any(McpTokenStatus.class), any(Update.class));
        verify(mcpTokenRepository, never()).save(any(McpToken.class));
    }

    @Test
    void should_revokeEveryKeyAndActiveTokenAndEvictThem_when_allOfAUsersKeysAreRevoked() {
        // Given: a live key, and a key that was revoked before
        McpKey live = liveKey("key-live", "Claude Desktop");
        McpKey revokedBefore = liveKey("key-revoked", "CI pipeline");
        Instant revokedAt = Instant.parse("2026-12-01T00:00:00Z");
        revokedBefore.setRevokedAt(revokedAt);
        when(mcpKeyRepository.findAllByUserId(user.getId())).thenReturn(Flux.just(live, revokedBefore));
        when(mcpTokenRepository.updateByMcpKeyIdAndStatus(anyString(), eq(McpTokenStatus.ACTIVE), any(Update.class)))
                .thenReturn(Mono.just(1));
        when(mcpKeyRepository.save(any(McpKey.class)))
                .thenAnswer(invocation -> Mono.just(invocation.<McpKey>getArgument(0)));

        // When
        Mono<Void> result = service.revokeAllOfUser(user.getId());

        // Then: the tokens of both keys are revoked and evicted, and the key revoked before keeps its time
        StepVerifier.create(result).verifyComplete();
        ArgumentCaptor<Update> update = ArgumentCaptor.forClass(Update.class);
        verify(mcpTokenRepository)
                .updateByMcpKeyIdAndStatus(eq(live.getId()), eq(McpTokenStatus.ACTIVE), update.capture());
        assertThat(update.getValue().getUpdateObject().get("$set", Document.class))
                .containsEntry(McpToken.Fields.status, McpTokenStatus.REVOKED);
        verify(mcpTokenRepository)
                .updateByMcpKeyIdAndStatus(eq(revokedBefore.getId()), eq(McpTokenStatus.ACTIVE), any(Update.class));
        assertThat(live.getRevokedAt()).isNotNull();
        verify(mcpKeyRepository).save(live);
        assertThat(revokedBefore.getRevokedAt()).isEqualTo(revokedAt);
        verify(mcpKeyRepository, never()).save(revokedBefore);
        verify(mcpTokenCache).evict(live.getId());
        verify(mcpTokenCache).evict(revokedBefore.getId());
    }

    @Test
    void should_failAndLeaveTheKeyNotRevoked_when_itsTokensCannotBeRevoked() {
        // Given
        McpKey live = liveKey("key-live", "Claude Desktop");
        when(mcpKeyRepository.findAllByUserId(user.getId())).thenReturn(Flux.just(live));
        IllegalStateException databaseDown = new IllegalStateException("the database is down");
        when(mcpTokenRepository.updateByMcpKeyIdAndStatus(anyString(), eq(McpTokenStatus.ACTIVE), any(Update.class)))
                .thenReturn(Mono.error(databaseDown));

        // When
        Mono<Void> result = service.revokeAllOfUser(user.getId());

        // Then
        StepVerifier.create(result)
                .expectErrorSatisfies(error -> assertThat(error).isSameAs(databaseDown))
                .verify();
        verify(mcpKeyRepository, never()).save(any(McpKey.class));
    }

    @Test
    void should_notLoadUser_whenNoActiveTokenExists() {
        McpTokenResponseDTO generated = createToken("Claude Desktop", 30);
        when(mcpTokenRepository.findByMcpKeyIdAndStatus(generated.id(), McpTokenStatus.ACTIVE))
                .thenReturn(Flux.empty());

        StepVerifier.create(service.authenticate(generated.token())).verifyComplete();
        verify(userRepository, never()).findById(anyString());
    }

    @Test
    void should_logNoActiveToken_when_keyHasNoActiveToken() {
        // Given
        McpTokenResponseDTO generated = createToken("Claude Desktop", 30);
        when(mcpTokenRepository.findByMcpKeyIdAndStatus(generated.id(), McpTokenStatus.ACTIVE))
                .thenReturn(Flux.empty());
        ListAppender<ILoggingEvent> logs = captureServiceLogs();

        // When
        StepVerifier.create(service.authenticate(generated.token())).verifyComplete();

        // Then
        assertSingleSafeRejection(logs, "NO_ACTIVE_TOKEN", generated);
        verify(userRepository, never()).findById(anyString());
    }

    @Test
    void should_logSecretMismatch_when_secretDoesNotMatchActiveToken() {
        // Given
        McpTokenResponseDTO generated = createToken("Claude Desktop", 30);
        when(mcpTokenRepository.findByMcpKeyIdAndStatus(generated.id(), McpTokenStatus.ACTIVE))
                .thenReturn(Flux.just(persistedToken));
        String wrongKey = generated.token().substring(0, generated.token().length() - 1);
        ListAppender<ILoggingEvent> logs = captureServiceLogs();

        // When
        StepVerifier.create(service.authenticate(wrongKey)).verifyComplete();

        // Then
        String message = assertSingleSafeRejection(logs, "SECRET_MISMATCH", generated);
        assertThat(message).contains("presentedLength=" + wrongKey.length()).contains("userId=-");
        verify(userRepository, never()).findById(anyString());
    }

    @Test
    void should_logExpiredWithExpiry_when_matchingTokenHasExpired() {
        // Given
        McpTokenResponseDTO generated = createToken("Claude Desktop", 30);
        Instant expiredAt = Instant.now().minusSeconds(60);
        persistedToken.setExpiresAt(expiredAt);
        when(mcpTokenRepository.findByMcpKeyIdAndStatus(generated.id(), McpTokenStatus.ACTIVE))
                .thenReturn(Flux.just(persistedToken));
        ListAppender<ILoggingEvent> logs = captureServiceLogs();

        // When
        StepVerifier.create(service.authenticate(generated.token())).verifyComplete();

        // Then
        String message = assertSingleSafeRejection(logs, "EXPIRED", generated);
        assertThat(message).contains("userId=" + user.getId()).contains("expiresAt=" + expiredAt);
    }

    @Test
    void should_logUserDisabled_when_tokenOwnerIsDisabled() {
        // Given
        McpTokenResponseDTO generated = createToken("Claude Desktop", 30);
        user.setIsEnabled(false);
        when(mcpTokenRepository.findByMcpKeyIdAndStatus(generated.id(), McpTokenStatus.ACTIVE))
                .thenReturn(Flux.just(persistedToken));
        when(userRepository.findById(user.getId())).thenReturn(Mono.just(user));
        ListAppender<ILoggingEvent> logs = captureServiceLogs();

        // When
        StepVerifier.create(service.authenticate(generated.token())).verifyComplete();

        // Then
        assertSingleSafeRejection(logs, "USER_DISABLED", generated);
    }

    @Test
    void should_logMcpDisabled_when_organizationHasMcpTurnedOff() {
        // Given
        McpTokenResponseDTO generated = createToken("Claude Desktop", 30);
        when(mcpTokenRepository.findByMcpKeyIdAndStatus(generated.id(), McpTokenStatus.ACTIVE))
                .thenReturn(Flux.just(persistedToken));
        when(userRepository.findById(user.getId())).thenReturn(Mono.just(user));
        mcpConfig.setEnabled(false);
        ListAppender<ILoggingEvent> logs = captureServiceLogs();

        // When
        StepVerifier.create(service.authenticate(generated.token()))
                .expectError(AppsmithException.class)
                .verify();

        // Then
        assertSingleSafeRejection(logs, "MCP_DISABLED", generated);
    }

    @Test
    void should_logMalformedWithoutAnyOfTheValue_when_keyIsMalformed() {
        // Given
        String malformed = "mcp_not-a-key-id_some-secret-value";
        ListAppender<ILoggingEvent> logs = captureServiceLogs();

        // When
        StepVerifier.create(service.authenticate(malformed)).verifyComplete();

        // Then
        assertThat(logs.list).hasSize(1);
        String message = logs.list.get(0).getFormattedMessage();
        assertThat(message)
                .contains("reason=MALFORMED_TOKEN")
                .contains("keyIdPrefix=invalid")
                .contains("presentedLength=" + malformed.length())
                .doesNotContain("not-a-key-id")
                .doesNotContain("some-secret-value");
    }

    @Test
    void should_logNothing_when_storeAcceptsKey() {
        // Given
        McpTokenResponseDTO generated = createToken("Claude Desktop", 30);
        when(mcpTokenRepository.findByMcpKeyIdAndStatus(generated.id(), McpTokenStatus.ACTIVE))
                .thenReturn(Flux.just(persistedToken));
        when(userRepository.findById(user.getId())).thenReturn(Mono.just(user));
        ListAppender<ILoggingEvent> logs = captureServiceLogs();

        // When
        StepVerifier.create(service.authenticate(generated.token()))
                .expectNext(user)
                .verifyComplete();

        // Then
        assertThat(logs.list).isEmpty();
    }

    // Attaches a list appender to the service logger for one test. The appender is detached in tearDownLogCapture.
    private ListAppender<ILoggingEvent> captureServiceLogs() {
        serviceLogger = (Logger) LoggerFactory.getLogger(McpTokenServiceCEImpl.class);
        logAppender = new ListAppender<>();
        logAppender.start();
        serviceLogger.addAppender(logAppender);
        return logAppender;
    }

    // Checks for exactly one rejection line with the given reason, the 10-character key id prefix, and no secret or
    // full key id. Returns the line for further checks.
    private static String assertSingleSafeRejection(
            ListAppender<ILoggingEvent> logs, String reason, McpTokenResponseDTO generated) {
        assertThat(logs.list).hasSize(1);
        ILoggingEvent event = logs.list.get(0);
        String message = event.getFormattedMessage();
        String secret = McpUserKeyCodec.expand(generated.token()).secret();

        assertThat(event.getLevel()).isEqualTo(Level.WARN);
        assertThat(message)
                .contains("reason=" + reason)
                .contains("keyIdPrefix=" + generated.id().substring(0, 10) + ",")
                .doesNotContain(generated.id())
                .doesNotContain(secret);
        return message;
    }

    private McpTokenResponseDTO createToken(String name, Integer keySpanDays) {
        stubCreatePersistence();
        McpTokenResponseDTO created = service.create(user, name, keySpanDays).block();
        // Issuing the token reads its owner. The tests below count the reads that follow.
        clearInvocations(userRepository);
        return created;
    }

    private static MockServerWebExchange exchangeWithStartedSession() {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.post("/api/v1/mcp/tokens"));
        StepVerifier.create(exchange.getSession().doOnNext(WebSession::start))
                .expectNextCount(1)
                .verifyComplete();
        return exchange;
    }

    private static String sessionIdOf(MockServerWebExchange exchange) {
        AtomicReference<String> id = new AtomicReference<>();
        StepVerifier.create(exchange.getSession())
                .assertNext(session -> id.set(session.getId()))
                .verifyComplete();
        return id.get();
    }

    private void stubCreatePersistence() {
        when(mcpKeyRepository.countByUserIdAndRevokedAtIsNull(user.getId())).thenReturn(Mono.just(0L));
        when(mcpKeyRepository.save(any(McpKey.class))).thenAnswer(invocation -> {
            persistedKey = invocation.getArgument(0);
            if (persistedKey.getId() == null) {
                persistedKey.setId(new ObjectId().toString());
            }
            persistedKey.setCreatedAt(Instant.now());
            return Mono.just(persistedKey);
        });
        when(mcpTokenRepository.save(any(McpToken.class))).thenAnswer(invocation -> {
            persistedToken = invocation.getArgument(0);
            return Mono.just(persistedToken);
        });
    }

    private void stubRotatePersistence(McpKey key) {
        when(mcpKeyRepository.findByIdAndUserIdAndRevokedAtIsNull(key.getId(), user.getId()))
                .thenReturn(Mono.just(key));
        when(mcpTokenRepository.updateByMcpKeyIdAndStatus(
                        eq(key.getId()), eq(McpTokenStatus.ACTIVE), any(Update.class)))
                .thenReturn(Mono.just(1));
        when(mcpTokenRepository.save(any(McpToken.class))).thenAnswer(invocation -> {
            persistedToken = invocation.getArgument(0);
            return Mono.just(persistedToken);
        });
    }

    private static McpKey liveKey(String id, String name) {
        McpKey key = new McpKey();
        key.setId(id);
        key.setUserId("user-id");
        key.setName(name);
        key.setKeySpanDays(30);
        key.setCreatedAt(Instant.now());
        return key;
    }

    private static McpToken activeToken(McpKey key) {
        McpToken token = new McpToken();
        token.setMcpKeyId(key.getId());
        token.setUserId(key.getUserId());
        token.setStatus(McpTokenStatus.ACTIVE);
        token.setTokenHash("stored-hash");
        token.setExpiresAt(Instant.now().plus(Duration.ofDays(30)));
        token.setCreatedAt(Instant.now());
        return token;
    }
}
