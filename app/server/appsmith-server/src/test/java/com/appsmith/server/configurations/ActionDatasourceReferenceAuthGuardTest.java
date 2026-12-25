package com.appsmith.server.configurations;

import com.appsmith.external.models.Datasource;
import com.appsmith.external.models.DatasourceConfiguration;
import com.appsmith.external.models.DatasourceStorageDTO;
import com.appsmith.external.models.PluginType;
import com.appsmith.external.models.Policy;
import com.appsmith.server.acl.AclPermission;
import com.appsmith.server.applications.base.ApplicationService;
import com.appsmith.server.constants.FieldName;
import com.appsmith.server.datasources.base.DatasourceService;
import com.appsmith.server.domains.Application;
import com.appsmith.server.domains.NewAction;
import com.appsmith.server.domains.PermissionGroup;
import com.appsmith.server.domains.User;
import com.appsmith.server.domains.Workspace;
import com.appsmith.server.exceptions.AppsmithError;
import com.appsmith.server.helpers.MockPluginExecutor;
import com.appsmith.server.helpers.PluginExecutorHelper;
import com.appsmith.server.plugins.base.PluginService;
import com.appsmith.server.ratelimiting.RateLimitService;
import com.appsmith.server.repositories.DatasourceRepository;
import com.appsmith.server.repositories.NewActionRepository;
import com.appsmith.server.repositories.PermissionGroupRepository;
import com.appsmith.server.repositories.UserRepository;
import com.appsmith.server.services.ApplicationPageService;
import com.appsmith.server.services.PermissionGroupService;
import com.appsmith.server.services.WorkspaceService;
import com.appsmith.server.solutions.DatasourcePermission;
import com.appsmith.server.solutions.EnvironmentPermission;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.web.reactive.context.ReactiveWebApplicationContext;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.MediaType;
import org.springframework.http.client.MultipartBodyBuilder;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.reactive.function.BodyInserters;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.reactive.server.SecurityMockServerConfigurers.csrf;
import static org.springframework.security.test.web.reactive.server.SecurityMockServerConfigurers.mockAuthentication;
import static org.springframework.security.test.web.reactive.server.SecurityMockServerConfigurers.springSecurity;

/**
 * An action may reference only a datasource that its author may build actions on. Import maps every datasource
 * reference into the target workspace. Forking an application and changing its public access act only on
 * datasources in the application's own workspace.
 */
@SpringBootTest
class ActionDatasourceReferenceAuthGuardTest {

    private static final String OTHER_OWNER_EMAIL = "api_user";
    private static final String AUTHOR_EMAIL = "usertest@usertest.com";

    @Autowired
    private ReactiveWebApplicationContext context;

    @Autowired
    private ApplicationPageService applicationPageService;

    @Autowired
    private ApplicationService applicationService;

    @Autowired
    private DatasourcePermission datasourcePermission;

    @Autowired
    private DatasourceRepository datasourceRepository;

    @Autowired
    private DatasourceService datasourceService;

    @Autowired
    private EnvironmentPermission environmentPermission;

    @Autowired
    private NewActionRepository newActionRepository;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private PermissionGroupRepository permissionGroupRepository;

    @Autowired
    private PermissionGroupService permissionGroupService;

    @Autowired
    private PluginService pluginService;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private WorkspaceService workspaceService;

    @MockBean
    private PluginExecutorHelper pluginExecutorHelper;

    @MockBean
    private RateLimitService rateLimitService;

    private final List<Runnable> cleanups = new ArrayList<>();
    private WebTestClient webTestClient;
    private User otherOwner;
    private User author;
    private String restApiPluginId;
    private String jsPluginId;

