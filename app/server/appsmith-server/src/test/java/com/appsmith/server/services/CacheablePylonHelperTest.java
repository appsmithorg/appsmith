package com.appsmith.server.services;

import com.appsmith.caching.components.CacheManager;
import com.appsmith.server.domains.User;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

@SpringBootTest
class CacheablePylonHelperTest {

    private static final String USER_ID = "pylon-helper-test-user";

    @Autowired
    private CacheablePylonHelper cacheablePylonHelper;

    @Autowired
    private CacheManager cacheManager;

    @AfterEach
    void tearDown() {
        cacheManager.evict("pylonEmailHash", USER_ID).block();
    }

    @Test
    void should_ignoreHash_when_savedUnderTheKeyWithoutExpiry() {
        // Given
        User user = new User();
        user.setId(USER_ID);
        user.setEmail("user@example.com");
        cacheManager.put("pylonEmailHash", USER_ID, "stale-hash").block();

        // When
        Mono<String> result = cacheablePylonHelper.getEmailHash(user);

        // Then: the fake cloud-services answers this call with an error, so no hash is available
        StepVerifier.create(result).verifyComplete();
    }
}
