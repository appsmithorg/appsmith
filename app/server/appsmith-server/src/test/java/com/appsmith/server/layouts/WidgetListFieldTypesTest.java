package com.appsmith.server.layouts;

import com.appsmith.server.domains.Application;
import com.appsmith.server.domains.NewPage;
import com.appsmith.server.domains.User;
import com.appsmith.server.domains.Workspace;
import com.appsmith.server.exceptions.AppsmithErrorCode;
import com.appsmith.server.repositories.NewPageRepository;
import com.appsmith.server.repositories.UserRepository;
import com.appsmith.server.services.ApplicationPageService;
import com.appsmith.server.services.WorkspaceService;
import net.minidev.json.JSONObject;
import net.minidev.json.JSONValue;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.web.reactive.context.ReactiveWebApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.reactive.server.SecurityMockServerConfigurers.csrf;
import static org.springframework.security.test.web.reactive.server.SecurityMockServerConfigurers.mockAuthentication;
import static org.springframework.security.test.web.reactive.server.SecurityMockServerConfigurers.springSecurity;

/**
 * The layout save and the page create accept a DSL from any API client. A widget field that must hold a list can
 * then hold another JSON type. Each test sends the request through the full security chain.
 */
@SpringBootTest
class WidgetListFieldTypesTest {

    private static final String BINDING_LIST_RULE = "dynamicBindingPathList of the widget %s must be a list.";
    private static final String BINDING_ENTRY_RULE = "dynamicBindingPathList of the widget %s must hold only objects.";
    private static final String CHILDREN_LIST_RULE = "children of the widget %s must be a list.";
    private static final String CHILDREN_ENTRY_RULE = "children of the widget %s must hold only objects.";

    private static final String NO_NAME_RULE = "children of a widget without a valid name must be a list.%s";

    @Autowired
    private ReactiveWebApplicationContext context;

    @Autowired
    private ApplicationPageService applicationPageService;

    @Autowired
    private NewPageRepository newPageRepository;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private WorkspaceService workspaceService;

    private WebTestClient webTestClient;
    private User user;
    private String workspaceId;
    private String applicationId;
    private String pageId;

    @BeforeEach
    void setUp() {
        webTestClient = WebTestClient.bindToApplicationContext(context)
                .apply(springSecurity())
                .build();
        user = userRepository.findByEmail("api_user").block();

        Workspace workspace = new Workspace();
        workspace.setName("widget-list-fields-" + UUID.randomUUID());
        workspaceId = runAsUser(workspaceService.create(workspace)).getId();

        Application application = new Application();
        application.setName("widget-list-fields-" + UUID.randomUUID());
        Application created = runAsUser(applicationPageService.createApplication(application, workspaceId));
        applicationId = created.getId();
        pageId = created.getPages().get(0).getId();
    }

    @AfterEach
    void tearDown() {
        runAsUser(applicationPageService.deleteApplication(applicationId));
        runAsUser(workspaceService.archiveById(workspaceId));
    }

    static Stream<Arguments> wrongTypes() {
        return Stream.of(
                Arguments.of(root("\"dynamicBindingPathList\":{\"key\":\"text\"}"), BINDING_LIST_RULE, "Root"),
                Arguments.of(root("\"dynamicBindingPathList\":\"text\""), BINDING_LIST_RULE, "Root"),
                Arguments.of(root("\"dynamicBindingPathList\":[\"text\"]"), BINDING_ENTRY_RULE, "Root"),
                Arguments.of(root("\"dynamicBindingPathList\":[null]"), BINDING_ENTRY_RULE, "Root"),
                Arguments.of(root("\"children\":\"text\""), CHILDREN_LIST_RULE, "Root"),
                Arguments.of(root("\"children\":{\"a\":1}"), CHILDREN_LIST_RULE, "Root"),
                Arguments.of(root("\"children\":[\"text\"]"), CHILDREN_ENTRY_RULE, "Root"),
                Arguments.of(
                        root("\"children\":[" + child("\"dynamicBindingPathList\":7") + "]"),
                        BINDING_LIST_RULE,
                        "Child"),
                Arguments.of(root("\"children\":[" + child("\"children\":true") + "]"), CHILDREN_LIST_RULE, "Child"),
                Arguments.of("{\"children\":\"text\"}", NO_NAME_RULE, ""),
                Arguments.of("{\"widgetName\":{\"a\":1},\"children\":\"text\"}", NO_NAME_RULE, ""),
                Arguments.of(
                        "{\"widgetName\":\"a\\nb\\u2028c\\u202ed\",\"children\":\"text\"}",
                        CHILDREN_LIST_RULE,
                        "a b c d"),
                Arguments.of(
                        "{\"widgetName\":\"" + "w".repeat(5000) + "\",\"children\":\"text\"}",
                        CHILDREN_LIST_RULE,
                        "w".repeat(100) + "..."));
    }

