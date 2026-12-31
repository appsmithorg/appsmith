package com.appsmith.server.services.ce;

import com.appsmith.server.configurations.CloudServicesConfig;
import com.appsmith.server.configurations.ProjectProperties;
import com.appsmith.server.domains.User;
import com.appsmith.server.dtos.BannerDTO;
import com.appsmith.server.dtos.BannerRequestDTO;
import com.appsmith.server.helpers.UserUtils;
import com.appsmith.server.services.ConfigService;
import com.appsmith.server.services.SessionUserService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import mockwebserver3.Dispatcher;
import mockwebserver3.MockResponse;
import mockwebserver3.MockWebServer;
import mockwebserver3.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.test.StepVerifier;

import java.io.IOException;
import java.net.ServerSocket;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class BannerServiceCEImplTest {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    @Mock
    private CloudServicesConfig cloudServicesConfig;

    @Mock
    private ConfigService configService;

    @Mock
    private SessionUserService sessionUserService;

    @Mock
    private UserUtils userUtils;

    @Mock
    private ProjectProperties projectProperties;

    private MockWebServer server;
    private User user;
    private MutableClock clock;
    private BannerServiceCE service;

    @BeforeEach
    void setUp() throws IOException {
        server = new MockWebServer();
        server.start();

        when(cloudServicesConfig.getBaseUrl()).thenReturn("http://localhost:" + server.getPort());
        when(configService.getInstanceId()).thenReturn(Mono.just("instance-1"));
        when(projectProperties.getVersion()).thenReturn("v1.99");

        user = new User();
        user.setEmail("Jane@Acme.com");
        user.setOrganizationId("org-1");
        when(sessionUserService.getCurrentUser()).thenReturn(Mono.just(user));
        when(userUtils.isSuperUser(user)).thenReturn(Mono.just(false));

        clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        service = newService(Duration.ofSeconds(3));
    }

    private BannerServiceCE newService(Duration cloudServicesTimeout) {
        return new BannerServiceCEImpl(
                cloudServicesConfig,
                configService,
                sessionUserService,
                userUtils,
                projectProperties,
                clock,
                cloudServicesTimeout);
    }

    /** Holds the first request build until {@code releaseBuild} completes. Later builds run at once. */
    private BannerServiceCE newServiceHoldingFirstBuild(Sinks.Empty<Void> releaseBuild) {
        AtomicBoolean firstBuild = new AtomicBoolean(true);
        return new BannerServiceCEImpl(
                cloudServicesConfig,
                configService,
                sessionUserService,
                userUtils,
                projectProperties,
                clock,
                Duration.ofSeconds(3)) {
            @Override
            protected Mono<BannerRequestDTO> buildRequest(User requestUser, String role, String organizationId) {
                Mono<BannerRequestDTO> request = super.buildRequest(requestUser, role, organizationId);
                return firstBuild.getAndSet(false) ? releaseBuild.asMono().then(request) : request;
            }
        };
    }

    @AfterEach
    void tearDown() throws IOException {
        server.shutdown();
    }

    private void enqueueBanners(String dataJson) {
        server.enqueue(bannersResponse(dataJson));
    }

    private static MockResponse bannersResponse(String dataJson) {
        return new MockResponse()
                .setBody("{\"responseMeta\":{\"status\":200,\"success\":true},\"data\":" + dataJson + "}")
                .addHeader("Content-Type", "application/json");
    }

    private JsonNode takeRequestBody() throws Exception {
        RecordedRequest request = server.takeRequest(5, TimeUnit.SECONDS);
        assertThat(request)
                .as("a request should reach the banners endpoint within 5 seconds")
                .isNotNull();
        assertThat(request.getMethod()).isEqualTo("POST");
        assertThat(request.getPath()).isEqualTo("/api/v1/banners");
        return OBJECT_MAPPER.readTree(request.getBody().readUtf8());
    }

    private void switchToOtherUser() {
        User otherUser = new User();
        otherUser.setEmail("john@acme.com");
        otherUser.setOrganizationId("org-1");
        when(sessionUserService.getCurrentUser()).thenReturn(Mono.just(otherUser));
        when(userUtils.isSuperUser(otherUser)).thenReturn(Mono.just(false));
    }

    @Test
    void should_sendInstanceOrganizationVersionEmailAndUserRole_when_userIsNotSuperUser() throws Exception {
        // Given
        enqueueBanners("[]");

        // When
        Mono<List<BannerDTO>> result = service.getBanners();

        // Then
        StepVerifier.create(result)
                .assertNext(banners -> assertThat(banners).isEmpty())
                .verifyComplete();
        JsonNode body = takeRequestBody();
        assertThat(body.get("instanceId").asText()).isEqualTo("instance-1");
        assertThat(body.get("organizationId").asText()).isEqualTo("org-1");
        assertThat(body.get("appsmithVersion").asText()).isEqualTo("v1.99");
        assertThat(body.get("user").get("email").asText()).isEqualTo("Jane@Acme.com");
        assertThat(body.get("user").get("role").asText()).isEqualTo("USER");
    }

    @Test
    void should_sendAdminRole_when_userIsSuperUser() throws Exception {
        // Given
        when(userUtils.isSuperUser(user)).thenReturn(Mono.just(true));
        enqueueBanners("[]");

        // When
        Mono<List<BannerDTO>> result = service.getBanners();

        // Then
        StepVerifier.create(result).expectNextCount(1).verifyComplete();
        assertThat(takeRequestBody().get("user").get("role").asText()).isEqualTo("ADMIN");
    }

    @Test
    void should_omitLicenseKeyAndEdition_when_buildingCommunityRequest() throws Exception {
        // Given
        enqueueBanners("[]");

        // When
        Mono<List<BannerDTO>> result = service.getBanners();

        // Then
        StepVerifier.create(result).expectNextCount(1).verifyComplete();
        JsonNode body = takeRequestBody();
        assertThat(body.has("licenseKey")).isFalse();
        assertThat(body.has("edition")).isFalse();
    }

    @Test
    void should_keepCloudServicesOrder_when_responseHasSeveralBanners() {
        // Given
        enqueueBanners(
                "[" + banner("b", "Title B") + "," + banner("a", "Title A") + "," + banner("c", "Title C") + "]");

        // When
        Mono<List<BannerDTO>> result = service.getBanners();

        // Then
        StepVerifier.create(result)
                .assertNext(banners -> {
                    assertThat(banners).extracting(BannerDTO::getKey).containsExactly("b", "a", "c");
                    BannerDTO first = banners.get(0);
                    assertThat(first.getTitle()).isEqualTo("Title B");
                    assertThat(first.getBody()).isEqualTo("Body");
                    assertThat(first.getTone()).isEqualTo("INFO");
                    assertThat(first.getIcon()).isEqualTo("bell");
                    assertThat(first.getCtaLabel()).isEqualTo("Open");
                    assertThat(first.getCtaUrl()).isEqualTo("https://example.com");
                    assertThat(first.getDismissMode()).isEqualTo("UNTIL_NEXT_LOAD");
                })
                .verifyComplete();
    }

    @Test
    void should_dropBanner_when_keyIsBlank() {
        // Given
        enqueueBanners("[" + "{\"title\":\"no key\"}," + "{\"key\":\"\",\"title\":\"empty\"},"
                + "{\"key\":\"  \",\"title\":\"blank\"}," + banner("a", "Kept") + "]");

        // When
        Mono<List<BannerDTO>> result = service.getBanners();

        // Then
        StepVerifier.create(result)
                .assertNext(banners ->
                        assertThat(banners).extracting(BannerDTO::getKey).containsExactly("a"))
                .verifyComplete();
    }

    @Test
    void should_ignoreUnknownFields_when_responseHasExtraProperties() {
        // Given
        enqueueBanners("[{\"key\":\"a\",\"title\":\"Kept\",\"priority\":5}]");

        // When
        Mono<List<BannerDTO>> result = service.getBanners();

        // Then
        StepVerifier.create(result)
                .assertNext(banners ->
                        assertThat(banners).extracting(BannerDTO::getKey).containsExactly("a"))
                .verifyComplete();
    }

    @Test
    void should_returnEmptyListWithoutCalling_when_userIsAnonymous() {
        // Given
        User anonymous = new User();
        anonymous.setEmail("anonymousUser");
        anonymous.setIsAnonymous(true);
        when(sessionUserService.getCurrentUser()).thenReturn(Mono.just(anonymous));

        // When
        Mono<List<BannerDTO>> result = service.getBanners();

        // Then
        StepVerifier.create(result)
                .assertNext(banners -> assertThat(banners).isEmpty())
                .verifyComplete();
        assertThat(server.getRequestCount()).isZero();
    }

    @Test
    void should_notCallCloudServices_when_sameUserAsksAgainWithinFifteenMinutes() {
        // Given
        enqueueBanners("[" + banner("a", "First") + "]");
        StepVerifier.create(service.getBanners())
                .assertNext(banners ->
                        assertThat(banners).extracting(BannerDTO::getKey).containsExactly("a"))
                .verifyComplete();
        clock.advance(Duration.ofMinutes(14));

        // When
        Mono<List<BannerDTO>> result = service.getBanners();

        // Then
        StepVerifier.create(result)
                .assertNext(banners ->
                        assertThat(banners).extracting(BannerDTO::getKey).containsExactly("a"))
                .verifyComplete();
        assertThat(server.getRequestCount()).isEqualTo(1);
    }

    @Test
    void should_callCloudServicesAgain_when_cacheEntryIsFifteenMinutesOld() {
        // Given
        enqueueBanners("[" + banner("a", "First") + "]");
        enqueueBanners("[" + banner("b", "Second") + "]");
        StepVerifier.create(service.getBanners()).expectNextCount(1).verifyComplete();
        clock.advance(Duration.ofMinutes(15));

        // When
        Mono<List<BannerDTO>> result = service.getBanners();

        // Then
        StepVerifier.create(result)
                .assertNext(banners ->
                        assertThat(banners).extracting(BannerDTO::getKey).containsExactly("b"))
                .verifyComplete();
        assertThat(server.getRequestCount()).isEqualTo(2);
    }

    @ParameterizedTest
    @ValueSource(strings = {"organization", "email", "role"})
    void should_notShareCacheEntry_when_organizationEmailOrRoleDiffers(String differingField) {
        // Given
        enqueueBanners("[]");
        enqueueBanners("[]");
        StepVerifier.create(service.getBanners()).expectNextCount(1).verifyComplete();
        switch (differingField) {
            case "organization" -> user.setOrganizationId("org-2");
            case "email" -> user.setEmail("john@acme.com");
            case "role" -> when(userUtils.isSuperUser(user)).thenReturn(Mono.just(true));
            default -> throw new IllegalArgumentException(differingField);
        }

        // When
        Mono<List<BannerDTO>> result = service.getBanners();

        // Then
        StepVerifier.create(result).expectNextCount(1).verifyComplete();
        assertThat(server.getRequestCount()).isEqualTo(2);
    }

    @Test
    void should_shareCacheEntry_when_emailDiffersOnlyInCase() {
        // Given
        enqueueBanners("[" + banner("a", "First") + "]");
        enqueueBanners("[" + banner("b", "Second") + "]");
        user.setEmail("Jane@Acme.com");
        StepVerifier.create(service.getBanners())
                .assertNext(banners ->
                        assertThat(banners).extracting(BannerDTO::getKey).containsExactly("a"))
                .verifyComplete();
        user.setEmail("jane@acme.com");

        // When
        Mono<List<BannerDTO>> result = service.getBanners();

        // Then
        StepVerifier.create(result)
                .assertNext(banners ->
                        assertThat(banners).extracting(BannerDTO::getKey).containsExactly("a"))
                .verifyComplete();
        assertThat(server.getRequestCount()).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "javascript:alert(1)",
                "JAVASCRIPT:alert(1)",
                " javascript:alert(1)",
                "data:text/html,<script>alert(1)</script>",
                "/applications",
                "//example.com/x",
                "mailto:a@example.com",
                "https:///no-host",
                ""
            })
    void should_dropCtaUrlAndKeepBanner_when_ctaUrlIsNotAbsoluteHttpOrHttps(String ctaUrl) throws Exception {
        // Given
        enqueueBanners("[" + bannerWithCtaUrl("a", ctaUrl) + "]");

        // When
        Mono<List<BannerDTO>> result = service.getBanners();

        // Then
        StepVerifier.create(result)
                .assertNext(banners -> {
                    assertThat(banners).hasSize(1);
                    BannerDTO banner = banners.get(0);
                    assertThat(banner.getKey()).isEqualTo("a");
                    assertThat(banner.getCtaLabel()).isEqualTo("Open");
                    assertThat(banner.getCtaUrl()).isNull();
                })
                .verifyComplete();
    }

    @ParameterizedTest
    @ValueSource(strings = {"https://example.com/a?b=c", "HTTPS://example.com", "http://example.com:8080/x"})
    void should_keepCtaUrl_when_ctaUrlIsAbsoluteHttpOrHttps(String ctaUrl) throws Exception {
        // Given
        enqueueBanners("[" + bannerWithCtaUrl("a", ctaUrl) + "]");

        // When
        Mono<List<BannerDTO>> result = service.getBanners();

        // Then
        StepVerifier.create(result)
                .assertNext(banners ->
                        assertThat(banners).extracting(BannerDTO::getCtaUrl).containsExactly(ctaUrl))
                .verifyComplete();
    }

    static Stream<Arguments> failingResponses() {
        return Stream.of(
                Arguments.of(Named.of("status 429", new MockResponse().setResponseCode(429))),
                Arguments.of(Named.of("status 500", new MockResponse().setResponseCode(500))),
                Arguments.of(Named.of(
                        "body not json",
                        new MockResponse().setBody("not json").addHeader("Content-Type", "application/json"))),
                Arguments.of(Named.of(
                        "data null",
                        new MockResponse().setBody("{\"data\":null}").addHeader("Content-Type", "application/json"))),
                Arguments.of(Named.of("empty body", new MockResponse().addHeader("Content-Type", "application/json"))));
    }

    @ParameterizedTest
    @MethodSource("failingResponses")
    void should_returnStaleList_when_cloudServicesFails(MockResponse failingResponse) {
        // Given
        enqueueBanners("[" + banner("a", "First") + "]");
        server.enqueue(failingResponse);
        StepVerifier.create(service.getBanners()).expectNextCount(1).verifyComplete();
        clock.advance(Duration.ofMinutes(16));

        // When
        Mono<List<BannerDTO>> result = service.getBanners();

        // Then
        StepVerifier.create(result)
                .assertNext(banners ->
                        assertThat(banners).extracting(BannerDTO::getKey).containsExactly("a"))
                .verifyComplete();
        assertThat(server.getRequestCount()).isEqualTo(2);
    }

    @Test
    void should_returnStaleList_when_cloudServicesTimesOut() {
        // Given
        // Warm the HTTP client with the default timeout, so a cold start cannot time out the priming call.
        enqueueBanners("[]");
        StepVerifier.create(service.getBanners()).expectNextCount(1).verifyComplete();
        service = newService(Duration.ofMillis(200));
        enqueueBanners("[" + banner("a", "First") + "]");
        server.enqueue(new MockResponse()
                .setBody("{\"data\":[" + banner("b", "Late") + "]}")
                .addHeader("Content-Type", "application/json")
                .setHeadersDelay(2, TimeUnit.SECONDS));
        StepVerifier.create(service.getBanners())
                .assertNext(banners ->
                        assertThat(banners).extracting(BannerDTO::getKey).containsExactly("a"))
                .verifyComplete();
        clock.advance(Duration.ofMinutes(16));

        // When
        Mono<List<BannerDTO>> result = service.getBanners();

        // Then
        StepVerifier.create(result)
                .assertNext(banners ->
                        assertThat(banners).extracting(BannerDTO::getKey).containsExactly("a"))
                .verifyComplete();
    }

    @Test
    void should_returnEmptyList_when_cloudServicesFailsAndNothingIsCached() {
        // Given
        server.enqueue(new MockResponse().setResponseCode(500));

        // When
        Mono<List<BannerDTO>> result = service.getBanners();

        // Then
        StepVerifier.create(result)
                .assertNext(banners -> assertThat(banners).isEmpty())
                .verifyComplete();
        assertThat(server.getRequestCount()).isEqualTo(1);
    }

    @Test
    void should_returnEmptyList_when_staleListIsOneHourOld() {
        // Given
        enqueueBanners("[" + banner("a", "First") + "]");
        server.enqueue(new MockResponse().setResponseCode(500));
        StepVerifier.create(service.getBanners()).expectNextCount(1).verifyComplete();
        clock.advance(Duration.ofMinutes(60));

        // When
        Mono<List<BannerDTO>> result = service.getBanners();

        // Then
        StepVerifier.create(result)
                .assertNext(banners -> assertThat(banners).isEmpty())
                .verifyComplete();
        assertThat(server.getRequestCount()).isEqualTo(2);
    }

    @Test
    void should_notCallCloudServices_when_pausedAfterFailure() {
        // Given
        server.enqueue(new MockResponse().setResponseCode(500));
        enqueueBanners("[" + banner("a", "First") + "]");
        StepVerifier.create(service.getBanners()).expectNextCount(1).verifyComplete();
        clock.advance(Duration.ofMinutes(4));
        User otherUser = new User();
        otherUser.setEmail("john@acme.com");
        otherUser.setOrganizationId("org-1");
        when(sessionUserService.getCurrentUser()).thenReturn(Mono.just(otherUser));
        when(userUtils.isSuperUser(otherUser)).thenReturn(Mono.just(false));

        // When
        Mono<List<BannerDTO>> result = service.getBanners();

        // Then
        StepVerifier.create(result)
                .assertNext(banners -> assertThat(banners).isEmpty())
                .verifyComplete();
        assertThat(server.getRequestCount()).isEqualTo(1);
    }

    @Test
    void should_callCloudServicesAgain_when_fiveMinutesHavePassedSinceFailure() {
        // Given
        server.enqueue(new MockResponse().setResponseCode(500));
        enqueueBanners("[" + banner("a", "First") + "]");
        StepVerifier.create(service.getBanners()).expectNextCount(1).verifyComplete();
        clock.advance(Duration.ofMinutes(5));

        // When
        Mono<List<BannerDTO>> result = service.getBanners();

        // Then
        StepVerifier.create(result)
                .assertNext(banners ->
                        assertThat(banners).extracting(BannerDTO::getKey).containsExactly("a"))
                .verifyComplete();
        assertThat(server.getRequestCount()).isEqualTo(2);
    }

    @Test
    void should_dropBanner_when_dataContainsNullItem() {
        // Given
        enqueueBanners("[null," + banner("a", "Kept") + "]");

        // When
        Mono<List<BannerDTO>> result = service.getBanners();

        // Then
        StepVerifier.create(result)
                .assertNext(banners ->
                        assertThat(banners).extracting(BannerDTO::getKey).containsExactly("a"))
                .verifyComplete();
    }

    static Stream<Arguments> failingRequestSteps() {
        return Stream.of(
                Arguments.of(Named.of("instance ID errors", "instanceIdError")),
                Arguments.of(Named.of("instance ID is empty", "instanceIdEmpty")),
                Arguments.of(Named.of("super-user check errors", "superUserError")),
                Arguments.of(Named.of("super-user check is empty", "superUserEmpty")));
    }

    @ParameterizedTest
    @MethodSource("failingRequestSteps")
    void should_returnEmptyListWithoutPausing_when_buildingRequestFails(String failingStep) {
        // Given
        switch (failingStep) {
            case "instanceIdError" ->
                when(configService.getInstanceId()).thenReturn(Mono.error(new IllegalStateException("no instance ID")));
            case "instanceIdEmpty" -> when(configService.getInstanceId()).thenReturn(Mono.empty());
            case "superUserError" ->
                when(userUtils.isSuperUser(user)).thenReturn(Mono.error(new IllegalStateException("no role")));
            case "superUserEmpty" -> when(userUtils.isSuperUser(user)).thenReturn(Mono.empty());
            default -> throw new IllegalArgumentException(failingStep);
        }
        StepVerifier.create(service.getBanners())
                .assertNext(banners -> assertThat(banners).isEmpty())
                .verifyComplete();
        when(configService.getInstanceId()).thenReturn(Mono.just("instance-1"));
        switchToOtherUser();
        enqueueBanners("[" + banner("a", "First") + "]");

        // When
        Mono<List<BannerDTO>> result = service.getBanners();

        // Then
        StepVerifier.create(result)
                .assertNext(banners ->
                        assertThat(banners).extracting(BannerDTO::getKey).containsExactly("a"))
                .verifyComplete();
        assertThat(server.getRequestCount()).isEqualTo(1);
    }

    @Test
    void should_returnStaleListWithoutPausing_when_buildingRequestFailsWithStaleEntry() {
        // Given
        enqueueBanners("[" + banner("a", "First") + "]");
        StepVerifier.create(service.getBanners()).expectNextCount(1).verifyComplete();
        clock.advance(Duration.ofMinutes(16));
        when(configService.getInstanceId()).thenReturn(Mono.error(new IllegalStateException("no instance ID")));

        // When
        Mono<List<BannerDTO>> result = service.getBanners();

        // Then
        StepVerifier.create(result)
                .assertNext(banners ->
                        assertThat(banners).extracting(BannerDTO::getKey).containsExactly("a"))
                .verifyComplete();
        when(configService.getInstanceId()).thenReturn(Mono.just("instance-1"));
        switchToOtherUser();
        enqueueBanners("[" + banner("b", "Second") + "]");
        StepVerifier.create(service.getBanners())
                .assertNext(banners ->
                        assertThat(banners).extracting(BannerDTO::getKey).containsExactly("b"))
                .verifyComplete();
        assertThat(server.getRequestCount()).isEqualTo(2);
    }

    @ParameterizedTest
    @ValueSource(ints = {400, 422})
    void should_returnEmptyListWithoutPausing_when_cloudServicesRejectsRequest(int status) {
        // Given
        server.enqueue(new MockResponse().setResponseCode(status));

        // When
        Mono<List<BannerDTO>> result = service.getBanners();

        // Then
        StepVerifier.create(result)
                .assertNext(banners -> assertThat(banners).isEmpty())
                .verifyComplete();
        switchToOtherUser();
        enqueueBanners("[" + banner("a", "First") + "]");
        StepVerifier.create(service.getBanners())
                .assertNext(banners ->
                        assertThat(banners).extracting(BannerDTO::getKey).containsExactly("a"))
                .verifyComplete();
        assertThat(server.getRequestCount()).isEqualTo(2);
    }

    @ParameterizedTest
    @ValueSource(ints = {400, 422})
    void should_notCallCloudServices_when_sameUserAsksWithinFifteenMinutesOfRejection(int status) {
        // Given
        server.enqueue(new MockResponse().setResponseCode(status));
        enqueueBanners("[" + banner("a", "First") + "]");
        StepVerifier.create(service.getBanners())
                .assertNext(banners -> assertThat(banners).isEmpty())
                .verifyComplete();
        clock.advance(Duration.ofMinutes(14));

        // When
        Mono<List<BannerDTO>> result = service.getBanners();

        // Then
        StepVerifier.create(result)
                .assertNext(banners -> assertThat(banners).isEmpty())
                .verifyComplete();
        assertThat(server.getRequestCount()).isEqualTo(1);
    }

    @Test
    void should_callCloudServicesAgain_when_rejectionIsFifteenMinutesOld() {
        // Given
        server.enqueue(new MockResponse().setResponseCode(400));
        enqueueBanners("[" + banner("a", "First") + "]");
        StepVerifier.create(service.getBanners())
                .assertNext(banners -> assertThat(banners).isEmpty())
                .verifyComplete();
        clock.advance(Duration.ofMinutes(15));

        // When
        Mono<List<BannerDTO>> result = service.getBanners();

        // Then
        StepVerifier.create(result)
                .assertNext(banners ->
                        assertThat(banners).extracting(BannerDTO::getKey).containsExactly("a"))
                .verifyComplete();
        assertThat(server.getRequestCount()).isEqualTo(2);
    }

    @Test
    void should_returnEmptyListWithoutCalling_when_staleListIsOneHourOldWithinRejection() {
        // Given
        enqueueBanners("[" + banner("a", "First") + "]");
        server.enqueue(new MockResponse().setResponseCode(400));
        enqueueBanners("[" + banner("b", "Second") + "]");
        StepVerifier.create(service.getBanners()).expectNextCount(1).verifyComplete();
        clock.advance(Duration.ofMinutes(50));
        StepVerifier.create(service.getBanners())
                .assertNext(banners ->
                        assertThat(banners).extracting(BannerDTO::getKey).containsExactly("a"))
                .verifyComplete();
        clock.advance(Duration.ofMinutes(11));

        // When
        Mono<List<BannerDTO>> result = service.getBanners();

        // Then
        StepVerifier.create(result)
                .assertNext(banners -> assertThat(banners).isEmpty())
                .verifyComplete();
        assertThat(server.getRequestCount()).isEqualTo(2);
    }

    @Test
    void should_returnStaleListWithoutCalling_when_withinRejection() {
        // Given
        enqueueBanners("[" + banner("a", "First") + "]");
        server.enqueue(new MockResponse().setResponseCode(400));
        enqueueBanners("[" + banner("b", "Second") + "]");
        StepVerifier.create(service.getBanners()).expectNextCount(1).verifyComplete();
        clock.advance(Duration.ofMinutes(16));
        StepVerifier.create(service.getBanners())
                .assertNext(banners ->
                        assertThat(banners).extracting(BannerDTO::getKey).containsExactly("a"))
                .verifyComplete();
        clock.advance(Duration.ofMinutes(4));

        // When
        Mono<List<BannerDTO>> result = service.getBanners();

        // Then
        StepVerifier.create(result)
                .assertNext(banners ->
                        assertThat(banners).extracting(BannerDTO::getKey).containsExactly("a"))
                .verifyComplete();
        assertThat(server.getRequestCount()).isEqualTo(2);
    }

    @Test
    void should_pause_when_cloudServicesAnswers404() {
        // Given
        server.enqueue(new MockResponse().setResponseCode(404));
        enqueueBanners("[" + banner("a", "First") + "]");

        // When
        Mono<List<BannerDTO>> result = service.getBanners();

        // Then
        StepVerifier.create(result)
                .assertNext(banners -> assertThat(banners).isEmpty())
                .verifyComplete();
        switchToOtherUser();
        StepVerifier.create(service.getBanners())
                .assertNext(banners -> assertThat(banners).isEmpty())
                .verifyComplete();
        assertThat(server.getRequestCount()).isEqualTo(1);
    }

    @Test
    void should_returnEmptyListAndPause_when_cloudServicesIsUnreachable() throws IOException {
        // Given
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        when(cloudServicesConfig.getBaseUrl()).thenReturn("http://localhost:" + closedPort);

        // When
        Mono<List<BannerDTO>> result = service.getBanners();

        // Then
        StepVerifier.create(result)
                .assertNext(banners -> assertThat(banners).isEmpty())
                .verifyComplete();
        when(cloudServicesConfig.getBaseUrl()).thenReturn("http://localhost:" + server.getPort());
        switchToOtherUser();
        enqueueBanners("[" + banner("a", "First") + "]");
        StepVerifier.create(service.getBanners())
                .assertNext(banners -> assertThat(banners).isEmpty())
                .verifyComplete();
        assertThat(server.getRequestCount()).isZero();
    }

    @Test
    void should_returnOwnStaleListWithoutCalling_when_anotherUsersFailureStartedPause() {
        // Given
        enqueueBanners("[" + banner("a", "First") + "]");
        server.enqueue(new MockResponse().setResponseCode(500));
        StepVerifier.create(service.getBanners()).expectNextCount(1).verifyComplete();
        clock.advance(Duration.ofMinutes(16));
        switchToOtherUser();
        StepVerifier.create(service.getBanners())
                .assertNext(banners -> assertThat(banners).isEmpty())
                .verifyComplete();
        when(sessionUserService.getCurrentUser()).thenReturn(Mono.just(user));

        // When
        Mono<List<BannerDTO>> result = service.getBanners();

        // Then
        StepVerifier.create(result)
                .assertNext(banners ->
                        assertThat(banners).extracting(BannerDTO::getKey).containsExactly("a"))
                .verifyComplete();
        assertThat(server.getRequestCount()).isEqualTo(2);
    }

    @Test
    void should_sendRequestWithoutEmail_when_userHasNoEmail() throws Exception {
        // Given
        user.setEmail(null);
        enqueueBanners("[" + banner("a", "First") + "]");

        // When
        Mono<List<BannerDTO>> result = service.getBanners();

        // Then
        StepVerifier.create(result)
                .assertNext(banners ->
                        assertThat(banners).extracting(BannerDTO::getKey).containsExactly("a"))
                .verifyComplete();
        JsonNode body = takeRequestBody();
        assertThat(body.get("user").has("email")).isFalse();
        assertThat(body.get("user").get("role").asText()).isEqualTo("USER");
    }

    @Test
    void should_returnEmptyList_when_currentUserIsEmpty() {
        // Given
        when(sessionUserService.getCurrentUser()).thenReturn(Mono.empty());

        // When
        Mono<List<BannerDTO>> result = service.getBanners();

        // Then
        StepVerifier.create(result)
                .assertNext(banners -> assertThat(banners).isEmpty())
                .verifyComplete();
        assertThat(server.getRequestCount()).isZero();
    }

    @Test
    void should_returnEmptyList_when_currentUserLookupErrors() {
        // Given
        when(sessionUserService.getCurrentUser())
                .thenReturn(Mono.error(new IllegalStateException("no authentication")));

        // When
        Mono<List<BannerDTO>> result = service.getBanners();

        // Then
        StepVerifier.create(result)
                .assertNext(banners -> assertThat(banners).isEmpty())
                .verifyComplete();
        assertThat(server.getRequestCount()).isZero();
    }

    @Test
    void should_returnEmptyListWithoutCalling_when_pauseStartsWhileRequestIsBuilding() {
        // Given
        Sinks.Empty<Void> releaseBuild = Sinks.empty();
        service = newServiceHoldingFirstBuild(releaseBuild);
        AtomicBoolean heldCallDone = new AtomicBoolean();
        StepVerifier heldCall = StepVerifier.create(service.getBanners().doOnTerminate(() -> heldCallDone.set(true)))
                .assertNext(banners -> assertThat(banners).isEmpty())
                .expectComplete()
                .verifyLater();
        switchToOtherUser();
        server.enqueue(new MockResponse().setResponseCode(500));
        enqueueBanners("[" + banner("a", "First") + "]");
        StepVerifier.create(service.getBanners())
                .assertNext(banners -> assertThat(banners).isEmpty())
                .expectComplete()
                .verify(Duration.ofSeconds(5));
        assertThat(heldCallDone).isFalse();

        // When
        releaseBuild.tryEmitEmpty();

        // Then
        heldCall.verify(Duration.ofSeconds(5));
        assertThat(server.getRequestCount()).isEqualTo(1);
    }

    @Test
    void should_returnListCachedByOverlappingCall_when_inFlightCallForSameKeyFails() throws InterruptedException {
        // Given
        CountDownLatch firstCallArrived = new CountDownLatch(1);
        CountDownLatch releaseFirstCall = new CountDownLatch(1);
        AtomicInteger callCount = new AtomicInteger();
        server.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) throws InterruptedException {
                if (callCount.getAndIncrement() == 0) {
                    firstCallArrived.countDown();
                    releaseFirstCall.await(10, TimeUnit.SECONDS);
                    return new MockResponse().setResponseCode(500);
                }
                return bannersResponse("[" + banner("b", "Second") + "]");
            }
        });
        service = newService(Duration.ofSeconds(10));
        AtomicBoolean inFlightCallDone = new AtomicBoolean();
        StepVerifier inFlightCall = StepVerifier.create(
                        service.getBanners().doOnTerminate(() -> inFlightCallDone.set(true)))
                .assertNext(banners ->
                        assertThat(banners).extracting(BannerDTO::getKey).containsExactly("b"))
                .expectComplete()
                .verifyLater();
        assertThat(firstCallArrived.await(10, TimeUnit.SECONDS)).isTrue();
        StepVerifier.create(service.getBanners())
                .assertNext(banners ->
                        assertThat(banners).extracting(BannerDTO::getKey).containsExactly("b"))
                .expectComplete()
                .verify(Duration.ofSeconds(5));
        assertThat(inFlightCallDone).isFalse();

        // When
        releaseFirstCall.countDown();

        // Then
        inFlightCall.verify(Duration.ofSeconds(5));
        assertThat(server.getRequestCount()).isEqualTo(2);
    }

    @Test
    void should_returnListCachedDuringBuildWithoutCalling_when_sameKeyWasFetchedMeanwhile() {
        // Given
        Sinks.Empty<Void> releaseBuild = Sinks.empty();
        service = newServiceHoldingFirstBuild(releaseBuild);
        AtomicBoolean heldCallDone = new AtomicBoolean();
        StepVerifier heldCall = StepVerifier.create(service.getBanners().doOnTerminate(() -> heldCallDone.set(true)))
                .assertNext(banners ->
                        assertThat(banners).extracting(BannerDTO::getKey).containsExactly("b"))
                .expectComplete()
                .verifyLater();
        enqueueBanners("[" + banner("b", "Second") + "]");
        enqueueBanners("[" + banner("c", "Third") + "]");
        StepVerifier.create(service.getBanners())
                .assertNext(banners ->
                        assertThat(banners).extracting(BannerDTO::getKey).containsExactly("b"))
                .expectComplete()
                .verify(Duration.ofSeconds(5));
        assertThat(heldCallDone).isFalse();

        // When
        releaseBuild.tryEmitEmpty();

        // Then
        heldCall.verify(Duration.ofSeconds(5));
        assertThat(server.getRequestCount()).isEqualTo(1);
    }

    @ParameterizedTest
    @NullAndEmptySource
    void should_returnEmptyListWithoutCallingOrPausing_when_organizationIdIsBlank(String organizationId) {
        // Given
        user.setOrganizationId(organizationId);
        enqueueBanners("[" + banner("a", "First") + "]");

        // When
        Mono<List<BannerDTO>> result = service.getBanners();

        // Then
        StepVerifier.create(result)
                .assertNext(banners -> assertThat(banners).isEmpty())
                .verifyComplete();
        assertThat(server.getRequestCount()).isZero();
        switchToOtherUser();
        StepVerifier.create(service.getBanners())
                .assertNext(banners ->
                        assertThat(banners).extracting(BannerDTO::getKey).containsExactly("a"))
                .verifyComplete();
        assertThat(server.getRequestCount()).isEqualTo(1);
    }

    private static final class MutableClock extends Clock {

        private volatile Instant now;

        MutableClock(Instant start) {
            this.now = start;
        }

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    private static String banner(String key, String title) {
        return "{\"key\":\"" + key + "\",\"title\":\"" + title + "\",\"body\":\"Body\",\"tone\":\"INFO\","
                + "\"icon\":\"bell\",\"ctaLabel\":\"Open\",\"ctaUrl\":\"https://example.com\","
                + "\"dismissMode\":\"UNTIL_NEXT_LOAD\"}";
    }

    private static String bannerWithCtaUrl(String key, String ctaUrl) throws Exception {
        return "{\"key\":\"" + key + "\",\"title\":\"Title\",\"ctaLabel\":\"Open\",\"ctaUrl\":"
                + OBJECT_MAPPER.writeValueAsString(ctaUrl) + "}";
    }
}
