package com.appsmith.server.configurations;

import com.appsmith.external.git.handler.FSGitHandler;
import com.appsmith.server.acl.AclPermission;
import com.appsmith.server.constants.ArtifactType;
import com.appsmith.server.constants.Url;
import com.appsmith.server.domains.Application;
import com.appsmith.server.domains.GitAuth;
import com.appsmith.server.domains.GitDeployKeys;
import com.appsmith.server.domains.User;
import com.appsmith.server.domains.Workspace;
import com.appsmith.server.dtos.GitConnectDTO;
import com.appsmith.server.exceptions.AppsmithError;
import com.appsmith.server.exceptions.AppsmithException;
import com.appsmith.server.git.central.GitHandlingService;
import com.appsmith.server.git.dtos.ArtifactJsonTransformationDTO;
import com.appsmith.server.helpers.CommonGitFileUtils;
import com.appsmith.server.helpers.GitCloudServicesUtils;
import com.appsmith.server.helpers.GitDeployKeyGenerator;
import com.appsmith.server.repositories.GitDeployKeysRepository;
import com.appsmith.server.repositories.UserRepository;
import com.appsmith.server.services.ApplicationPageService;
import com.appsmith.server.services.WorkspaceService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.boot.web.reactive.context.ReactiveWebApplicationContext;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Mono;
import reactor.util.function.Tuples;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.security.test.web.reactive.server.SecurityMockServerConfigurers.csrf;
import static org.springframework.security.test.web.reactive.server.SecurityMockServerConfigurers.mockAuthentication;
import static org.springframework.security.test.web.reactive.server.SecurityMockServerConfigurers.springSecurity;

/**
 * Git import checks workspace id format and workspace existence before clone, then checks create
 * permission on the cached workspace after the artifact type is known. Modelled on {@link AuthGuardTest}.
 */
@SpringBootTest
class GitImportWorkspaceAuthGuardTest {

    private static final String ORIGIN = "http://localhost:8080";
    private static final String OWNER_EMAIL = "api_user";
    private static final String OTHER_USER_EMAIL = "usertest@usertest.com";
    private static final String ALLOWED_REMOTE_URL = "git@203.0.113.10:org/repo.git";
    private static final String MISSING_MONGO_ID = "aaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String MISSING_STANDARD_UUID = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa";

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private GitDeployKeysRepository gitDeployKeysRepository;

    @SpyBean
    private WorkspaceService workspaceService;

    // Same spy set as GitConnectTests, so both classes share one Spring context.
    @SpyBean
    private FSGitHandler fsGitHandler;

    @SpyBean
    private CommonGitFileUtils commonGitFileUtils;

    @SpyBean
    private GitCloudServicesUtils gitCloudServicesUtils;

    @SpyBean
    private GitHandlingService gitHandlingService;

    @SpyBean
    private ApplicationPageService applicationPageService;

    private WebTestClient webTestClient;
    private User owner;
    private User otherUser;

    @BeforeEach
    void setUp(ReactiveWebApplicationContext context) {
        webTestClient = WebTestClient.bindToApplicationContext(context)
                .apply(springSecurity())
                .configureClient()
                .responseTimeout(Duration.ofSeconds(90))
                .build();
        reset(applicationPageService, gitHandlingService, fsGitHandler);
        owner = userRepository.findByEmail(OWNER_EMAIL).block();
        otherUser = userRepository.findByEmail(OTHER_USER_EMAIL).block();
        doReturn(Mono.just(false)).when(gitHandlingService).isRepoPrivate(any(GitConnectDTO.class));
        doReturn(Mono.error(new Exception("clone stubbed")))
                .when(fsGitHandler)
                .cloneRemoteIntoArtifactRepo(any(), anyString(), anyString(), anyString());
        clearInvocations(fsGitHandler, gitHandlingService, applicationPageService, workspaceService);
    }