    @BeforeEach
    void setUp() {
        Mockito.when(pluginExecutorHelper.getPluginExecutor(Mockito.any()))
                .thenReturn(Mono.just(new MockPluginExecutor()));

        webTestClient = WebTestClient.bindToApplicationContext(context)
                .apply(springSecurity())
                .build();
        otherOwner = userRepository.findByEmail(OTHER_OWNER_EMAIL).block();
        author = userRepository.findByEmail(AUTHOR_EMAIL).block();
        restApiPluginId =
                pluginService.findByPackageName("restapi-plugin").block().getId();
        jsPluginId = pluginService.findByPackageName("js-plugin").block().getId();
    }

    @AfterEach
    void tearDown() {
        cleanups.reversed().forEach(Runnable::run);
        cleanups.clear();
    }

    @ParameterizedTest
    @EnumSource(
            value = PluginType.class,
            names = {"API", "JS"})
    void should_rejectAction_when_datasourceBelongsToAnotherWorkspace(PluginType declaredPluginType) {
        // Given
        WorkspaceFixture otherWorkspace = createWorkspaceWithDatasource(otherOwner, "other");
        WorkspaceFixture authorWorkspace = createWorkspaceWithDatasource(author, "author");
        ApplicationFixture application = createApplication(authorWorkspace);

        Map<String, Object> action = Map.of(
                "name", "Api1",
                "pageId", application.pageId(),
                "pluginType", declaredPluginType.name(),
                "datasource", Map.of("id", otherWorkspace.datasourceId(), "pluginId", restApiPluginId),
                "actionConfiguration", Map.of("httpMethod", "GET", "path", "/"));

        // When
        WebTestClient.ResponseSpec response = authenticatedClient(author)
                .post()
                .uri("/api/v1/actions")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(action)
                .exchange();

        // Then
        expectDatasourceNotFound(response, otherWorkspace.datasourceId());
        assertThat(datasourceIdsReferencedBy(application)).doesNotContain(otherWorkspace.datasourceId());
    }

