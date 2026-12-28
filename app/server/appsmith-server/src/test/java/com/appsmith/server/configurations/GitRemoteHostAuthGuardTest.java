package com.appsmith.server.configurations;

import com.appsmith.external.git.handler.FSGitHandler;
import com.appsmith.server.constants.Url;
import com.appsmith.server.domains.Application;
import com.appsmith.server.domains.GitArtifactMetadata;
import com.appsmith.server.domains.User;
import com.appsmith.server.domains.Workspace;
import com.appsmith.server.dtos.GitConnectDTO;
import com.appsmith.server.exceptions.AppsmithError;
import com.appsmith.server.git.central.GitHandlingService;
import com.appsmith.server.helpers.CommonGitFileUtils;
import com.appsmith.server.helpers.GitCloudServicesUtils;
import com.appsmith.server.helpers.GitDeployKeyGenerator;
import com.appsmith.server.services.ApplicationPageService;
import com.appsmith.server.services.UserService;
import com.appsmith.server.services.WorkspaceService;
import com.appsmith.util.RestrictedHostFilter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.web.context.reactive.ReactiveWebApplicationContext;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.test.context.support.WithUserDetails;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.security.test.web.reactive.server.SecurityMockServerConfigurers.csrf;
import static org.springframework.security.test.web.reactive.server.SecurityMockServerConfigurers.springSecurity;

/**
 * Git connect and import refuse a remote whose host the restricted-host policy blocks, before any SSH connection
 * opens. Modelled on {@link AuthGuardTest}.
 */
@SpringBootTest
class GitRemoteHostAuthGuardTest {

    private static final String ORIGIN = "http://localhost:8080";
    private static final String REFUSAL_MESSAGE =
            "Appsmith can't connect to this Git remote because its host is not allowed.";

    @Autowired
    private UserService userService;

    @Autowired
    private WorkspaceService workspaceService;

    @Autowired
    private ApplicationPageService applicationPageService;

    // Same spy set as GitConnectTests, so both classes share one Spring context.
    @MockitoSpyBean
    private FSGitHandler fsGitHandler;

    @MockitoSpyBean
    private CommonGitFileUtils commonGitFileUtils;

    @MockitoSpyBean
    private GitCloudServicesUtils gitCloudServicesUtils;

    @MockitoSpyBean
    private GitHandlingService gitHandlingService;

    private WebTestClient webTestClient;
    private ServerSocket listener;
    private final CountDownLatch connected = new CountDownLatch(1);

    @BeforeEach
    void setUp(ReactiveWebApplicationContext context) throws IOException {
        webTestClient = WebTestClient.bindToApplicationContext(context)
                .apply(springSecurity())
                .configureClient()
                .responseTimeout(Duration.ofSeconds(90))
                .build()
                .mutateWith(csrf());
        RestrictedHostFilter.setSsrfFilterDisabledForTesting(false);
        listener = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        Thread.ofVirtual().start(this::acceptAndClose);
        // The repository visibility check calls the Git host over HTTPS; keep the test off the network.
        doReturn(Mono.just(false)).when(gitHandlingService).isRepoPrivate(any(GitConnectDTO.class));
    }

    @AfterEach
    void tearDown() throws IOException {
        RestrictedHostFilter.resetSsrfFilterDisabledForTesting();
        listener.close();
    }

    @Test
    @WithUserDetails("api_user")
    void should_refuseConnect_when_remoteHostIsRestrictedLiteral() {
        // Given
        Application application = createApplication();
        String remoteUrl = "ssh://git@127.0.0.1:" + listener.getLocalPort() + "/org/repo.git";

        // When
        WebTestClient.ResponseSpec response = connect(application, remoteUrl);

        // Then
        response.expectStatus()
                .isBadRequest()
                .expectBody()
                .jsonPath("$.responseMeta.error.code")
                .isEqualTo(AppsmithError.GIT_REMOTE_HOST_NOT_ALLOWED.getAppErrorCode())
                .jsonPath("$.responseMeta.error.message")
                .isEqualTo(REFUSAL_MESSAGE);
        verify(fsGitHandler, never()).cloneRemoteIntoArtifactRepo(any(), anyString(), anyString(), anyString());
    }