    @ParameterizedTest
    @MethodSource("wrongTypes")
    void should_return400AndKeepLayout_when_savedListFieldHasWrongType(String dsl, String rule, String widgetName) {
        // Given
        JSONObject before = storedDsl(pageId);

        // When
        WebTestClient.ResponseSpec response = saveLayout(dsl);

        // Then
        assertBadRequest(response, String.format(rule, widgetName));
        assertThat(storedDsl(pageId)).isEqualTo(before);
    }

    @ParameterizedTest
    @MethodSource("wrongTypes")
    void should_return400AndStoreNoPage_when_createdListFieldHasWrongType(String dsl, String rule, String widgetName) {
        // Given
        long before = pageCount();

        // When
        WebTestClient.ResponseSpec response = createPage(dsl);

        // Then
        assertBadRequest(response, String.format(rule, widgetName));
        assertThat(pageCount()).isEqualTo(before);
    }

    @Test
    void should_return400AndStoreNoPage_when_createdLayoutIsNull() {
        // Given
        long before = pageCount();

        // When
        WebTestClient.ResponseSpec response = createPageWithLayouts("[null]");

        // Then
        response.expectStatus()
                .isBadRequest()
                .expectBody()
                .jsonPath("$.responseMeta.error.code")
                .isEqualTo(AppsmithErrorCode.VALIDATION_FAILURE.getCode());
        assertThat(pageCount()).isEqualTo(before);
    }

    @Test
    void should_storeEmptyLists_when_savedListFieldsAreEmptyObjects() {
        // Given
        String dsl = root("\"dynamicBindingPathList\":{},\"children\":["
                + child("\"dynamicBindingPathList\":{},\"children\":{}") + "]");

        // When
        WebTestClient.ResponseSpec response = saveLayout(dsl);

        // Then
        response.expectStatus().isOk();
        assertEmptyLists(storedDsl(pageId));
    }

    @Test
    void should_storeEmptyLists_when_createdListFieldsAreEmptyObjects() {
        // Given
        String dsl = root("\"dynamicBindingPathList\":{},\"children\":["
                + child("\"dynamicBindingPathList\":{},\"children\":{}") + "]");

        // When
        WebTestClient.ResponseSpec response = createPage(dsl);

        // Then
        response.expectStatus().isCreated();
        NewPage createdPage = newPageRepository
                .findByApplicationId(applicationId)
                .filter(page -> !page.getId().equals(pageId))
                .blockFirst();
        assertThat(createdPage).isNotNull();
        assertEmptyLists(storedDsl(createdPage.getId()));
    }

    @Test
    void should_storeBindingAndDropNullChild_when_savedListFieldsAreValid() {
        // Given
        String dsl = root("\"children\":[null,"
                + child("\"text\":\"{{1 + 1}}\",\"dynamicBindingPathList\":[{\"key\":\"text\"}]") + "]");

        // When
        WebTestClient.ResponseSpec response = saveLayout(dsl);

        // Then
        response.expectStatus().isOk();
        List<?> children = (List<?>) storedDsl(pageId).get("children");
        assertThat(children).hasSize(1);
        Map<?, ?> child = (Map<?, ?>) children.get(0);
        assertThat(child.get("text")).isEqualTo("{{1 + 1}}");
        assertThat((List<?>) child.get("dynamicBindingPathList")).hasSize(1);
    }

    @Test
    void should_return400AndKeepLayout_when_bulkSavedListFieldHasWrongType() {
        // Given
        JSONObject before = storedDsl(pageId);

        // When
        WebTestClient.ResponseSpec response = client().put()
                .uri("/api/v1/layouts/application/{id}", applicationId)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"pageLayouts\":[{\"pageId\":\"" + pageId + "\",\"layoutId\":\"" + layoutId()
                        + "\",\"layout\":{\"dsl\":" + root("\"children\":\"text\"") + "}}]}")
                .exchange();

