package com.appsmith.server.git.fs;

import com.appsmith.external.constants.AnalyticsEvents;
import com.appsmith.external.git.handler.FSGitHandler;
import com.appsmith.git.helpers.RestrictedGitHostException;
import com.appsmith.server.constants.ArtifactType;
import com.appsmith.server.domains.Application;
import com.appsmith.server.domains.GitAuth;
import com.appsmith.server.dtos.GitConnectDTO;
import com.appsmith.server.exceptions.AppsmithError;
import com.appsmith.server.exceptions.AppsmithException;
import com.appsmith.server.git.dtos.ArtifactJsonTransformationDTO;
import com.appsmith.server.git.resolver.GitArtifactHelperResolver;
import com.appsmith.server.git.utils.GitAnalyticsUtils;
import com.appsmith.server.helpers.CommonGitFileUtils;
import com.appsmith.server.services.GitArtifactHelper;
import org.eclipse.jgit.api.errors.TransportException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class GitFSServiceCEImplTest {

    private static final String REMOTE_URL = "ssh://git@localhost/org/repo.git";

    @Mock
    private FSGitHandler fsGitHandler;

    @Mock
    private CommonGitFileUtils commonGitFileUtils;

    @Mock
    private GitAnalyticsUtils gitAnalyticsUtils;

    @Mock
    private GitArtifactHelperResolver gitArtifactHelperResolver;

    @Mock
    private GitArtifactHelper<Application> gitArtifactHelper;

    @InjectMocks
    private GitFSServiceCEImpl gitFSService;

    @Test
    void isRemoteDefaultBranchMissing_returnsTrue_forJGitNoDefaultBranchMessage() {
        Throwable error = new TransportException("Remote branch 'HEAD' not found in upstream origin");
        assertThat(GitFSServiceCEImpl.isRemoteDefaultBranchMissing(error)).isTrue();
    }

    @Test
    void isRemoteDefaultBranchMissing_returnsTrue_whenMessageIsInCausalChain() {
        Throwable cause = new TransportException("Remote branch 'HEAD' not found in upstream origin");
        Throwable error = new RuntimeException("clone failed", cause);
        assertThat(GitFSServiceCEImpl.isRemoteDefaultBranchMissing(error)).isTrue();
    }

    @Test
    void isRemoteDefaultBranchMissing_returnsFalse_forAuthFailure() {
        Throwable error = new TransportException("Auth fail");
        assertThat(GitFSServiceCEImpl.isRemoteDefaultBranchMissing(error)).isFalse();
    }

    @Test
    void isRemoteDefaultBranchMissing_returnsFalse_forNullMessage() {
        Throwable error = new RuntimeException();
        assertThat(GitFSServiceCEImpl.isRemoteDefaultBranchMissing(error)).isFalse();
    }

    @Test
    void isRemoteDefaultBranchMissing_isCaseInsensitive() {
        Throwable error = new TransportException("Remote branch 'HEAD' NOT FOUND IN UPSTREAM origin");
        assertThat(GitFSServiceCEImpl.isRemoteDefaultBranchMissing(error)).isTrue();
    }

    @Test
    void isRemoteDefaultBranchMissing_returnsFalse_forOtherNotFoundMessage() {
        Throwable error = new TransportException("Repository not found");
        assertThat(GitFSServiceCEImpl.isRemoteDefaultBranchMissing(error)).isFalse();
    }

    @Test
    void isRemoteDefaultBranchMissing_returnsFalse_forMissingNamedBranch() {
        Throwable error = new TransportException("Remote branch 'feature-x' not found in upstream origin");
        assertThat(GitFSServiceCEImpl.isRemoteDefaultBranchMissing(error)).isFalse();
    }

    @Test
    void should_reportRemoteHostNotAllowed_when_importCloneIsRefused() {
        // Given
        when(fsGitHandler.cloneRemoteIntoArtifactRepo(any(), anyString(), anyString(), anyString()))
                .thenReturn(Mono.error(refusedClone()));
        when(gitAnalyticsUtils.addAnalyticsForGitOperation(
                        eq(AnalyticsEvents.GIT_IMPORT),
                        anyString(),
                        anyString(),
                        anyString(),
                        anyBoolean(),
                        anyBoolean()))
                .thenReturn(Mono.empty());
        when(commonGitFileUtils.deleteLocalRepo(any(Path.class))).thenReturn(Mono.just(true));
        ArtifactJsonTransformationDTO transformationDTO =
                new ArtifactJsonTransformationDTO("workspaceId", "placeholder", "repo");

        // When
        Mono<String> result = gitFSService.fetchRemoteRepository(connectDTO(), gitAuth(), transformationDTO);

        // Then
        StepVerifier.create(result)
                .expectErrorSatisfies(this::assertRemoteHostNotAllowed)
                .verify();
        verify(commonGitFileUtils).deleteLocalRepo(Path.of("workspaceId", "placeholder", "repo"));
    }

    @Test
    void should_reportRemoteHostNotAllowed_when_connectCloneIsRefused() {
        // Given
        Application application = new Application();
        application.setId("applicationId");
        application.setWorkspaceId("workspaceId");
        Path repoSuffix = Path.of("workspaceId", "applicationId", "repo");
        doReturn(gitArtifactHelper).when(gitArtifactHelperResolver).getArtifactHelper(ArtifactType.APPLICATION);
        when(gitArtifactHelper.getRepoSuffixPath("workspaceId", "applicationId", "repo"))
                .thenReturn(repoSuffix);
        when(fsGitHandler.cloneRemoteIntoArtifactRepo(any(), anyString(), anyString(), anyString()))
                .thenReturn(Mono.error(refusedClone()));
        doReturn(Mono.just(application))
                .when(gitAnalyticsUtils)
                .addAnalyticsForGitOperation(
                        eq(AnalyticsEvents.GIT_IMPORT), eq(application), anyString(), anyString(), anyBoolean());
        when(commonGitFileUtils.deleteLocalRepo(repoSuffix)).thenReturn(Mono.just(true));

        // When
        Mono<String> result = gitFSService.fetchRemoteRepository(connectDTO(), gitAuth(), application, "repo");

        // Then
        StepVerifier.create(result)
                .expectErrorSatisfies(this::assertRemoteHostNotAllowed)
                .verify();
        verify(commonGitFileUtils).deleteLocalRepo(repoSuffix);
    }

    private void assertRemoteHostNotAllowed(Throwable error) {
        assertThat(error).isInstanceOf(AppsmithException.class);
        assertThat(((AppsmithException) error).getAppErrorCode())
                .isEqualTo(AppsmithError.GIT_REMOTE_HOST_NOT_ALLOWED.getAppErrorCode());
        assertThat(error.getMessage())
                .isEqualTo("Appsmith can't connect to this Git remote because its host is not allowed.")
                .doesNotContain("localhost");
    }

    // The shape JGit produces when the session factory refuses the remote's host.
    private static TransportException refusedClone() {
        RestrictedGitHostException refusal = new RestrictedGitHostException();
        return new TransportException(
                REMOTE_URL + ": " + refusal.getMessage(),
                new org.eclipse.jgit.errors.TransportException(REMOTE_URL + ": " + refusal.getMessage(), refusal));
    }

    private static GitConnectDTO connectDTO() {
        GitConnectDTO connectDTO = new GitConnectDTO();
        connectDTO.setRemoteUrl(REMOTE_URL);
        return connectDTO;
    }

    private static GitAuth gitAuth() {
        GitAuth gitAuth = new GitAuth();
        gitAuth.setPrivateKey("private-key");
        gitAuth.setPublicKey("public-key");
        return gitAuth;
    }
}
