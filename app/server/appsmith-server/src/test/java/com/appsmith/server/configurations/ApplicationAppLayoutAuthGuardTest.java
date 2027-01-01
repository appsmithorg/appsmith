package com.appsmith.server.configurations;

import com.appsmith.server.acl.AclPermission;
import com.appsmith.server.applications.base.ApplicationService;
import com.appsmith.server.constants.FieldName;
import com.appsmith.server.domains.Application;
import com.appsmith.server.domains.ApplicationDetail;
import com.appsmith.server.domains.GitArtifactMetadata;
import com.appsmith.server.domains.PermissionGroup;
import com.appsmith.server.domains.User;
import com.appsmith.server.domains.Workspace;
import com.appsmith.server.exceptions.AppsmithError;
import com.appsmith.server.exceptions.AppsmithErrorCode;
import com.appsmith.server.repositories.ApplicationRepository;
import com.appsmith.server.repositories.PermissionGroupRepository;
import com.appsmith.server.repositories.UserRepository;
import com.appsmith.server.services.ApplicationPageService;
import com.appsmith.server.services.PermissionGroupService;
import com.appsmith.server.services.WorkspaceService;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.boot.web.reactive.context.ReactiveWebApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.verify;
import static org.springframework.security.test.web.reactive.server.SecurityMockServerConfigurers.csrf;
import static org.springframework.security.test.web.reactive.server.SecurityMockServerConfigurers.mockAuthentication;
import static org.springframework.security.test.web.reactive.server.SecurityMockServerConfigurers.springSecurity;

/**
 * {@code PUT /api/v1/applications/{id}/app-layout} sets the layout type of the edit version of one
 * application and nothing else. Each test sends the request through the full security chain and
 * then reads the stored application.
 *
 * <p>The route must:
 * <ul>
 *   <li>give the same answer for an application that does not exist and for one the user cannot edit;</li>
 *   <li>refuse a body that has any property other than {@code type};</li>
 *   <li>accept only an exact layout type name, and never repeat the submitted value;</li>
 *   <li>refuse an application that does not use the fixed layout.</li>
 * </ul>
 */
@SpringBootTest
class ApplicationAppLayoutAuthGuardTest {

    private static final String APP_LAYOUT_URI = "/api/v1/applications/{id}/app-layout";
    private static final String OWNER_EMAIL = "api_user";
    private static final String OTHER_USER_EMAIL = "usertest@usertest.com";

    @Autowired
    private ReactiveWebApplicationContext context;

    @Autowired
    private ApplicationService applicationService;

    @Autowired
    private ApplicationPageService applicationPageService;

    @SpyBean
    private ApplicationRepository applicationRepository;

    @Autowired
    private PermissionGroupRepository permissionGroupRepository;

    @Autowired
    private PermissionGroupService permissionGroupService;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private WorkspaceService workspaceService;

