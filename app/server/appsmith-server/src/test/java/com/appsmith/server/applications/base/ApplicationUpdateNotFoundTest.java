package com.appsmith.server.applications.base;

import com.appsmith.server.acl.AclPermission;
import com.appsmith.server.constants.FieldName;
import com.appsmith.server.domains.Application;
import com.appsmith.server.domains.User;
import com.appsmith.server.domains.Workspace;
import com.appsmith.server.dtos.ApplicationAccessDTO;
import com.appsmith.server.exceptions.AppsmithError;
import com.appsmith.server.exceptions.AppsmithErrorCode;
import com.appsmith.server.repositories.ApplicationRepository;
import com.appsmith.server.repositories.UserRepository;
import com.appsmith.server.services.ApplicationPageService;
import com.appsmith.server.services.WorkspaceService;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.boot.web.reactive.context.ReactiveWebApplicationContext;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.http.client.MultipartBodyBuilder;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.reactive.function.BodyInserters;
import reactor.core.publisher.Mono;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.springframework.security.test.web.reactive.server.SecurityMockServerConfigurers.csrf;
import static org.springframework.security.test.web.reactive.server.SecurityMockServerConfigurers.mockAuthentication;
import static org.springframework.security.test.web.reactive.server.SecurityMockServerConfigurers.springSecurity;

/**
 * An update of an application that the caller cannot edit, or that does not exist, must fail. Both cases give the same
 * error, so the answer does not show which ids exist. Each test sends the request through the full security chain.
 */
@SpringBootTest
class ApplicationUpdateNotFoundTest {

    private enum Route {
        UPDATE,
        UPLOAD_LOGO,
        DELETE_LOGO
    }

    @Autowired
    private ReactiveWebApplicationContext context;

    @Autowired
    private ApplicationPageService applicationPageService;

    @Autowired
    private ApplicationService applicationService;

    @SpyBean
    private ApplicationRepository applicationRepository;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private WorkspaceService workspaceService;

    private WebTestClient webTestClient;
    private User owner;
    private User otherUser;
    private String workspaceId;
    private String applicationId;
    private String applicationName;

    @BeforeEach
    void setUp() {
        webTestClient = WebTestClient.bindToApplicationContext(context)
                .apply(springSecurity())
                .build();
        owner = userRepository.findByEmail("api_user").block();
        otherUser = userRepository.findByEmail("usertest@usertest.com").block();

        Workspace workspace = new Workspace();
        workspace.setName("update-not-found-" + UUID.randomUUID());
        workspaceId = runAsOwner(workspaceService.create(workspace)).getId();

        applicationName = "update-not-found-" + UUID.randomUUID();
        Application application = new Application();
        application.setName(applicationName);
        applicationId = runAsOwner(applicationPageService.createApplication(application, workspaceId))
                .getId();
    }

    @AfterEach
    void tearDown() {
        runAsOwner(applicationPageService.deleteApplication(applicationId));
        runAsOwner(workspaceService.archiveById(workspaceId));
    }

    @ParameterizedTest
    @EnumSource(Route.class)
    void should_return404AndKeepApplication_when_callerCannotEditApplicationOfAnotherUser(Route route) {
        // Given
        Application before = applicationRepository.findById(applicationId).block();

        // When
        WebTestClient.ResponseSpec response = send(route, applicationId, otherUser);

        // Then
        assertNotFound(response, applicationId);
        Application after = applicationRepository.findById(applicationId).block();
        assertThat(after.getName()).isEqualTo(applicationName);
        assertThat(after.getUpdatedAt()).isEqualTo(before.getUpdatedAt());
    }

