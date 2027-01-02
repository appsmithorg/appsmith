package com.appsmith.server.controllers;

import com.appsmith.server.constants.Url;
import com.appsmith.server.domains.User;
import com.appsmith.server.dtos.BannerDTO;
import com.appsmith.server.repositories.UserRepository;
import com.appsmith.server.services.BannerService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.web.context.reactive.ReactiveWebApplicationContext;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.reactive.server.SecurityMockServerConfigurers.mockAuthentication;
import static org.springframework.security.test.web.reactive.server.SecurityMockServerConfigurers.springSecurity;

@SpringBootTest
class BannerControllerTest {

    private static final String SIGNED_IN_USER_EMAIL = "usertest@usertest.com";

    @Autowired
    private ReactiveWebApplicationContext context;

    @Autowired
    private UserRepository userRepository;

    @MockitoBean
    private BannerService bannerService;

    private WebTestClient webTestClient;

    @BeforeEach
    void setUp() {
        webTestClient = WebTestClient.bindToApplicationContext(context)
                .apply(springSecurity())
                .build();
    }

    @Test
    void should_return401_when_unauthenticated() {
        // Given
        // No authentication is attached to the request.

        // When
        WebTestClient.ResponseSpec response =
                webTestClient.get().uri(Url.BANNER_URL).exchange();

        // Then
        response.expectStatus().isUnauthorized();
        verifyNoInteractions(bannerService);
    }

    @Test
    void should_returnAllEightDisplayFields_when_signedIn() {
        // Given
        BannerDTO banner = new BannerDTO();
        banner.setKey("upgrade-notice");
        banner.setTitle("Upgrade available");
        banner.setBody("A new version is ready.");
        banner.setTone("info");
        banner.setIcon("rocket");
        banner.setCtaLabel("Learn more");
        banner.setCtaUrl("https://example.com/upgrade");
        banner.setDismissMode("session");
        when(bannerService.getBanners()).thenReturn(Mono.just(List.of(banner)));
        AtomicReference<User> signedInUser = new AtomicReference<>();
        StepVerifier.create(userRepository.findByEmail(SIGNED_IN_USER_EMAIL))
                .assertNext(signedInUser::set)
                .as("signed-in user " + SIGNED_IN_USER_EMAIL + " must exist")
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
                .jsonPath("$.data[0].key")
                .isEqualTo("upgrade-notice")
                .jsonPath("$.data[0].title")
                .isEqualTo("Upgrade available")
                .jsonPath("$.data[0].body")
                .isEqualTo("A new version is ready.")
                .jsonPath("$.data[0].tone")
                .isEqualTo("info")
                .jsonPath("$.data[0].icon")
                .isEqualTo("rocket")
                .jsonPath("$.data[0].ctaLabel")
                .isEqualTo("Learn more")
                .jsonPath("$.data[0].ctaUrl")
                .isEqualTo("https://example.com/upgrade")
                .jsonPath("$.data[0].dismissMode")
                .isEqualTo("session");
    }
}