    private final List<String> applicationIds = new ArrayList<>();
    private final List<String> workspaceIds = new ArrayList<>();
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
        applicationIds.forEach(applicationId -> runAs(applicationPageService.deleteApplication(applicationId), owner)
                .block());
        workspaceIds.forEach(workspaceId ->
                runAs(workspaceService.archiveById(workspaceId), owner).block());
        applicationIds.clear();
        workspaceIds.clear();
    }

    @Test
    void should_returnNotFoundAndKeepLayout_when_userFromAnotherWorkspaceSetsLayout() {
        // Given: an application that the owner made. The other user has no role in its workspace.
        String applicationId = createApplication(createWorkspace());
        Application before = storedApplication(applicationId);

        // When
        WebTestClient.ResponseSpec response = putAppLayout(otherUser, applicationId, "{\"type\":\"TABLET\"}");

        // Then
        assertNoResourceFound(response, applicationId);
        assertThat(storedApplication(applicationId)).usingRecursiveComparison().isEqualTo(before);
    }

    @Test
    void should_returnNotFound_when_applicationDoesNotExist() {
        // Given: an id that no application has
        String missingApplicationId = new ObjectId().toHexString();

        // When
        WebTestClient.ResponseSpec response = putAppLayout(otherUser, missingApplicationId, "{\"type\":\"TABLET\"}");

        // Then: the answer has the same shape as for an application the user cannot edit
        assertNoResourceFound(response, missingApplicationId);
    }

    @Test
    void should_returnNotFoundAndKeepLayout_when_viewOnlyUserSetsLayout() {
        // Given: the other user can view the application and cannot edit it
        String workspaceId = createWorkspace();
        String applicationId = createApplication(workspaceId);
        assignWorkspaceRole(workspaceId, FieldName.VIEWER, otherUser);
        StepVerifier.create(
                        runAs(applicationService.findById(applicationId, AclPermission.READ_APPLICATIONS), otherUser))
                .assertNext(asViewer -> assertThat(asViewer.getUserPermissions())
                        .contains(AclPermission.READ_APPLICATIONS.getValue())
                        .doesNotContain(AclPermission.MANAGE_APPLICATIONS.getValue()))
                .verifyComplete();
        Application before = storedApplication(applicationId);

        // When
        WebTestClient.ResponseSpec response = putAppLayout(otherUser, applicationId, "{\"type\":\"TABLET\"}");

        // Then
        assertNoResourceFound(response, applicationId);
        assertThat(storedApplication(applicationId)).usingRecursiveComparison().isEqualTo(before);
    }

    @Test
    void should_changeOnlyUnpublishedLayoutType_when_ownerSetsLayout() {
        // Given: a published application whose edit version and published version both use DESKTOP
        String applicationId = createApplication(createWorkspace());
        Application before = storedApplication(applicationId);
        assertThat(before.getPublishedAppLayout().getType()).isEqualTo(Application.AppLayout.Type.DESKTOP);

        // When
        WebTestClient.ResponseSpec response = putAppLayout(owner, applicationId, "{\"type\":\"TABLET\"}");

        // Then: the answer holds the stored type only
        response.expectStatus()
                .isOk()
                .expectBody()
                .jsonPath("$.data.type")
                .isEqualTo("TABLET")
                .jsonPath("$.data.length()")
                .isEqualTo(1);
        Application after = storedApplication(applicationId);
        assertThat(after.getUnpublishedAppLayout().getType()).isEqualTo(Application.AppLayout.Type.TABLET);
        assertThat(after.getPublishedAppLayout().getType()).isEqualTo(Application.AppLayout.Type.DESKTOP);
        // Every other stored field is the same. This covers the name, the slug, the pages, the forking flag,
        // the workspace id, the policies, the Git data and the application detail. Each update also sets the
        // edit time and the editor.
        assertThat(after)
                .usingRecursiveComparison()
                .ignoringFields("unpublishedAppLayout", "lastEditedAt", "updatedAt", "modifiedBy")
                .isEqualTo(before);
    }

    @Test
    void should_sendUpdateThatHoldsLayoutOnly_when_ownerSetsLayout() {
        // Given: a stored application that has a name, pages, policies and Git data
        String applicationId = createApplication(createWorkspace());
        setGitData(applicationId, applicationId, "main");
        Application before = storedApplication(applicationId);
        assertThat(before.getName()).isNotNull();
        assertThat(before.getPages()).isNotEmpty();
        assertThat(before.getPolicies()).isNotEmpty();
        assertThat(before.getGitApplicationMetadata()).isNotNull();
        clearInvocations(applicationRepository);

        // When
        WebTestClient.ResponseSpec response = putAppLayout(owner, applicationId, "{\"type\":\"TABLET\"}");

        // Then: the repository gets one update object
        response.expectStatus().isOk();
        ArgumentCaptor<Application> updateCaptor = ArgumentCaptor.forClass(Application.class);
        verify(applicationRepository).updateById(eq(applicationId), updateCaptor.capture(), any());
        Application update = updateCaptor.getValue();
        assertThat(update.getName()).isNull();
        assertThat(update.getPages()).isNull();
        assertThat(update.getPolicies()).isNull();
        assertThat(update.getGitApplicationMetadata()).isNull();
        // The update object equals a new application that holds the layout only. On every update, the
        // service sets the editor and the edit time and clears the public flag, and the repository
        // clears the policies.
        Application expected = new Application();
        expected.setUnpublishedAppLayout(new Application.AppLayout(Application.AppLayout.Type.TABLET));
        expected.setIsPublic(null);
        expected.setPolicies(null);
        assertThat(update)
                .usingRecursiveComparison()
                .ignoringFields("modifiedBy", "lastEditedAt")
                .isEqualTo(expected);
    }

    @Test
    void should_storeLayoutType_when_applicationHasNoStoredLayout() {
        // Given: an application whose edit version has no layout
        String applicationId = createApplication(createWorkspace());
        Application stored = storedApplication(applicationId);
        stored.setUnpublishedAppLayout(null);
        applicationRepository.save(stored).block();
        assertThat(storedApplication(applicationId).getUnpublishedAppLayout()).isNull();

        // When
        WebTestClient.ResponseSpec response = putAppLayout(owner, applicationId, "{\"type\":\"TABLET\"}");

        // Then
        response.expectStatus().isOk().expectBody().jsonPath("$.data.type").isEqualTo("TABLET");
        assertThat(storedApplication(applicationId).getUnpublishedAppLayout().getType())
                .isEqualTo(Application.AppLayout.Type.TABLET);
    }

    @ParameterizedTest
    @EnumSource(Application.AppLayout.Type.class)
    void should_storeLayoutType_when_ownerSendsEachTypeName(Application.AppLayout.Type type) {
        // Given
        String applicationId = createApplication(createWorkspace());

        // When
        WebTestClient.ResponseSpec response = putAppLayout(owner, applicationId, "{\"type\":\"" + type.name() + "\"}");

        // Then
        response.expectStatus().isOk().expectBody().jsonPath("$.data.type").isEqualTo(type.name());
        assertThat(storedApplication(applicationId).getUnpublishedAppLayout().getType())
                .isEqualTo(type);
    }

    static Stream<Arguments> bodiesWithExtraProperty() {
        return Stream.of(
                Arguments.of("{\"type\":\"TABLET\",\"name\":\"extra-marker-4f1c\"}", "extra-marker-4f1c"),
                Arguments.of("{\"name\":\"extra-marker-4f1c\",\"type\":\"TABLET\"}", "extra-marker-4f1c"),
                Arguments.of("{\"type\":\"TABLET\",\"forkingEnabled\":true}", "forkingEnabled"),
                Arguments.of(
                        "{\"type\":\"TABLET\",\"gitApplicationMetadata\":{\"refName\":\"extra-marker-4f1c\"}}",
                        "gitApplicationMetadata"),
                Arguments.of("{\"type\":\"TABLET\",\"unpublishedAppLayout\":{\"type\":\"MOBILE\"}}", "MOBILE"));
    }

    @ParameterizedTest
    @MethodSource("bodiesWithExtraProperty")
    void should_returnBadRequestAndChangeNothing_when_bodyHasExtraProperty(String body, String textNotInAnswer) {
        // Given
        String applicationId = createApplication(createWorkspace());
        Application before = storedApplication(applicationId);

        // When
        WebTestClient.ResponseSpec response = putAppLayout(owner, applicationId, body);

        // Then: the message names neither the property nor its value
        response.expectStatus()
                .isBadRequest()
                .expectBody()
                .jsonPath("$.responseMeta.error.code")
                .isEqualTo(AppsmithErrorCode.GENERIC_BAD_REQUEST.getCode())
                .jsonPath("$.responseMeta.error.message")
                .isEqualTo(AppsmithError.GENERIC_BAD_REQUEST.getMessage("the request body has an unsupported property"))
                .consumeWith(result -> assertThat(new String(result.getResponseBody(), StandardCharsets.UTF_8))
                        .doesNotContain(textNotInAnswer));
        assertThat(storedApplication(applicationId)).usingRecursiveComparison().isEqualTo(before);
    }

    @ParameterizedTest
    @ValueSource(strings = {"[]", "\"TABLET\"", "null"})
    void should_returnBadRequestAndChangeNothing_when_bodyIsNotJsonObject(String body) {
        // Given
        String applicationId = createApplication(createWorkspace());
        Application before = storedApplication(applicationId);

        // When
        WebTestClient.ResponseSpec response = putAppLayout(owner, applicationId, body);

        // Then
        response.expectStatus().isBadRequest();
        assertThat(storedApplication(applicationId)).usingRecursiveComparison().isEqualTo(before);
    }

    static Stream<Arguments> bodiesWithInvalidType() {
        return Stream.of(
                Arguments.of("{\"type\":\"desktop\"}", "desktop"),
                Arguments.of("{\"type\":\"WIDE\"}", "WIDE"),
                Arguments.of("{\"type\":\" TABLET\"}", "TABLET"),
                Arguments.of("{\"type\":\"\"}", null),
                Arguments.of("{\"type\":\"   \"}", null),
                Arguments.of("{\"type\":null}", null),
                Arguments.of("{}", null),
                Arguments.of("{\"type\":742193}", "742193"),
                Arguments.of("{\"type\":true}", null),
                Arguments.of("{\"type\":{\"value\":\"TABLET\"}}", "TABLET"),
                Arguments.of("{\"type\":[\"TABLET\"]}", "TABLET"));
    }

    @ParameterizedTest
    @MethodSource("bodiesWithInvalidType")
    void should_returnInvalidParameterWithoutSubmittedValue_when_typeIsNotLayoutTypeName(
            String body, String textNotInAnswer) {
        // Given
        String applicationId = createApplication(createWorkspace());
        Application before = storedApplication(applicationId);

        // When
        WebTestClient.ResponseSpec response = putAppLayout(owner, applicationId, body);

        // Then: the message names the field only
        response.expectStatus()
                .isBadRequest()
                .expectBody()
                .jsonPath("$.responseMeta.error.code")
                .isEqualTo(AppsmithErrorCode.INVALID_PARAMETER.getCode())
                .jsonPath("$.responseMeta.error.message")
                .isEqualTo(AppsmithError.INVALID_PARAMETER.getMessage(FieldName.TYPE))
                .consumeWith(result -> {
                    if (textNotInAnswer != null) {
                        assertThat(new String(result.getResponseBody(), StandardCharsets.UTF_8))
                                .doesNotContain(textNotInAnswer);
                    }
                });
        assertThat(storedApplication(applicationId)).usingRecursiveComparison().isEqualTo(before);
    }

    @Test
    void should_returnUnsupportedOperationAndKeepLayout_when_applicationDoesNotUseFixedLayout() {
        // Given: an application whose positioning type is AUTO
        String applicationId = createApplication(createWorkspace());
        setPositioning(applicationId, new Application.AppPositioning(Application.AppPositioning.Type.AUTO));
        Application before = storedApplication(applicationId);

        // When
        WebTestClient.ResponseSpec response = putAppLayout(owner, applicationId, "{\"type\":\"TABLET\"}");

        // Then
        response.expectStatus()
                .isBadRequest()
                .expectBody()
                .jsonPath("$.responseMeta.error.code")
                .isEqualTo(AppsmithErrorCode.UNSUPPORTED_OPERATION.getCode())
                .jsonPath("$.responseMeta.error.message")
                .isEqualTo(AppsmithError.UNSUPPORTED_OPERATION.getMessage());
        assertThat(storedApplication(applicationId)).usingRecursiveComparison().isEqualTo(before);
    }

    static Stream<Arguments> positioningsThatCountAsFixed() {
        return Stream.of(
                Arguments.of("FIXED type", new Application.AppPositioning(Application.AppPositioning.Type.FIXED)),
                Arguments.of("no type", new Application.AppPositioning()),
                Arguments.of("no positioning", null));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("positioningsThatCountAsFixed")
    void should_storeLayoutType_when_applicationDetailCountsAsFixedLayout(
            String caseName, Application.AppPositioning positioning) {
        // Given: an application that has a detail, with a positioning that counts as the fixed layout
        String applicationId = createApplication(createWorkspace());
        setPositioning(applicationId, positioning);

        // When
        WebTestClient.ResponseSpec response = putAppLayout(owner, applicationId, "{\"type\":\"MOBILE\"}");

        // Then
        response.expectStatus().isOk().expectBody().jsonPath("$.data.type").isEqualTo("MOBILE");
        assertThat(storedApplication(applicationId).getUnpublishedAppLayout().getType())
                .isEqualTo(Application.AppLayout.Type.MOBILE);
    }

    @Test
    void should_changeOnlyCalledBranch_when_applicationIsGitConnected() {
        // Given: two applications that are two branches of one Git-connected application
        String workspaceId = createWorkspace();
        String baseApplicationId = createApplication(workspaceId);
        String branchApplicationId = createApplication(workspaceId);
        setGitData(baseApplicationId, baseApplicationId, "main");
        setGitData(branchApplicationId, baseApplicationId, "feature");
        Application baseBefore = storedApplication(baseApplicationId);
        Application branchBefore = storedApplication(branchApplicationId);

        // When: the request uses the id of the feature branch
        WebTestClient.ResponseSpec response = putAppLayout(owner, branchApplicationId, "{\"type\":\"TABLET\"}");

        // Then: the feature branch changes and the base branch does not
        response.expectStatus().isOk().expectBody().jsonPath("$.data.type").isEqualTo("TABLET");
        Application branchAfter = storedApplication(branchApplicationId);
        assertThat(branchAfter.getUnpublishedAppLayout().getType()).isEqualTo(Application.AppLayout.Type.TABLET);
        assertThat(branchAfter.getGitApplicationMetadata())
                .usingRecursiveComparison()
                .isEqualTo(branchBefore.getGitApplicationMetadata());
        assertThat(storedApplication(baseApplicationId))
                .usingRecursiveComparison()
                .isEqualTo(baseBefore);
    }

    private WebTestClient.ResponseSpec putAppLayout(User user, String applicationId, String jsonBody) {
        UsernamePasswordAuthenticationToken authentication =
                new UsernamePasswordAuthenticationToken(user, "password", user.getAuthorities());
        return webTestClient
                .mutateWith(mockAuthentication(authentication))
                .mutateWith(csrf())
                .put()
                .uri(APP_LAYOUT_URI, applicationId)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(jsonBody)
                .exchange();
    }

    /**
     * The answer for a missing application and for an application the user cannot edit. Both carry the
     * same status, code and message. The message holds the id from the request path.
     */
    private void assertNoResourceFound(WebTestClient.ResponseSpec response, String applicationId) {
        response.expectStatus()
                .isNotFound()
                .expectBody()
                .jsonPath("$.responseMeta.error.code")
                .isEqualTo(AppsmithErrorCode.ACL_NO_RESOURCE_FOUND.getCode())
                .jsonPath("$.responseMeta.error.message")
                .isEqualTo(AppsmithError.ACL_NO_RESOURCE_FOUND.getMessage(FieldName.APPLICATION, applicationId))
                .jsonPath("$.data")
                .doesNotExist();
    }

    private String createWorkspace() {
        Workspace workspace = new Workspace();
        workspace.setName(unique("app-layout-workspace"));
        String workspaceId =
                workspaceService.create(workspace, owner, Boolean.FALSE).block().getId();
        workspaceIds.add(workspaceId);
        return workspaceId;
    }

    /**
     * Creates and publishes an application as the owner. The edit version and the published version
     * both use the DESKTOP layout type.
     */
    private String createApplication(String workspaceId) {
        Application application = new Application();
        application.setName(unique("app-layout-application"));
        String applicationId = runAs(applicationPageService.createApplication(application, workspaceId), owner)
                .block()
                .getId();
        applicationIds.add(applicationId);
        runAs(applicationPageService.publish(applicationId, true), owner).block();

        Application stored = storedApplication(applicationId);
        stored.setUnpublishedAppLayout(new Application.AppLayout(Application.AppLayout.Type.DESKTOP));
        stored.setPublishedAppLayout(new Application.AppLayout(Application.AppLayout.Type.DESKTOP));
        applicationRepository.save(stored).block();
        return applicationId;
    }

    private void setPositioning(String applicationId, Application.AppPositioning positioning) {
        Application stored = storedApplication(applicationId);
        ApplicationDetail applicationDetail = new ApplicationDetail();
        applicationDetail.setAppPositioning(positioning);
        stored.setUnpublishedApplicationDetail(applicationDetail);
        applicationRepository.save(stored).block();
    }

    private void setGitData(String applicationId, String baseApplicationId, String branchName) {
        Application stored = storedApplication(applicationId);
        GitArtifactMetadata gitData = new GitArtifactMetadata();
        gitData.setDefaultApplicationId(baseApplicationId);
        gitData.setRefName(branchName);
        gitData.setDefaultBranchName("main");
        gitData.setRepoName("app-layout-repository");
        stored.setGitApplicationMetadata(gitData);
        applicationRepository.save(stored).block();
    }

    private void assignWorkspaceRole(String workspaceId, String roleNamePrefix, User user) {
        Workspace workspace =
                runAs(workspaceService.getById(workspaceId), owner).block();
        PermissionGroup role = permissionGroupRepository
                .findAllById(workspace.getDefaultPermissionGroups())
                .filter(group -> group.getName().startsWith(roleNamePrefix))
                .next()
                .block();
        runAs(permissionGroupService.bulkAssignToUsers(role, List.of(user)), owner)
                .block();
    }

    private Application storedApplication(String applicationId) {
        return applicationRepository.findById(applicationId).block();
    }

    private <T> Mono<T> runAs(Mono<T> publisher, User user) {
        return publisher.contextWrite(context -> {
            SecurityContext securityContext = new SecurityContextImpl(
                    new UsernamePasswordAuthenticationToken(user, "password", user.getAuthorities()));
            return context.put(SecurityContext.class, Mono.just(securityContext));
        });
    }

    private String unique(String prefix) {
        return prefix + "-" + UUID.randomUUID();
    }
}
