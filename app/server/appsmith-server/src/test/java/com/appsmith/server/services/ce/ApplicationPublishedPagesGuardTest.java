package com.appsmith.server.services.ce;

import com.appsmith.server.applications.base.ApplicationService;
import com.appsmith.server.domains.Application;
import com.appsmith.server.domains.ApplicationPage;
import com.appsmith.server.domains.NewPage;
import com.appsmith.server.domains.User;
import com.appsmith.server.domains.Workspace;
import com.appsmith.server.dtos.PageDTO;
import com.appsmith.server.helpers.ce.bridge.Bridge;
import com.appsmith.server.repositories.ApplicationRepository;
import com.appsmith.server.repositories.UserRepository;
import com.appsmith.server.services.ApplicationPageService;
import com.appsmith.server.services.WorkspaceService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.web.reactive.context.ReactiveWebApplicationContext;
import org.springframework.data.mongodb.core.ReactiveMongoOperations;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.data.mongodb.core.query.Criteria.where;
import static org.springframework.security.test.web.reactive.server.SecurityMockServerConfigurers.csrf;
import static org.springframework.security.test.web.reactive.server.SecurityMockServerConfigurers.mockAuthentication;
import static org.springframework.security.test.web.reactive.server.SecurityMockServerConfigurers.springSecurity;

/**
 * The published page list belongs to publish. An application update must leave the stored list
 * as it is, and publish must archive only pages of the application being published.
 */
@SpringBootTest
class ApplicationPublishedPagesGuardTest {

    private static final String OWNER_EMAIL = "api_user";
    private static final String OTHER_USER_EMAIL = "usertest@usertest.com";

    @Autowired
    private ReactiveWebApplicationContext context;

    @Autowired
    private ApplicationService applicationService;

    @Autowired
    private ApplicationPageService applicationPageService;

    @Autowired
    private ApplicationRepository applicationRepository;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private WorkspaceService workspaceService;

    @Autowired
    private ReactiveMongoOperations mongoOperations;

    private final List<Fixture> fixtures = new ArrayList<>();
    private WebTestClient webTestClient;
    private User owner;
    private User otherUser;

    @BeforeEach
    void setUp() {
        webTestClient = WebTestClient.bindToApplicationContext(context)
                .apply(springSecurity())
                .build();
        owner = userRepository.findByEmail(OWNER_EMAIL).block();
        otherUser = userRepository.findByEmail(OTHER_USER_EMAIL).block();
    }

    @AfterEach
    void tearDown() {
        fixtures.forEach(fixture -> runAs(
                        applicationPageService
                                .deleteApplication(fixture.applicationId())
                                .then(workspaceService.archiveById(fixture.workspaceId())),
                        fixture.owner())
                .block());
        fixtures.clear();
    }

    @Test
    @DisplayName("GHSA-9g9h-9cm3-7qj5")
    void should_keepStoredPublishedPages_when_updateBodyContainsPublishedPages() {
        // Given
        Fixture applicationA = createPublishedApplication(owner);
        Fixture applicationB = createPublishedApplication(otherUser);
        List<String> storedPublishedPageIds = publishedPageIds(applicationA.applicationId());
        String renamed = unique("renamed-with-published-pages");

        // When
        authenticatedClient(owner)
                .put()
                .uri("/api/v1/applications/{id}", applicationA.applicationId())
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of(
                        "name",
                        renamed,
                        "publishedPages",
                        List.of(Map.of("id", applicationA.pageId()), Map.of("id", applicationB.pageId()))))
                .exchange()
                .expectStatus()
                .isOk();

