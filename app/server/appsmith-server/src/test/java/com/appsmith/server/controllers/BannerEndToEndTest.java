package com.appsmith.server.controllers;

import com.appsmith.server.constants.Url;
import com.appsmith.server.domains.User;
import com.appsmith.server.repositories.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.web.reactive.context.ReactiveWebApplicationContext;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.test.StepVerifier;

import java.util.concurrent.atomic.AtomicReference;

import static org.springframework.security.test.web.reactive.server.SecurityMockServerConfigurers.mockAuthentication;
import static org.springframework.security.test.web.reactive.server.SecurityMockServerConfigurers.springSecurity;

/**
 * Runs the real banner service behind the real endpoint. The fake cloud-services answers the banner call.
 */
@SpringBootTest
class BannerEndToEndTest {

    private static final String SIGNED_IN_USER_EMAIL = "usertest@usertest.com";

    @Autowired
    private ReactiveWebApplicationContext context;

    @Autowired
    private UserRepository userRepository;

    private WebTestClient webTestClient;

    @BeforeEach
    void setUp() {
        webTestClient = WebTestClient.bindToApplicationContext(context)
                .apply(springSecurity())
                .build();
    }

    @Test
    void should_returnCloudServicesBanner_when_signedIn() {
        // Given
        AtomicReference<User> signedInUser = new AtomicReference<>();
        StepVerifier.create(userRepository.findByEmail(SIGNED_IN_USER_EMAIL))
                .assertNext(signedInUser::set)
                .verifyComplete();
        User user = signedInUser.get();
        UsernamePasswordAuthenticationToken authentication =
                new UsernamePasswordAuthenticationToken(user, "password", user.getAuthorities());

        // When
        WebTestClient.ResponseSpec response = webTestClient
                .mutateWith(mockAuthentication(authentication))
                .get()
                .uri(Url.BANNER_URL)
                .exchange();

        // Then
        response.expectStatus()
                .isOk()
                .expectBody()
                .jsonPath("$.data.length()")
                .isEqualTo(1)
                .jsonPath("$.data[0].key")
                .isEqualTo("fake-banner")
                .jsonPath("$.data[0].title")
                .isEqualTo("Fake banner")
                .jsonPath("$.data[0].body")
                .isEqualTo("Served by the fake cloud-services.")
                .jsonPath("$.data[0].tone")
                .isEqualTo("INFO")
                .jsonPath("$.data[0].icon")
                .isEqualTo("bell")
                .jsonPath("$.data[0].ctaLabel")
                .isEqualTo("Open")
                .jsonPath("$.data[0].ctaUrl")
                .isEqualTo("https://example.com/fake")
                .jsonPath("$.data[0].dismissMode")
                .isEqualTo("UNTIL_NEXT_LOAD");
    }
}