    @Test
    @WithUserDetails("api_user")
    void should_refuseConnect_when_remoteHostResolvesToRestrictedAddress() {
        // Given
        Application application = createApplication();
        String remoteUrl = "ssh://git@localhost:" + listener.getLocalPort() + "/org/repo.git";

        // When
        WebTestClient.ResponseSpec response = connect(application, remoteUrl);

        // Then
        response.expectStatus()
                .isBadRequest()
                .expectBody()
                .jsonPath("$.responseMeta.error.code")
                .isEqualTo(AppsmithError.GIT_REMOTE_HOST_NOT_ALLOWED.getAppErrorCode())
                .jsonPath("$.responseMeta.error.message")
                .isEqualTo(REFUSAL_MESSAGE);
        verify(fsGitHandler).cloneRemoteIntoArtifactRepo(any(), eq(remoteUrl), anyString(), anyString());
        assertThat(connected.getCount()).as("connections to the listener").isEqualTo(1);
    }

    @Test
    @WithUserDetails("api_user")
    void should_refuseImport_when_remoteHostIsRestrictedLiteral() {
        // Given
        Workspace workspace = createWorkspace();
        String remoteUrl = "ssh://git@127.0.0.1:" + listener.getLocalPort() + "/org/repo.git";

        // When
        WebTestClient.ResponseSpec response = webTestClient
                .post()
                .uri(Url.GIT_ARTIFACT_URL + "/import?workspaceId=" + workspace.getId())
                .header(HttpHeaders.ORIGIN, ORIGIN)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("remoteUrl", remoteUrl))
                .exchange();

        // Then
        response.expectStatus()
                .isBadRequest()
                .expectBody()
                .jsonPath("$.responseMeta.error.code")
                .isEqualTo(AppsmithError.GIT_REMOTE_HOST_NOT_ALLOWED.getAppErrorCode())
                .jsonPath("$.responseMeta.error.message")
                .isEqualTo(REFUSAL_MESSAGE);
        verify(fsGitHandler, never()).cloneRemoteIntoArtifactRepo(any(), anyString(), anyString(), anyString());
    }

    @Test
    @WithUserDetails("api_user")
    void should_reachClone_when_remoteHostIsAllowed() {
        // Given
        Application application = createApplication();
        String remoteUrl = "git@203.0.113.10:org/repo.git";
        doReturn(Mono.error(new Exception("clone stubbed")))
                .when(fsGitHandler)
                .cloneRemoteIntoArtifactRepo(any(), anyString(), anyString(), anyString());

        // When
        WebTestClient.ResponseSpec response = connect(application, remoteUrl);

        // Then
        response.expectStatus()
                .isBadRequest()
                .expectBody()
                .jsonPath("$.responseMeta.error.code")
                .isEqualTo(AppsmithError.GIT_ACTION_FAILED.getAppErrorCode());
        verify(fsGitHandler, times(1)).cloneRemoteIntoArtifactRepo(any(), eq(remoteUrl), anyString(), anyString());
    }

    private WebTestClient.ResponseSpec connect(Application application, String remoteUrl) {
        return webTestClient
                .post()
                .uri(Url.GIT_APPLICATION_URL + "/" + application.getId() + "/connect")
                .header(HttpHeaders.ORIGIN, ORIGIN)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of(
                        "remoteUrl",
                        remoteUrl,
                        "gitProfile",
                        Map.of("authorName", "Test User", "authorEmail", "test@appsmith.com")))
                .exchange();
    }

    private Workspace createWorkspace() {
        User apiUser = userService.findByEmail("api_user").block();
        Workspace toCreate = new Workspace();
        toCreate.setName("Workspace_" + UUID.randomUUID());
        return workspaceService.create(toCreate, apiUser, Boolean.FALSE).block();
    }

    private Application createApplication() {
        GitArtifactMetadata gitArtifactMetadata = new GitArtifactMetadata();
        gitArtifactMetadata.setGitAuth(GitDeployKeyGenerator.generateSSHKey(null));
        Application application = new Application();
        application.setName("GitRemoteHostGuard_" + UUID.randomUUID());
        application.setWorkspaceId(createWorkspace().getId());
        application.setGitApplicationMetadata(gitArtifactMetadata);
        return applicationPageService.createApplication(application).block();
    }

    private void acceptAndClose() {
        while (!listener.isClosed()) {
            try (Socket ignored = listener.accept()) {
                connected.countDown();
            } catch (IOException closed) {
                return;
            }
        }
    }
}
