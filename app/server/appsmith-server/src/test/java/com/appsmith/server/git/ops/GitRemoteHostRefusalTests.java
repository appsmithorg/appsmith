package com.appsmith.server.git.ops;

import com.appsmith.external.git.handler.FSGitHandler;
import com.appsmith.git.dto.CommitDTO;
import com.appsmith.git.helpers.RestrictedGitHostException;
import com.appsmith.server.applications.base.ApplicationService;
import com.appsmith.server.constants.ArtifactType;
import com.appsmith.server.domains.Application;
import com.appsmith.server.domains.GitArtifactMetadata;
import com.appsmith.server.domains.GitAuth;
import com.appsmith.server.domains.GitProfile;
import com.appsmith.server.domains.Workspace;
import com.appsmith.server.dtos.GitConnectDTO;
import com.appsmith.server.exceptions.AppsmithError;
import com.appsmith.server.exceptions.AppsmithException;
import com.appsmith.server.git.central.CentralGitService;
import com.appsmith.server.git.central.GitHandlingService;
import com.appsmith.server.git.central.GitType;
import com.appsmith.server.helpers.CommonGitFileUtils;
import com.appsmith.server.helpers.GitCloudServicesUtils;
import com.appsmith.server.services.ApplicationPageService;
import com.appsmith.server.services.UserService;
import com.appsmith.server.services.WorkspaceService;
import org.eclipse.jgit.api.errors.TransportException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.test.context.support.WithUserDetails;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/** Commit and connect keep a refused remote host as {@link AppsmithError#GIT_REMOTE_HOST_NOT_ALLOWED}. */
@SpringBootTest
class GitRemoteHostRefusalTests {

    private static final String REMOTE_URL = "git@github.com:test/testRepo.git";

    @Autowired
    private CentralGitService centralGitService;

    @Autowired
    private ApplicationPageService applicationPageService;

    @Autowired
    private ApplicationService applicationService;

    @Autowired
    private WorkspaceService workspaceService;

    @Autowired
    private UserService userService;

    // Same spy set as GitConnectTests, so both classes share one Spring context.
    @MockitoSpyBean
    private FSGitHandler fsGitHandler;

    @MockitoSpyBean
    private CommonGitFileUtils commonGitFileUtils;

    @MockitoSpyBean
    private GitCloudServicesUtils gitCloudServicesUtils;

    @MockitoSpyBean
    private GitHandlingService gitHandlingService;

    @BeforeEach
    void setUp() throws IOException {
        // Local repository steps succeed; each test decides what the push does.
        doReturn(Mono.just("main"))
                .when(fsGitHandler)
                .cloneRemoteIntoArtifactRepo(any(), anyString(), anyString(), anyString());
        doReturn(Mono.just("commit"))
                .when(fsGitHandler)
                .commitArtifact(any(Path.class), anyString(), anyString(), anyString(), anyBoolean(), anyBoolean());
        doReturn(Mono.just(true)).when(fsGitHandler).checkoutToBranch(any(Path.class), anyString());
        doReturn(Mono.just(true)).when(commonGitFileUtils).checkIfDirectoryIsEmpty(any(Path.class));
        doReturn(Mono.just(Paths.get("readme")))
                .when(commonGitFileUtils)
                .initializeReadme(any(Path.class), anyString(), anyString());
        doReturn(Mono.just(Paths.get("repo")))
                .when(commonGitFileUtils)
                .saveArtifactToLocalRepoNew(any(Path.class), any(), anyString());
        // The repository visibility checks call the Git host over HTTPS; keep the test off the network.
        doReturn(Mono.just(false)).when(gitHandlingService).isRepoPrivate(any(GitConnectDTO.class));
        doReturn(Mono.just(false)).when(gitHandlingService).isRepoPrivate(any(GitArtifactMetadata.class));
    }