        // Then
        assertBadRequest(response, String.format(CHILDREN_LIST_RULE, "Root"));
        assertThat(storedDsl(pageId)).isEqualTo(before);
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"text\"", "null", "[]"})
    void should_saveLayout_when_tableColumnsAreNotAnObject(String primaryColumns) {
        // Given
        String dsl = root("\"children\":[{\"widgetName\":\"Table1\",\"widgetId\":\"1\",\"type\":\"TABLE_WIDGET\","
                + "\"primaryColumns\":" + primaryColumns + "}]");

        // When
        WebTestClient.ResponseSpec response = saveLayout(dsl);

        // Then
        response.expectStatus().isOk();
        Map<?, ?> table = (Map<?, ?>) ((List<?>) storedDsl(pageId).get("children")).get(0);
        // The save leaves the value as it is.
        assertThat(JSONValue.toJSONString(table.get("primaryColumns"))).isEqualTo(primaryColumns);
    }

    @Test
    void should_saveAndReadPage_when_widgetNameIsNotTextAndTableColumnIsEscaped() {
        // Given: the save escapes the column name _id, and each read then restores it
        String dsl = "{\"widgetName\":7,\"widgetId\":\"0\",\"type\":\"CANVAS_WIDGET\",\"children\":["
                + "{\"widgetName\":\"Table1\",\"widgetId\":\"1\",\"type\":\"TABLE_WIDGET\","
                + "\"primaryColumns\":{\"_id\":{\"label\":\"id\"}}}]}";

        // When
        WebTestClient.ResponseSpec saved = saveLayout(dsl);
        WebTestClient.ResponseSpec read =
                client().get().uri("/api/v1/pages/{pageId}", pageId).exchange();

        // Then
        saved.expectStatus().isOk();
        read.expectStatus()
                .isOk()
                .expectBody()
                .jsonPath("$.data.layouts[0].dsl.children[0].primaryColumns._id.label")
                .isEqualTo("id");
    }

    @Test
    void should_return400_when_listIndexInBindingPathIsTooLarge() {
        // Given
        String dsl = root("\"items\":[\"{{1}}\"],\"dynamicBindingPathList\":[{\"key\":\"items[99999999999]\"}]");

        // When
        WebTestClient.ResponseSpec response = saveLayout(dsl);

        // Then
        response.expectStatus()
                .isBadRequest()
                .expectBody()
                .jsonPath("$.responseMeta.error.code")
                .isEqualTo(AppsmithErrorCode.INVALID_DYNAMIC_BINDING_REFERENCE.getCode());
    }

    private static String root(String fields) {
        return "{\"widgetName\":\"Root\",\"widgetId\":\"0\",\"type\":\"CANVAS_WIDGET\"," + fields + "}";
    }

    private static String child(String fields) {
        return "{\"widgetName\":\"Child\",\"widgetId\":\"1\",\"type\":\"TEXT_WIDGET\"," + fields + "}";
    }

    private WebTestClient.ResponseSpec saveLayout(String dsl) {
        return client().put()
                .uri("/api/v1/layouts/{layoutId}/pages/{pageId}?applicationId={id}", layoutId(), pageId, applicationId)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"dsl\":" + dsl + "}")
                .exchange();
    }

    private String layoutId() {
        return newPageRepository
                .findById(pageId)
                .map(page -> page.getUnpublishedPage().getLayouts().get(0).getId())
                .block();
    }

    private WebTestClient.ResponseSpec createPage(String dsl) {
        return createPageWithLayouts("[{\"dsl\":" + dsl + "}]");
    }

    private WebTestClient.ResponseSpec createPageWithLayouts(String layouts) {
        return client().post()
                .uri("/api/v1/pages")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(
                        "{\"name\":\"Second\",\"applicationId\":\"" + applicationId + "\",\"layouts\":" + layouts + "}")
                .exchange();
    }

    private WebTestClient client() {
        return webTestClient
                .mutateWith(csrf())
                .mutateWith(mockAuthentication(
                        new UsernamePasswordAuthenticationToken(user, "password", user.getAuthorities())));
    }

    private void assertBadRequest(WebTestClient.ResponseSpec response, String rule) {
        response.expectStatus()
                .isBadRequest()
                .expectBody()
                .jsonPath("$.responseMeta.error.code")
                .isEqualTo(AppsmithErrorCode.GENERIC_BAD_REQUEST.getCode())
                .jsonPath("$.responseMeta.error.message")
                .isEqualTo("Bad request: " + rule);
    }

    private void assertEmptyLists(JSONObject dsl) {
        assertThat(dsl.get("dynamicBindingPathList")).isEqualTo(List.of());
        List<?> children = (List<?>) dsl.get("children");
        assertThat(children).hasSize(1);
        Map<?, ?> child = (Map<?, ?>) children.get(0);
        assertThat(child.get("dynamicBindingPathList")).isEqualTo(List.of());
        assertThat(child.get("children")).isEqualTo(List.of());
    }

    private JSONObject storedDsl(String id) {
        return newPageRepository
                .findById(id)
                .map(page -> page.getUnpublishedPage().getLayouts().get(0).getDsl())
                .block();
    }

    private long pageCount() {
        return newPageRepository.findByApplicationId(applicationId).count().block();
    }

    private <T> T runAsUser(Mono<T> mono) {
        return mono.contextWrite(ReactiveSecurityContextHolder.withAuthentication(
                        new UsernamePasswordAuthenticationToken(user, "password", user.getAuthorities())))
                .block();
    }
}
