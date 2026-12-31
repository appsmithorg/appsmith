package com.appsmith.server.helpers;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.ReactiveRedisOperations;
import org.springframework.data.redis.core.ReactiveValueOperations;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

/** What the MCP auth cache reads back for an entry, with and without the generation of its token. */
@ExtendWith(MockitoExtension.class)
class McpTokenCacheTest {

    private static final String REDIS_KEY = McpTokenCache.KEY_PREFIX + "key-1";

    @Mock
    private ReactiveRedisOperations<String, String> redisOperations;

    @Mock
    private ReactiveValueOperations<String, String> valueOperations;

    @Spy
    private ObjectMapper objectMapper = JsonMapper.builder().findAndAddModules().build();

    private final Instant expiresAt = Instant.now().plus(1, ChronoUnit.HOURS).truncatedTo(ChronoUnit.MILLIS);

    @InjectMocks
    private McpTokenCache cache;

    @BeforeEach
    void setUp() {
        when(redisOperations.opsForValue()).thenReturn(valueOperations);
    }

    @Test
    void should_readTheEntryWithItsGeneration_when_itWasWrittenWithOne() {
        // Given
        McpTokenCache.Entry written = new McpTokenCache.Entry("user-1", "token-hash", expiresAt, 2);
        ArgumentCaptor<String> payload = ArgumentCaptor.forClass(String.class);
        when(valueOperations.set(eq(REDIS_KEY), payload.capture(), any(Duration.class)))
                .thenReturn(Mono.just(true));
        StepVerifier.create(cache.put("key-1", written)).verifyComplete();
        when(valueOperations.get(REDIS_KEY)).thenReturn(Mono.just(payload.getValue()));

        // When
        Mono<McpTokenCache.Entry> read = cache.get("key-1");

        // Then
        StepVerifier.create(read).expectNext(written).verifyComplete();
    }

    @Test
    void should_readTheEntryWithoutAGeneration_when_itWasWrittenBeforeTheFieldExisted() {
        // Given: an entry as an earlier version wrote it
        ObjectNode earlier = objectMapper.createObjectNode();
        earlier.put("userId", "user-1");
        earlier.put("tokenHash", "token-hash");
        earlier.set("expiresAt", objectMapper.valueToTree(expiresAt));
        when(valueOperations.get(REDIS_KEY)).thenReturn(Mono.just(earlier.toString()));

        // When
        Mono<McpTokenCache.Entry> read = cache.get("key-1");

        // Then
        StepVerifier.create(read)
                .expectNext(new McpTokenCache.Entry("user-1", "token-hash", expiresAt, null))
                .verifyComplete();
    }
}