    @Test
    void should_rejectJsFunctionUpdate_when_datasourceBelongsToAnotherWorkspace() {
        // Given
        WorkspaceFixture otherWorkspace = createWorkspaceWithDatasource(otherOwner, "other");
        WorkspaceFixture authorWorkspace = createWorkspaceWithDatasource(author, "author");
        ApplicationFixture application = createApplication(authorWorkspace);
        createJsObject(application, Map.of("name", "myFun1", "actionConfiguration", Map.of("body", "() => {}")))
                .expectStatus()
                .isCreated();
        String actionId = newActionRepository
                .findByApplicationId(application.applicationId())
                .single()
                .block()
                .getId();

        Map<String, Object> update =
                Map.of("datasource", Map.of("id", otherWorkspace.datasourceId(), "pluginId", restApiPluginId));

        // When
        WebTestClient.ResponseSpec response = authenticatedClient(author)
                .put()
                .uri("/api/v1/actions/{id}", actionId)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(update)
                .exchange();

        // Then
        expectDatasourceNotFound(response, otherWorkspace.datasourceId());
        assertThat(datasourceIdsReferencedBy(application)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void should_rejectJsFunction_when_datasourceBelongsToAnotherWorkspace(boolean markedAutoGenerated) {
        // Given
        WorkspaceFixture otherWorkspace = createWorkspaceWithDatasource(otherOwner, "other");
        WorkspaceFixture authorWorkspace = createWorkspaceWithDatasource(author, "author");
        ApplicationFixture application = createApplication(authorWorkspace);

        Map<String, Object> function = Map.of(
                "name", "myFun1",
                "actionConfiguration", Map.of("body", "() => {}"),
                "datasource", Map.of("id", otherWorkspace.datasourceId(), "isAutoGenerated", markedAutoGenerated));

        // When
        WebTestClient.ResponseSpec response = createJsObject(application, function);

        // Then
        expectDatasourceNotFound(response, otherWorkspace.datasourceId());
        assertThat(datasourceIdsReferencedBy(application)).doesNotContain(otherWorkspace.datasourceId());
    }

    @Test
    void should_createJsFunction_when_functionHasNoDatasource() {
        // Given
        WorkspaceFixture authorWorkspace = createWorkspaceWithDatasource(author, "author");
        ApplicationFixture application = createApplication(authorWorkspace);

        Map<String, Object> function = Map.of("name", "myFun1", "actionConfiguration", Map.of("body", "() => {}"));

        // When
        WebTestClient.ResponseSpec response = createJsObject(application, function);

        // Then
        response.expectStatus().isCreated();
        List<NewAction> storedActions = newActionRepository
                .findByApplicationId(application.applicationId())
                .collectList()
                .block();
        assertThat(storedActions).singleElement().satisfies(stored -> {
            assertThat(stored.getPluginType()).isEqualTo(PluginType.JS);
            assertThat(stored.getUnpublishedAction().getDatasource().getId()).isNull();
        });
    }

    @Test
    void should_createAction_when_datasourceBelongsToSameWorkspace() {
        // Given
        WorkspaceFixture authorWorkspace = createWorkspaceWithDatasource(author, "author");
        ApplicationFixture application = createApplication(authorWorkspace);

        // When
        WebTestClient.ResponseSpec response = createApiAction(application, authorWorkspace.datasourceId());

        // Then
        response.expectStatus().isCreated();
        assertThat(datasourceIdsReferencedBy(application)).containsExactly(authorWorkspace.datasourceId());
    }

    @Test
    void should_failForkWithoutCopy_when_storedActionReferencesDatasourceOfAnotherWorkspace() {
        // Given
        WorkspaceFixture otherWorkspace = createWorkspaceWithDatasource(otherOwner, "other");
        WorkspaceFixture authorWorkspace = createWorkspaceWithDatasource(author, "author");
        WorkspaceFixture targetWorkspace = createWorkspaceWithDatasource(author, "target");
        ApplicationFixture application = createApplication(authorWorkspace);
        storeActionReferencing(application, authorWorkspace, otherWorkspace.datasourceId());

        // When
        WebTestClient.ResponseSpec response = fork(application, targetWorkspace);

        // Then
        expectDatasourceNotFound(response, otherWorkspace.datasourceId());
        assertThat(datasourceNamesIn(targetWorkspace)).doesNotContain(otherWorkspace.datasourceName());
    }

    @Test
    void should_copyDatasource_when_forkedActionReferencesDatasourceOfSameWorkspace() {
        // Given
        WorkspaceFixture authorWorkspace = createWorkspaceWithDatasource(author, "author");
        WorkspaceFixture targetWorkspace = createWorkspaceWithDatasource(author, "target");
        ApplicationFixture application = createApplication(authorWorkspace);
        createApiAction(application, authorWorkspace.datasourceId())
                .expectStatus()
                .isCreated();

        // When
        WebTestClient.ResponseSpec response = fork(application, targetWorkspace);

        // Then
        response.expectStatus().isOk();
        assertThat(datasourceNamesIn(targetWorkspace)).contains(authorWorkspace.datasourceName());
    }

    @Test
    void should_keepDatasourcePolicies_when_appWithStoredReferenceToAnotherWorkspaceBecomesPublic() {
        // Given
        WorkspaceFixture otherWorkspace = createWorkspaceWithDatasource(otherOwner, "other");
        WorkspaceFixture authorWorkspace = createWorkspaceWithDatasource(author, "author");
        ApplicationFixture application = createApplication(authorWorkspace);
        storeActionReferencing(application, authorWorkspace, otherWorkspace.datasourceId());
        Map<String, Policy> policiesBefore = datasourcePolicies(otherWorkspace.datasourceId());

        // When
        WebTestClient.ResponseSpec response = makePublic(application);

        // Then
        response.expectStatus().isOk();
        assertThat(datasourcePolicies(otherWorkspace.datasourceId())).isEqualTo(policiesBefore);
    }

    @Test
    void should_grantPublicExecute_when_appReferencingDatasourceOfSameWorkspaceBecomesPublic() {
        // Given
        WorkspaceFixture authorWorkspace = createWorkspaceWithDatasource(author, "author");
        ApplicationFixture application = createApplication(authorWorkspace);
        createApiAction(application, authorWorkspace.datasourceId())
                .expectStatus()
                .isCreated();
        String publicPermissionGroupId =
                permissionGroupService.getPublicPermissionGroupId().block();

        // When
        WebTestClient.ResponseSpec response = makePublic(application);

        // Then
        response.expectStatus().isOk();
        Policy executePolicy = datasourcePolicies(authorWorkspace.datasourceId())
                .get(datasourcePermission.getExecutePermission().getValue());
        assertThat(executePolicy.getPermissionGroups()).contains(publicPermissionGroupId);
    }

    @Test
    void should_keepDatasourceUnchanged_when_publicAppActionReferencesDatasourceOfAnotherWorkspace() {
        // Given
        WorkspaceFixture otherWorkspace = createWorkspaceWithDatasource(otherOwner, "other");
        WorkspaceFixture authorWorkspace = createWorkspaceWithDatasource(author, "author");
        addAsDeveloper(otherWorkspace, author);
        ApplicationFixture application = createApplication(authorWorkspace);
        makePublic(application).expectStatus().isOk();
        Map<String, Policy> policiesBefore = datasourcePolicies(otherWorkspace.datasourceId());

        // When
        WebTestClient.ResponseSpec response = createApiAction(application, otherWorkspace.datasourceId());

        // Then
        response.expectStatus().isCreated();
        assertThat(datasourcePolicies(otherWorkspace.datasourceId())).isEqualTo(policiesBefore);
    }

    @Test
    void should_grantPublicExecute_when_publicAppActionReferencesDatasourceOfSameWorkspace() {
        // Given
        WorkspaceFixture authorWorkspace = createWorkspaceWithDatasource(author, "author");
        ApplicationFixture application = createApplication(authorWorkspace);
        makePublic(application).expectStatus().isOk();
        String publicPermissionGroupId =
                permissionGroupService.getPublicPermissionGroupId().block();

        // When
        WebTestClient.ResponseSpec response = createApiAction(application, authorWorkspace.datasourceId());

        // Then
        response.expectStatus().isCreated();
        Policy executePolicy = datasourcePolicies(authorWorkspace.datasourceId())
                .get(datasourcePermission.getExecutePermission().getValue());
        assertThat(executePolicy.getPermissionGroups()).contains(publicPermissionGroupId);
    }

    @Test
    void should_dropDatasourceOfAnotherWorkspace_when_importedPublishedCopyHasNoName() throws IOException {
        // Given
        WorkspaceFixture otherWorkspace = createWorkspaceWithDatasource(otherOwner, "other");
        WorkspaceFixture authorWorkspace = createWorkspaceWithDatasource(author, "author");
        ApplicationFixture application = createApplication(authorWorkspace);
        createApiAction(application, authorWorkspace.datasourceId())
                .expectStatus()
                .isCreated();
        ObjectNode applicationJson = exportPublished(application);
        ObjectNode publishedCopy = copyOfFirstAction(applicationJson, "publishedAction");
        publishedCopy.remove(List.of("name", "fullyQualifiedName"));
        ((ObjectNode) publishedCopy.get("datasource")).put("id", otherWorkspace.datasourceId());

        // When
        List<NewAction> importedActions = importApplication(authorWorkspace, null, applicationJson);

        // Then
        assertThat(importedActions).singleElement().satisfies(action -> assertThat(
                        action.getPublishedAction().getDatasource().getId())
                .isNull());
    }

    @Test
    void should_keepStoredDatasource_when_reimportedUnpublishedCopyHasNoName() throws IOException {
        // Given
        WorkspaceFixture otherWorkspace = createWorkspaceWithDatasource(otherOwner, "other");
        WorkspaceFixture authorWorkspace = createWorkspaceWithDatasource(author, "author");
        ApplicationFixture application = createApplication(authorWorkspace);
        createApiAction(application, authorWorkspace.datasourceId())
                .expectStatus()
                .isCreated();
        ObjectNode applicationJson = exportPublished(application);
        ObjectNode unpublishedCopy = copyOfFirstAction(applicationJson, "unpublishedAction");
        unpublishedCopy.remove(List.of("name", "fullyQualifiedName"));
        ((ObjectNode) unpublishedCopy.get("datasource")).put("id", otherWorkspace.datasourceId());

        // When
        List<NewAction> importedActions =
                importApplication(authorWorkspace, application.applicationId(), applicationJson);

        // Then
        assertThat(importedActions).singleElement().satisfies(action -> assertThat(
                        action.getUnpublishedAction().getDatasource().getId())
                .isEqualTo(authorWorkspace.datasourceId()));
    }

    @Test
    void should_mapPublishedDatasourceIntoWorkspace_when_publishedApplicationIsImported() throws IOException {
        // Given
        WorkspaceFixture authorWorkspace = createWorkspaceWithDatasource(author, "author");
        ApplicationFixture application = createApplication(authorWorkspace);
        createApiAction(application, authorWorkspace.datasourceId())
                .expectStatus()
                .isCreated();
        ObjectNode applicationJson = exportPublished(application);

        // When
        List<NewAction> importedActions = importApplication(authorWorkspace, null, applicationJson);

        // Then
        assertThat(importedActions).singleElement().satisfies(action -> {
            String publishedDatasourceId =
                    action.getPublishedAction().getDatasource().getId();
            assertThat(publishedDatasourceId)
                    .isEqualTo(action.getUnpublishedAction().getDatasource().getId());
            assertThat(datasourceRepository
                            .findById(publishedDatasourceId)
                            .block()
                            .getWorkspaceId())
                    .isEqualTo(authorWorkspace.workspaceId());
        });
    }

    private WorkspaceFixture createWorkspaceWithDatasource(User owner, String label) {
        Workspace workspace = new Workspace();
        workspace.setName(unique(label + "-workspace"));
        Workspace createdWorkspace =
                workspaceService.create(workspace, owner, Boolean.FALSE).block();
        cleanups.add(() -> runAs(
                        applicationService
                                .findByWorkspaceId(createdWorkspace.getId(), AclPermission.MANAGE_APPLICATIONS)
                                .flatMap(application -> applicationPageService.deleteApplication(application.getId()))
                                .then(workspaceService.archiveById(createdWorkspace.getId())),
                        owner)
                .block());

        String environmentId = runAs(
                        workspaceService.getDefaultEnvironmentId(
                                createdWorkspace.getId(), environmentPermission.getExecutePermission()),
                        owner)
                .block();
        DatasourceConfiguration configuration = new DatasourceConfiguration();
        configuration.setUrl("https://" + unique(label) + ".example.com");
        HashMap<String, DatasourceStorageDTO> storages = new HashMap<>();
        storages.put(environmentId, new DatasourceStorageDTO(null, environmentId, configuration));

        String datasourceName = unique(label + "-datasource");
        Datasource datasource = new Datasource();
        datasource.setName(datasourceName);
        datasource.setWorkspaceId(createdWorkspace.getId());
        datasource.setPluginId(restApiPluginId);
        datasource.setDatasourceStorages(storages);
        Datasource createdDatasource =
                runAs(datasourceService.create(datasource), owner).block();

        return new WorkspaceFixture(
                owner,
                createdWorkspace.getId(),
                createdWorkspace.getDefaultPermissionGroups(),
                createdDatasource.getId(),
                datasourceName);
    }

    private ApplicationFixture createApplication(WorkspaceFixture workspace) {
        Application application = new Application();
        application.setName(unique("application"));
        Application createdApplication = runAs(
                        applicationPageService.createApplication(application, workspace.workspaceId()),
                        workspace.owner())
                .block();
        return new ApplicationFixture(
                workspace.workspaceId(),
                createdApplication.getId(),
                createdApplication.getPages().get(0).getId());
    }

    /**
     * Gives the user the workspace's Developer role, which lets them build actions on its datasources.
     */
    private void addAsDeveloper(WorkspaceFixture workspace, User user) {
        PermissionGroup developerRole = permissionGroupRepository
                .findAllById(workspace.defaultPermissionGroupIds())
                .filter(role -> role.getName().startsWith(FieldName.DEVELOPER))
                .single()
                .block();
        runAs(permissionGroupService.bulkAssignToUsers(developerRole, List.of(user)), workspace.owner())
                .block();
    }

    private WebTestClient.ResponseSpec createApiAction(ApplicationFixture application, String datasourceId) {
        Map<String, Object> action = Map.of(
                "name", "Api1",
                "pageId", application.pageId(),
                "datasource", Map.of("id", datasourceId),
                "actionConfiguration", Map.of("httpMethod", "GET", "path", "/"));
        return authenticatedClient(author)
                .post()
                .uri("/api/v1/actions")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(action)
                .exchange();
    }

    private WebTestClient.ResponseSpec createJsObject(ApplicationFixture application, Map<String, Object> function) {
        Map<String, Object> jsObject = Map.of(
                "name", "JSObject1",
                "pageId", application.pageId(),
                "applicationId", application.applicationId(),
                "workspaceId", application.workspaceId(),
                "pluginId", jsPluginId,
                "pluginType", PluginType.JS.name(),
                "body", "export default {\n\tmyFun1: () => {}\n}",
                "actions", List.of(function));
        return authenticatedClient(author)
                .post()
                .uri("/api/v1/collections/actions")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(jsObject)
                .exchange();
    }

    /**
     * Stands for an action saved before the datasource check covered every action: it rewrites the
     * datasource reference of a valid action directly in the repository.
     */
    private void storeActionReferencing(
            ApplicationFixture application, WorkspaceFixture authorWorkspace, String datasourceId) {
        String actionId = createdActionId(createApiAction(application, authorWorkspace.datasourceId()));
        NewAction stored = newActionRepository.findById(actionId).block();
        stored.getUnpublishedAction().getDatasource().setId(datasourceId);
        newActionRepository.save(stored).block();
        assertThat(datasourceIdsReferencedBy(application)).containsExactly(datasourceId);
    }

    private WebTestClient.ResponseSpec fork(ApplicationFixture application, WorkspaceFixture targetWorkspace) {
        return authenticatedClient(author)
                .post()
                .uri(
                        "/api/v1/applications/{id}/fork/{workspaceId}",
                        application.applicationId(),
                        targetWorkspace.workspaceId())
                .exchange();
    }

    private ObjectNode exportPublished(ApplicationFixture application) throws IOException {
        authenticatedClient(author)
                .post()
                .uri("/api/v1/applications/publish/{id}", application.applicationId())
                .exchange()
                .expectStatus()
                .isOk();
        byte[] exported = authenticatedClient(author)
                .get()
                .uri("/api/v1/applications/export/{id}", application.applicationId())
                .exchange()
                .expectStatus()
                .isOk()
                .expectBody()
                .returnResult()
                .getResponseBody();
        return (ObjectNode) objectMapper.readTree(exported);
    }

    private ObjectNode copyOfFirstAction(ObjectNode applicationJson, String copy) {
        return (ObjectNode) applicationJson.get("actionList").get(0).get(copy);
    }

    /**
     * Imports the file into the workspace, as a new application or, given its id, over that application.
     */
    private List<NewAction> importApplication(
            WorkspaceFixture workspace, String applicationId, ObjectNode applicationJson) throws IOException {
        MultipartBodyBuilder body = new MultipartBodyBuilder();
        body.part("file", new ByteArrayResource(objectMapper.writeValueAsBytes(applicationJson)) {
                    @Override
                    public String getFilename() {
                        return "application.json";
                    }
                })
                .contentType(MediaType.APPLICATION_JSON);
        String importedApplicationId = authenticatedClient(author)
                .post()
                .uri(uriBuilder -> uriBuilder
                        .path("/api/v1/applications/import/{workspaceId}")
                        .queryParamIfPresent(FieldName.APPLICATION_ID, Optional.ofNullable(applicationId))
                        .build(workspace.workspaceId()))
                .contentType(MediaType.MULTIPART_FORM_DATA)
                .body(BodyInserters.fromMultipartData(body.build()))
                .exchange()
                .expectStatus()
                .isOk()
                .expectBody(JsonNode.class)
                .returnResult()
                .getResponseBody()
                .path("data")
                .path("application")
                .path("id")
                .asText();
        return newActionRepository
                .findByApplicationId(importedApplicationId)
                .collectList()
                .block();
    }

    private WebTestClient.ResponseSpec makePublic(ApplicationFixture application) {
        return authenticatedClient(author)
                .put()
                .uri("/api/v1/applications/{id}/changeAccess", application.applicationId())
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("publicAccess", true))
                .exchange();
    }

    /**
     * The shared check answers {@code NO_RESOURCE_FOUND}. On action creation, the EE check that runs with the GAC
     * licence answers first with {@code ACL_NO_RESOURCE_FOUND}, whose message starts with the same text.
     */
    private void expectDatasourceNotFound(WebTestClient.ResponseSpec response, String datasourceId) {
        JsonNode error = response.expectStatus()
                .isNotFound()
                .expectBody(JsonNode.class)
                .returnResult()
                .getResponseBody()
                .path("responseMeta")
                .path("error");
        assertThat(error.path("code").asText())
                .isIn(
                        AppsmithError.NO_RESOURCE_FOUND.getAppErrorCode(),
                        AppsmithError.ACL_NO_RESOURCE_FOUND.getAppErrorCode());
        assertThat(error.path("message").asText())
                .startsWith(AppsmithError.NO_RESOURCE_FOUND.getMessage(FieldName.DATASOURCE, datasourceId));
    }

    private String createdActionId(WebTestClient.ResponseSpec response) {
        return response.expectStatus()
                .isCreated()
                .expectBody(JsonNode.class)
                .returnResult()
                .getResponseBody()
                .path("data")
                .path("id")
                .asText();
    }

    private List<String> datasourceIdsReferencedBy(ApplicationFixture application) {
        return newActionRepository
                .findByApplicationId(application.applicationId())
                .map(action -> action.getUnpublishedAction().getDatasource())
                .map(datasource -> Objects.requireNonNullElse(datasource.getId(), ""))
                .filter(id -> !id.isEmpty())
                .collectList()
                .block();
    }

    private Set<String> datasourceNamesIn(WorkspaceFixture workspace) {
        return runAs(
                        datasourceService
                                .getAllByWorkspaceIdWithStorages(
                                        workspace.workspaceId(), datasourcePermission.getReadPermission())
                                .map(Datasource::getName)
                                .collect(Collectors.toSet()),
                        workspace.owner())
                .block();
    }

    private Map<String, Policy> datasourcePolicies(String datasourceId) {
        return datasourceRepository.findById(datasourceId).block().getPolicyMap();
    }

    private WebTestClient authenticatedClient(User user) {
        UsernamePasswordAuthenticationToken authentication =
                new UsernamePasswordAuthenticationToken(user, "password", user.getAuthorities());
        return webTestClient.mutateWith(mockAuthentication(authentication)).mutateWith(csrf());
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

    private record WorkspaceFixture(
            User owner,
            String workspaceId,
            Set<String> defaultPermissionGroupIds,
            String datasourceId,
            String datasourceName) {}

    private record ApplicationFixture(String workspaceId, String applicationId, String pageId) {}
}