    @Test
    @WithUserDetails("api_user")
    void should_reportRemoteHostNotAllowed_when_commitPushIsRefused() {
        // Given: the push during connect succeeds, the push of the next commit is refused
        doReturn(Mono.just("pushed"), Mono.error(refusedConnection()))
                .when(fsGitHandler)
                .pushArtifact(any(Path.class), any(), any(), any(), any());
        CommitDTO commitDTO = new CommitDTO();
        commitDTO.setMessage("commit");

        // When
        Mono<String> result = createApplicationWithDeployKey()
                .flatMap(this::connect)
                .flatMap(application -> centralGitService.commitArtifact(
                        commitDTO, application.getId(), ArtifactType.APPLICATION, GitType.FILE_SYSTEM));

        // Then
        StepVerifier.create(result)
                .expectErrorSatisfies(this::assertRemoteHostNotAllowed)
                .verify();
        verify(fsGitHandler, times(2)).pushArtifact(any(Path.class), any(), any(), any(), any());
    }

    @Test
    @WithUserDetails("api_user")
    void should_reportRemoteHostNotAllowed_when_connectPushIsRefused() {
        // Given
        doReturn(Mono.error(refusedConnection()))
                .when(fsGitHandler)
                .pushArtifact(any(Path.class), any(), any(), any(), any());

        // When
        Mono<Application> result = createApplicationWithDeployKey().flatMap(this::connect);

        // Then
        StepVerifier.create(result)
                .expectErrorSatisfies(this::assertRemoteHostNotAllowed)
                .verify();
    }

    private Mono<Application> createApplicationWithDeployKey() {
        return userService
                .findByEmail("api_user")
                .flatMap(apiUser -> {
                    Workspace toCreate = new Workspace();
                    toCreate.setName("Workspace_" + UUID.randomUUID());
                    return workspaceService.create(toCreate, apiUser, Boolean.FALSE);
                })
                .flatMap(workspace -> {
                    Application application = new Application();
                    application.setName("Application_" + UUID.randomUUID());
                    application.setWorkspaceId(workspace.getId());
                    return applicationPageService.createApplication(application);
                })
                .flatMap(created -> {
                    GitAuth gitAuth = new GitAuth();
                    gitAuth.setPublicKey("public-key");
                    gitAuth.setPrivateKey("private-key");
                    GitArtifactMetadata gitArtifactMetadata = new GitArtifactMetadata();
                    gitArtifactMetadata.setGitAuth(gitAuth);
                    gitArtifactMetadata.setDefaultApplicationId(created.getId());
                    gitArtifactMetadata.setRepoName("testRepo");
                    created.setGitApplicationMetadata(gitArtifactMetadata);
                    return applicationService.save(created);
                });
    }

    private Mono<Application> connect(Application application) {
        GitProfile gitProfile = new GitProfile();
        gitProfile.setAuthorEmail("test@email.com");
        gitProfile.setAuthorName("testUser");
        GitConnectDTO gitConnectDTO = new GitConnectDTO();
        gitConnectDTO.setRemoteUrl(REMOTE_URL);
        gitConnectDTO.setGitProfile(gitProfile);
        return centralGitService
                .connectArtifactToGit(
                        application.getId(), ArtifactType.APPLICATION, gitConnectDTO, "baseUrl", GitType.FILE_SYSTEM)
                .map(Application.class::cast);
    }

    private void assertRemoteHostNotAllowed(Throwable error) {
        assertThat(error).isInstanceOf(AppsmithException.class);
        assertThat(((AppsmithException) error).getError()).isEqualTo(AppsmithError.GIT_REMOTE_HOST_NOT_ALLOWED);
        assertThat(error.getMessage())
                .isEqualTo("Appsmith can't connect to this Git remote because its host is not allowed.");
    }

    // The shape JGit produces when the session factory refuses the remote's host.
    private static TransportException refusedConnection() {
        RestrictedGitHostException refusal = new RestrictedGitHostException();
        return new TransportException(
                REMOTE_URL + ": " + refusal.getMessage(),
                new org.eclipse.jgit.errors.TransportException(REMOTE_URL + ": " + refusal.getMessage(), refusal));
    }
}