    @ParameterizedTest
    @EnumSource(Route.class)
    void should_return404_when_callerCanOnlyViewApplication(Route route) {
        // Given: a public application, which every user can view
        ApplicationAccessDTO access = new ApplicationAccessDTO();
        access.setPublicAccess(true);
        runAsOwner(applicationService.changeViewAccessForSingleBranchByBranchedApplicationId(applicationId, access));
        assertThat(runAs(applicationRepository.findById(applicationId, AclPermission.READ_APPLICATIONS), otherUser))
                .isNotNull();

        // When
        WebTestClient.ResponseSpec response = send(route, applicationId, otherUser);

        // Then
        assertNotFound(response, applicationId);
    }

    @ParameterizedTest
    @EnumSource(
            value = Route.class,
            names = {"UPDATE", "UPLOAD_LOGO"})
    void should_return404_when_applicationIsGoneBeforeTheWrite(Route route) {
        // Given: the first read finds the application, and the write does not
        doReturn(Mono.empty()).when(applicationRepository).updateById(eq(applicationId), any(), any());

        // When
        WebTestClient.ResponseSpec response = send(route, applicationId, owner);

        // Then
        assertNotFound(response, applicationId);
    }

    @ParameterizedTest
    @EnumSource(Route.class)
    void should_return404_when_applicationDoesNotExist(Route route) {
        // Given
        String missingId = new ObjectId().toString();

        // When
        WebTestClient.ResponseSpec response = send(route, missingId, owner);

        // Then
        assertNotFound(response, missingId);
    }

    @Test
    void should_updateApplication_when_callerCanEditIt() {
        // Given: the application from setUp(), which belongs to the caller

        // When
        WebTestClient.ResponseSpec response = send(Route.UPDATE, applicationId, owner);

        // Then
        response.expectStatus()
                .isOk()
                .expectBody()
                .jsonPath("$.data.id")
                .isEqualTo(applicationId)
                .jsonPath("$.data.name")
                .isEqualTo(applicationName + "-new");
    }

    private WebTestClient.ResponseSpec send(Route route, String id, User caller) {
        WebTestClient client = webTestClient
                .mutateWith(csrf())
                .mutateWith(mockAuthentication(
                        new UsernamePasswordAuthenticationToken(caller, "password", caller.getAuthorities())));
        return switch (route) {
            case UPDATE ->
                client.put()
                        .uri("/api/v1/applications/{id}", id)
                        .contentType(MediaType.APPLICATION_JSON)
                        .bodyValue("{\"name\":\"" + applicationName + "-new\"}")
                        .exchange();
            case UPLOAD_LOGO ->
                client.post()
                        .uri("/api/v1/applications/{id}/logo", id)
                        .contentType(MediaType.MULTIPART_FORM_DATA)
                        .body(BodyInserters.fromMultipartData(logo().build()))
                        .exchange();
            case DELETE_LOGO ->
                client.delete().uri("/api/v1/applications/{id}/logo", id).exchange();
        };
    }

    private static MultipartBodyBuilder logo() {
        MultipartBodyBuilder builder = new MultipartBodyBuilder();
        builder.part("file", new ClassPathResource("test_assets/WorkspaceServiceTest/my_workspace_logo.png"))
                .contentType(MediaType.IMAGE_PNG);
        return builder;
    }

    private static void assertNotFound(WebTestClient.ResponseSpec response, String id) {
        response.expectStatus()
                .isNotFound()
                .expectBody()
                .jsonPath("$.responseMeta.error.code")
                .isEqualTo(AppsmithErrorCode.ACL_NO_RESOURCE_FOUND.getCode())
                .jsonPath("$.responseMeta.error.message")
                .isEqualTo(AppsmithError.ACL_NO_RESOURCE_FOUND.getMessage(FieldName.APPLICATION, id));
    }

    private <T> T runAsOwner(Mono<T> mono) {
        return runAs(mono, owner);
    }

    private static <T> T runAs(Mono<T> mono, User user) {
        return mono.contextWrite(ReactiveSecurityContextHolder.withAuthentication(
                        new UsernamePasswordAuthenticationToken(user, "password", user.getAuthorities())))
                .block();
    }
}