    @ParameterizedTest
    @ValueSource(strings = {"not-an-id", "123", "workspace", "../"})
    void should_refuseImport_when_workspaceIdFormatIsInvalid(String workspaceId) {
        // Given
        // When
        WebTestClient.ResponseSpec response = importArtifact(authenticatedClient(owner), workspaceId);

        // Then
        response.expectStatus()
                .isBadRequest()
                .expectBody()
                .jsonPath("$.responseMeta.error.code")
                .isEqualTo(AppsmithError.INVALID_PARAMETER.getAppErrorCode())
                .jsonPath("$.responseMeta.error.message")
                .isEqualTo(AppsmithError.INVALID_PARAMETER.getMessage("workspaceId"));
        verify(fsGitHandler, never()).cloneRemoteIntoArtifactRepo(any(), anyString(), anyString(), anyString());
        verify(gitHandlingService, never()).isRepoPrivate(any(GitConnectDTO.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {MISSING_MONGO_ID, MISSING_STANDARD_UUID})
    void should_refuseImport_when_workspaceDoesNotExist(String workspaceId) {
        // Given
        // When
        WebTestClient.ResponseSpec response = importArtifact(authenticatedClient(owner), workspaceId);

        // Then
        response.expectStatus()
                .isNotFound()
                .expectBody()
                .jsonPath("$.responseMeta.error.code")
                .isEqualTo(AppsmithError.NO_RESOURCE_FOUND.getAppErrorCode())
                .jsonPath("$.responseMeta.error.message")
                .isEqualTo(AppsmithError.NO_RESOURCE_FOUND.getMessage("workspace", workspaceId));
        verify(fsGitHandler, never()).cloneRemoteIntoArtifactRepo(any(), anyString(), anyString(), anyString());
        verify(gitHandlingService, never()).isRepoPrivate(any(GitConnectDTO.class));
    }

    @Test
    void should_refuseImport_when_callerCannotCreateArtifactsInWorkspace() {
        // Given
        storeDeployKey(otherUser);
        Workspace workspace = createWorkspace(owner);
        doReturn(Mono.just("main"))
                .when(gitHandlingService)
                .fetchRemoteRepository(
                        any(GitConnectDTO.class), any(GitAuth.class), any(ArtifactJsonTransformationDTO.class));
        doReturn(Mono.just(Tuples.of(ArtifactType.APPLICATION, "")))
                .when(gitHandlingService)
                .obtainArtifactTypeAndIdentifierFromGitRepository(any(ArtifactJsonTransformationDTO.class));

        // When
        WebTestClient.ResponseSpec response = importArtifact(authenticatedClient(otherUser), workspace.getId());

        // Then
        response.expectStatus()
                .isNotFound()
                .expectBody()
                .jsonPath("$.responseMeta.error.code")
                .isEqualTo(AppsmithError.NO_RESOURCE_FOUND.getAppErrorCode())
                .jsonPath("$.responseMeta.error.message")
                .isEqualTo(AppsmithError.NO_RESOURCE_FOUND.getMessage("workspace", workspace.getId()));
        verify(applicationPageService, never()).createOrUpdateSuffixedApplication(any(), anyString(), anyInt());
        verify(workspaceService, times(1)).findById(eq(workspace.getId()), isNull());
        verify(workspaceService, never()).findById(workspace.getId(), AclPermission.WORKSPACE_CREATE_APPLICATION);
    }

    @Test
    void should_reachClone_when_callerCanCreateApplicationsInWorkspace() {
        // Given
        storeDeployKey(owner);
        Workspace workspace = createWorkspace(owner);

        // When
        WebTestClient.ResponseSpec response = importArtifact(authenticatedClient(owner), workspace.getId());

        // Then
        response.expectStatus()
                .isBadRequest()
                .expectBody()
                .jsonPath("$.responseMeta.error.code")
                .isEqualTo(AppsmithError.GIT_ACTION_FAILED.getAppErrorCode());
        verify(fsGitHandler, times(1)).cloneRemoteIntoArtifactRepo(any(), anyString(), anyString(), anyString());
    }

    @Test
    void should_createApplication_when_callerCanCreateApplicationsInWorkspace() {
        // Given
        storeDeployKey(owner);
        Workspace workspace = createWorkspace(owner);
        doReturn(Mono.just("main"))
                .when(gitHandlingService)
                .fetchRemoteRepository(
                        any(GitConnectDTO.class), any(GitAuth.class), any(ArtifactJsonTransformationDTO.class));
        doReturn(Mono.just(Tuples.of(ArtifactType.APPLICATION, "")))
                .when(gitHandlingService)
                .obtainArtifactTypeAndIdentifierFromGitRepository(any(ArtifactJsonTransformationDTO.class));
        doReturn(Mono.error(new AppsmithException(AppsmithError.GIT_ACTION_FAILED, "import", "create stubbed")))
                .when(applicationPageService)
                .createOrUpdateSuffixedApplication(any(Application.class), anyString(), anyInt());

        // When
        importArtifact(authenticatedClient(owner), workspace.getId());

        // Then
        verify(applicationPageService, times(1))
                .createOrUpdateSuffixedApplication(any(Application.class), anyString(), anyInt());
    }

    private WebTestClient.ResponseSpec importArtifact(WebTestClient client, String workspaceId) {
        return client.post()
                .uri(Url.GIT_ARTIFACT_URL + "/import?workspaceId=" + workspaceId)
                .header(HttpHeaders.ORIGIN, ORIGIN)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("remoteUrl", ALLOWED_REMOTE_URL))
                .exchange();
    }

    private WebTestClient authenticatedClient(User user) {
        UsernamePasswordAuthenticationToken authentication =
                new UsernamePasswordAuthenticationToken(user, "password", user.getAuthorities());
        return webTestClient.mutateWith(mockAuthentication(authentication)).mutateWith(csrf());
    }

    private void storeDeployKey(User user) {
        GitAuth gitAuth = GitDeployKeyGenerator.generateSSHKey(null);
        GitDeployKeys deployKeys =
                gitDeployKeysRepository.findByEmail(user.getEmail()).block();
        if (deployKeys == null) {
            deployKeys = new GitDeployKeys();
            deployKeys.setEmail(user.getEmail());
        }
        deployKeys.setGitAuth(gitAuth);
        gitDeployKeysRepository.save(deployKeys).block();
    }

    private Workspace createWorkspace(User user) {
        Workspace toCreate = new Workspace();
        toCreate.setName("Workspace_" + UUID.randomUUID());
        return workspaceService.create(toCreate, user, Boolean.FALSE).block();
    }
}
