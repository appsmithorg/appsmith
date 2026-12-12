package com.appsmith.server.services.ce;

import com.appsmith.server.configurations.CloudServicesConfig;
import com.appsmith.server.domains.User;
import com.appsmith.server.services.ConfigService;
import com.appsmith.server.solutions.ReleaseNotesService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.ReactiveRedisOperations;
import org.springframework.data.redis.core.ReactiveRedisTemplate;
import org.springframework.data.redis.serializer.Jackson2JsonRedisSerializer;
import org.springframework.data.redis.serializer.RedisSerializationContext;
import org.springframework.data.redis.serializer.StringRedisSerializer;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * Runs {@link CacheablePylonHelperCEImpl} against a real Redis, because a mock cannot prove that a key expires. Only
 * the Cloud Services call is replaced: its response carries a signature that a test cannot produce.
 */
@Testcontainers
@ExtendWith(MockitoExtension.class)
class CacheablePylonHelperCacheTest {

    private static final String CACHE_KEY = "pylonEmailHash:v2:user-id";

    @Container
    private static final GenericContainer<?> REDIS =
            new GenericContainer<>(DockerImageName.parse("redis:6.2.6-alpine")).withExposedPorts(6379);

    private static LettuceConnectionFactory connectionFactory;

    @Mock
    private ConfigService configService;

    @Mock
    private CloudServicesConfig cloudServicesConfig;

    @Mock
    private ReleaseNotesService releaseNotesService;

    private ReactiveRedisOperations<String, String> redis;
    private CacheablePylonHelperCEImpl helper;
    private LettuceConnectionFactory unreachableRedis;

    @BeforeAll
    static void connect() {
        connectionFactory = connectionFactory(REDIS.getMappedPort(6379));
    }

    @AfterAll
    static void disconnect() {
        connectionFactory.destroy();
    }

    @BeforeEach
    void setUp() {
        redis = productionShapedOperations(connectionFactory);
        redis.execute(connection -> connection.serverCommands().flushAll()).blockLast();
        helper = helperUsing(redis);
    }

    @AfterEach
    void tearDown() {
        if (unreachableRedis != null) {
            unreachableRedis.destroy();
        }
    }

    @Test
    void should_expireHashWithinTwelveHours_when_hashIsCached() {
        // Given
        doReturn(Mono.just("hash")).when(helper).fetchEmailHash(any());

        // When
        StepVerifier.create(helper.getEmailHash(user())).expectNext("hash").verifyComplete();

        // Then
        StepVerifier.create(redis.getExpire(CACHE_KEY))
                .assertNext(ttl -> assertThat(ttl).isBetween(Duration.ofMinutes(719), Duration.ofHours(12)))
                .verifyComplete();
    }

    @Test
    void should_notCallCloudServicesAgain_when_hashIsCached() {
        // Given
        doReturn(Mono.just("hash")).when(helper).fetchEmailHash(any());
        StepVerifier.create(helper.getEmailHash(user())).expectNext("hash").verifyComplete();

        // When
        Mono<String> result = helper.getEmailHash(user());

        // Then
        StepVerifier.create(result).expectNext("hash").verifyComplete();
        verify(helper, times(1)).fetchEmailHash(any());
    }

    @Test
    void should_notExtendExpiry_when_cachedHashIsRead() {
        // Given
        doReturn(Mono.just("hash")).when(helper).fetchEmailHash(any());
        StepVerifier.create(helper.getEmailHash(user())).expectNext("hash").verifyComplete();
        StepVerifier.create(redis.expire(CACHE_KEY, Duration.ofMinutes(5)))
                .expectNext(true)
                .verifyComplete();

        // When
        StepVerifier.create(helper.getEmailHash(user())).expectNext("hash").verifyComplete();

        // Then
        StepVerifier.create(redis.getExpire(CACHE_KEY))
                .assertNext(ttl -> assertThat(ttl).isLessThanOrEqualTo(Duration.ofMinutes(5)))
                .verifyComplete();
    }

    @Test
    void should_cacheNothing_when_cloudServicesReturnsNoHash() {
        // Given
        doReturn(Mono.empty()).when(helper).fetchEmailHash(any());

        // When
        Mono<String> result = helper.getEmailHash(user());

        // Then
        StepVerifier.create(result).verifyComplete();
        StepVerifier.create(redis.hasKey(CACHE_KEY)).expectNext(false).verifyComplete();
    }

    @Test
    void should_returnHash_when_redisIsUnreachable() {
        // Given
        unreachableRedis = connectionFactory(1);
        helper = helperUsing(productionShapedOperations(unreachableRedis));
        doReturn(Mono.just("hash")).when(helper).fetchEmailHash(any());

        // When
        Mono<String> result = helper.getEmailHash(user());

        // Then
        StepVerifier.create(result).expectNext("hash").verifyComplete();
    }

    private static LettuceConnectionFactory connectionFactory(int port) {
        LettuceConnectionFactory factory =
                new LettuceConnectionFactory(new RedisStandaloneConfiguration(REDIS.getHost(), port));
        factory.afterPropertiesSet();
        return factory;
    }

    /** The serializers of the production bean in {@code RedisConfig#reactiveRedisOperations}. */
    private static ReactiveRedisOperations<String, String> productionShapedOperations(
            LettuceConnectionFactory factory) {
        return new ReactiveRedisTemplate<>(
                factory,
                RedisSerializationContext.<String, String>newSerializationContext(new StringRedisSerializer())
                        .value(new Jackson2JsonRedisSerializer<>(String.class))
                        .build());
    }

    private CacheablePylonHelperCEImpl helperUsing(ReactiveRedisOperations<String, String> redisOperations) {
        return spy(new CacheablePylonHelperCEImpl(
                configService, cloudServicesConfig, releaseNotesService, redisOperations));
    }

    private static User user() {
        User user = new User();
        user.setId("user-id");
        user.setEmail("user@example.com");
        return user;
    }
}
