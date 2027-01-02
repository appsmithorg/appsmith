package com.appsmith.server.diagnostics.collectors;

import com.appsmith.server.diagnostics.DiagnosticsValues;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.redis.health.DataRedisReactiveHealthIndicator;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.ReactiveHealthIndicator;
import org.springframework.boot.health.contributor.Status;
import org.springframework.data.mongodb.core.ReactiveMongoTemplate;
import org.springframework.data.redis.connection.ReactiveRedisConnectionFactory;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.concurrent.TimeoutException;

/**
 * Reports the status of MongoDB and Redis as {@code UP}, {@code DOWN} or {@code UNKNOWN}. It reads only the status
 * code of each health check, never its details.
 */
@Component
public class DiagnosticsHealthIndicators {

    static final Duration TIMEOUT = Duration.ofSeconds(3);

    private final ReactiveHealthIndicator mongoIndicator;
    private final ReactiveHealthIndicator redisIndicator;

    @Autowired
    public DiagnosticsHealthIndicators(
            ReactiveMongoTemplate reactiveMongoTemplate,
            ReactiveRedisConnectionFactory reactiveRedisConnectionFactory) {
        this(
                mongoHelloIndicator(reactiveMongoTemplate),
                new DataRedisReactiveHealthIndicator(reactiveRedisConnectionFactory));
    }

    DiagnosticsHealthIndicators(ReactiveHealthIndicator mongoIndicator, ReactiveHealthIndicator redisIndicator) {
        this.mongoIndicator = mongoIndicator;
        this.redisIndicator = redisIndicator;
    }

    /**
     * Spring Boot 4's {@code MongoReactiveHealthIndicator} calls {@code listDatabaseNames}, which needs the
     * {@code listDatabases} privilege. Run the {@code hello} command that the Spring Boot 3 indicator ran.
     */
    private static ReactiveHealthIndicator mongoHelloIndicator(ReactiveMongoTemplate reactiveMongoTemplate) {
        return () -> reactiveMongoTemplate.executeCommand("{ hello: 1 }").map(document -> Health.up()
                .build());
    }

    public Mono<String> mongo() {
        return status(mongoIndicator);
    }

    public Mono<String> redis() {
        return status(redisIndicator);
    }

    /** Never emits an error: a timeout gives {@code UNKNOWN} and any other error gives {@code DOWN}. */
    private static Mono<String> status(ReactiveHealthIndicator indicator) {
        return Mono.defer(indicator::health)
                .map(DiagnosticsHealthIndicators::statusOf)
                .timeout(TIMEOUT)
                .onErrorResume(error -> Mono.just(
                        error instanceof TimeoutException ? DiagnosticsValues.UNKNOWN : DiagnosticsValues.DOWN))
                .defaultIfEmpty(DiagnosticsValues.UNKNOWN);
    }

    private static String statusOf(Health health) {
        String code = health.getStatus() == null ? null : health.getStatus().getCode();
        if (Status.UP.getCode().equals(code)) {
            return DiagnosticsValues.UP;
        }
        if (Status.DOWN.getCode().equals(code)
                || Status.OUT_OF_SERVICE.getCode().equals(code)) {
            return DiagnosticsValues.DOWN;
        }
        return DiagnosticsValues.UNKNOWN;
    }
}
