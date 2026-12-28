package com.appsmith.server.services.ce;

import com.appsmith.server.domains.User;
import com.appsmith.server.repositories.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.ReactiveHashOperations;
import org.springframework.data.redis.core.ReactiveRedisOperations;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextImpl;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;
import static org.springframework.security.web.server.context.WebSessionServerSecurityContextRepository.DEFAULT_SPRING_SECURITY_CONTEXT_ATTR_NAME;

/** Which sessions {@link SessionUserServiceCEImpl#logoutSessionsOfUser} ends. */
@ExtendWith(MockitoExtension.class)
class SessionUserServiceCEImplTest {

    private static final String KEY_PREFIX = "spring:session:sessions:";
    private static final String EMAIL = "user@example.test";

    @Mock
    private UserRepository userRepository;

    @Mock
    private ReactiveHashOperations<String, Object, Object> hashOperations;

    /** The session store: what a scan of it answers, and the keys it was asked to delete. */
    @Mock
    private ReactiveRedisOperations<String, Object> redisOperations;

    private Flux<String> scanned = Flux.empty();

    private final List<Object> deletedKeys = new ArrayList<>();

    private final Set<String> storedKeys = new HashSet<>();

    @InjectMocks
    private SessionUserServiceCEImpl service;

    @BeforeEach
    void setUp() {
        // No test reaches every call of the session store, so the answers are lenient. They read the fields above
        // when the call is made, so a test can fill those fields after this method.
        lenient().when(redisOperations.scan(any(ScanOptions.class))).thenAnswer(invocation -> scanned);
        lenient().when(redisOperations.opsForHash()).thenReturn(hashOperations);
        lenient()
                .when(redisOperations.hasKey(anyString()))
                .thenAnswer(invocation -> Mono.just(storedKeys.contains(invocation.<String>getArgument(0))));
        lenient().when(redisOperations.delete((String[]) any())).thenAnswer(invocation -> {
            deletedKeys.addAll(List.of(invocation.getArguments()));
            return Mono.just((long) invocation.getArguments().length);
        });
    }

    @Test
    void should_endOnlyTheSessionsOfThatAccount_when_anotherAccountHasTheSameEmail() {
        // Given: two sessions of the account, and one of another organization's account with the same email
        storedSessions(Map.of("one", "user-1", "two", "user-1", "other-org", "user-2"));

        // When
        Mono<Void> result = service.logoutSessionsOfUser("user-1", null);

        // Then
        StepVerifier.create(result).verifyComplete();
        assertThat(deletedKeys).containsExactlyInAnyOrder(KEY_PREFIX + "one", KEY_PREFIX + "two");
    }

    @Test
    void should_keepTheNamedSession_when_itIsSignedInToTheAccount() {
        // Given
        storedSessions(Map.of("earlier", "user-1", "in-progress", "user-1"));

        // When
        Mono<Void> result = service.logoutSessionsOfUser("user-1", "in-progress");

        // Then
        StepVerifier.create(result).verifyComplete();
        assertThat(deletedKeys).containsExactly(KEY_PREFIX + "earlier");
    }

    @Test
    void should_answerWhetherTheSessionIsStored_when_askedByItsId() {
        // Given
        storedKeys.add(KEY_PREFIX + "stored");

        // When
        Mono<Boolean> stored = service.isSessionStored("stored");
        Mono<Boolean> ended = service.isSessionStored("ended");

        // Then
        StepVerifier.create(stored).expectNext(true).verifyComplete();
        StepVerifier.create(ended).expectNext(false).verifyComplete();
    }

    @Test
    void should_failAndEndNothing_when_theSessionStoreCannotBeRead() {
        // Given
        IllegalStateException storeDown = new IllegalStateException("the session store is down");
        scanned = Flux.error(storeDown);

        // When
        Mono<Void> result = service.logoutSessionsOfUser("user-1", null);

        // Then
        StepVerifier.create(result)
                .expectErrorSatisfies(error -> assertThat(error).isSameAs(storeDown))
                .verify();
        assertThat(deletedKeys).isEmpty();
    }

    /** Stores one session per entry: its ID, and the ID of the account it is signed in to. */
    private void storedSessions(Map<String, String> userIdBySessionId) {
        scanned = Flux.fromIterable(userIdBySessionId.keySet()).map(sessionId -> KEY_PREFIX + sessionId);
        userIdBySessionId.forEach((sessionId, userId) -> {
            User user = new User();
            user.setId(userId);
            user.setEmail(EMAIL);
            Object securityContext = new SecurityContextImpl(new UsernamePasswordAuthenticationToken(user, null));
            when(hashOperations.entries(KEY_PREFIX + sessionId))
                    .thenReturn(Flux.just(
                            Map.entry("sessionAttr:" + DEFAULT_SPRING_SECURITY_CONTEXT_ATTR_NAME, securityContext)));
        });
    }
}