        // Then
        Application stored = storedApplication(applicationA.applicationId());
        assertThat(stored.getName()).isEqualTo(renamed);
        assertThat(publishedPageIds(stored)).isEqualTo(storedPublishedPageIds);
        assertThat(storedPage(applicationB.pageId()).getDeletedAt()).isNull();
    }

    @Test
    @DisplayName("GHSA-9g9h-9cm3-7qj5")
    void should_keepStoredPublishedPages_when_applicationServiceUpdateContainsPublishedPages() {
        // Given
        Fixture applicationA = createPublishedApplication(owner);
        Fixture applicationB = createPublishedApplication(otherUser);
        List<String> storedPublishedPageIds = publishedPageIds(applicationA.applicationId());

        Application update = new Application();
        ApplicationPage foreignPage = new ApplicationPage();
        foreignPage.setId(applicationB.pageId());
        update.setPublishedPages(List.of(foreignPage));

        // When
        StepVerifier.create(runAs(applicationService.update(applicationA.applicationId(), update), owner))
                .assertNext(updated -> assertThat(updated.getId()).isEqualTo(applicationA.applicationId()))
                .verifyComplete();

        // Then
        assertThat(publishedPageIds(applicationA.applicationId())).isEqualTo(storedPublishedPageIds);
        assertThat(storedPage(applicationB.pageId()).getDeletedAt()).isNull();
    }

    @Test
    @DisplayName("GHSA-9g9h-9cm3-7qj5")
    void should_leaveOtherApplicationPagesIntact_when_publishArchivesStoredPublishedPages() {
        // Given
        Fixture applicationA = createPublishedApplication(owner);
        Fixture applicationB = createPublishedApplication(otherUser);
        plantPublishedPages(applicationA.applicationId(), List.of(applicationA.pageId(), applicationB.pageId()));

        // When
        StepVerifier.create(runAs(applicationPageService.publish(applicationA.applicationId(), true), owner))
                .assertNext(published -> assertThat(published.getId()).isEqualTo(applicationA.applicationId()))
                .verifyComplete();

        // Then
        NewPage otherUsersPage = storedPage(applicationB.pageId());
        assertThat(otherUsersPage.getDeletedAt()).isNull();
        assertThat(storedPage(applicationA.pageId()).getDeletedAt()).isNull();
        assertThat(publishedPageIds(applicationA.applicationId())).containsExactly(applicationA.pageId());
    }

    @Test
    void should_archiveOwnDeletedPage_when_publishFollowsEditModeDelete() {
        // Given
        Fixture applicationA = createPublishedApplication(owner);
        String extraPageId = createAndPublishExtraPage(applicationA);
        runAs(applicationPageService.deleteUnpublishedPage(extraPageId), owner).block();

        // When
        StepVerifier.create(runAs(applicationPageService.publish(applicationA.applicationId(), true), owner))
                .assertNext(published -> assertThat(published.getId()).isEqualTo(applicationA.applicationId()))
                .verifyComplete();

        // Then
        assertThat(storedPage(extraPageId).getDeletedAt()).isNotNull();
        assertThat(storedPage(applicationA.pageId()).getDeletedAt()).isNull();
        assertThat(publishedPageIds(applicationA.applicationId())).containsExactly(applicationA.pageId());
    }

    private Fixture createPublishedApplication(User applicationOwner) {
        Workspace workspace = new Workspace();
        workspace.setName(unique("published-pages-workspace"));
        Workspace createdWorkspace = workspaceService
                .create(workspace, applicationOwner, Boolean.FALSE)
                .block();

        Application application = new Application();
        application.setName(unique("published-pages-application"));
        Application createdApplication = runAs(
                        applicationPageService.createApplication(application, createdWorkspace.getId()),
                        applicationOwner)
                .block();

        Fixture fixture = new Fixture(
                createdWorkspace.getId(),
                createdApplication.getId(),
                createdApplication.getPages().get(0).getId(),
                applicationOwner);
        fixtures.add(fixture);
        return fixture;
    }

    private String createAndPublishExtraPage(Fixture fixture) {
        PageDTO page = new PageDTO();
        page.setApplicationId(fixture.applicationId());
        page.setName(unique("extra-page"));
        PageDTO createdPage =
                runAs(applicationPageService.createPage(page), fixture.owner()).block();
        runAs(applicationPageService.publish(fixture.applicationId(), true), fixture.owner())
                .block();
        return createdPage.getId();
    }

    private void plantPublishedPages(String applicationId, List<String> pageIds) {
        List<ApplicationPage> planted = pageIds.stream()
                .map(pageId -> {
                    ApplicationPage page = new ApplicationPage();
                    page.setId(pageId);
                    return page;
                })
                .toList();
        applicationRepository
                .updateByIdWithoutPermissionCheck(
                        applicationId, Bridge.update().set(Application.Fields.publishedPages, planted))
                .block();
        assertThat(publishedPageIds(applicationId)).containsExactlyElementsOf(pageIds);
    }

    private Application storedApplication(String applicationId) {
        return applicationRepository.findById(applicationId).block();
    }

    private List<String> publishedPageIds(String applicationId) {
        return publishedPageIds(storedApplication(applicationId));
    }

    private List<String> publishedPageIds(Application application) {
        return application.getPublishedPages().stream()
                .map(ApplicationPage::getId)
                .toList();
    }

    private NewPage storedPage(String pageId) {
        return mongoOperations
                .findOne(new Query(where("id").is(pageId)), NewPage.class)
                .block();
    }

    private WebTestClient authenticatedClient(User user) {
        UsernamePasswordAuthenticationToken authentication =
                new UsernamePasswordAuthenticationToken(user, "password", user.getAuthorities());
        return webTestClient.mutateWith(mockAuthentication(authentication)).mutateWith(csrf());
    }

    private <T> Mono<T> runAs(Mono<T> publisher, User user) {
        return publisher.contextWrite(securityContext -> {
            SecurityContext context = new SecurityContextImpl(
                    new UsernamePasswordAuthenticationToken(user, "password", user.getAuthorities()));
            return securityContext.put(SecurityContext.class, Mono.just(context));
        });
    }

    private String unique(String prefix) {
        return prefix + "-" + UUID.randomUUID();
    }

    private record Fixture(String workspaceId, String applicationId, String pageId, User owner) {}
}
