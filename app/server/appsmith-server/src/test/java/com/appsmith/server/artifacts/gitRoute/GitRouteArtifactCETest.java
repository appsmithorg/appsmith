package com.appsmith.server.artifacts.gitRoute;

import com.appsmith.server.acl.AclPermission;
import com.appsmith.server.constants.ArtifactType;
import com.appsmith.server.domains.Application;
import com.appsmith.server.domains.Artifact;
import com.appsmith.server.exceptions.AppsmithError;
import com.appsmith.server.exceptions.AppsmithException;
import com.appsmith.server.git.constants.GitRouteOperation;
import com.appsmith.server.git.resolver.GitArtifactHelperResolver;
import com.appsmith.server.repositories.ApplicationRepository;
import com.appsmith.server.services.GitArtifactHelper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * Authorization coverage for {@link GitRouteArtifactCE#getArtifact}.
 *
 * <p>The git-route AOP layer resolves the target application through this method before the
 * downstream, ACL-checked business logic runs. It must resolve via the ACL-aware
 * {@link GitArtifactHelper#getArtifactById(String, AclPermission)} with the permission the operation
 * declares and fail closed for a caller without that permission — never via the raw, unfiltered
 * {@link ApplicationRepository#findById(String)} soft-delete lookup, which would let the aspect go
 * on to decrypt and use the target application's stored Git deploy-key credential.
 */
@ExtendWith(MockitoExtension.class)
class GitRouteArtifactCETest {

    private static final String APP_ID = "victim-app-id";

    @Mock
    private ApplicationRepository applicationRepository;

    @Mock
    private GitArtifactHelperResolver gitArtifactHelperResolver;

    @SuppressWarnings("rawtypes")
    @Mock
    private GitArtifactHelper gitArtifactHelper;

    private GitRouteArtifact gitRouteArtifact;

    @BeforeEach
    void setUp() {
        gitRouteArtifact = new GitRouteArtifact(applicationRepository, gitArtifactHelperResolver);
    }

    @Test
    @SuppressWarnings("unchecked")
    void should_loadApplicationWithEditPermission_when_operationRequiresEdit() {
        // Given
        Application app = new Application();
        app.setId(APP_ID);

        lenient()
                .when(gitArtifactHelperResolver.getArtifactHelper(ArtifactType.APPLICATION))
                .thenReturn(gitArtifactHelper);
        lenient().when(gitArtifactHelper.getArtifactEditPermission()).thenReturn(AclPermission.MANAGE_APPLICATIONS);
        lenient()
                .doReturn(Mono.just(app))
                .when(gitArtifactHelper)
                .getArtifactById(APP_ID, AclPermission.MANAGE_APPLICATIONS);
        // The raw, unchecked lookup would also succeed — the point is it must NOT be used.
        lenient().when(applicationRepository.findById(APP_ID)).thenReturn(Mono.just(app));

        // When
        Mono<Artifact> result =
                gitRouteArtifact.getArtifact(ArtifactType.APPLICATION, APP_ID, GitRouteOperation.Permission.EDIT);

        // Then
        StepVerifier.create(result)
                .assertNext(
                        resolved -> assertThat(((Artifact) resolved).getId()).isEqualTo(APP_ID))
                .verifyComplete();

        verify(gitArtifactHelper).getArtifactById(APP_ID, AclPermission.MANAGE_APPLICATIONS);
        verify(applicationRepository, never()).findById(anyString());
    }

    @ParameterizedTest
    @EnumSource(GitRouteOperation.Permission.class)
    @SuppressWarnings("unchecked")
    void should_returnNoResourceFound_when_callerLacksTheApplicationPermission(
            GitRouteOperation.Permission permission) {
        // Given
        Application victimApp = new Application();
        victimApp.setId(APP_ID);
        AclPermission required = applicationPermission(permission);
        lenient()
                .when(gitArtifactHelperResolver.getArtifactHelper(ArtifactType.APPLICATION))
                .thenReturn(gitArtifactHelper);
        stubApplicationPermissions();
        lenient().doReturn(Mono.empty()).when(gitArtifactHelper).getArtifactById(APP_ID, required);
        lenient().when(applicationRepository.findById(APP_ID)).thenReturn(Mono.just(victimApp));

        // When / Then
        StepVerifier.create(gitRouteArtifact.getArtifact(ArtifactType.APPLICATION, APP_ID, permission))
                .verifyErrorSatisfies(error -> assertThat(error)
                        .isInstanceOf(AppsmithException.class)
                        .extracting(thrown -> ((AppsmithException) thrown).getError())
                        .isEqualTo(AppsmithError.NO_RESOURCE_FOUND));
        verify(applicationRepository, never()).findById(anyString());
    }

    @SuppressWarnings("unchecked")
    private void stubApplicationPermissions() {
        lenient().when(gitArtifactHelper.getArtifactEditPermission()).thenReturn(AclPermission.MANAGE_APPLICATIONS);
        lenient().when(gitArtifactHelper.getArtifactGitConnectPermission()).thenReturn(AclPermission.CONNECT_TO_GIT);
        lenient()
                .when(gitArtifactHelper.getArtifactManageDefaultBranchPermission())
                .thenReturn(AclPermission.MANAGE_DEFAULT_BRANCHES);
    }

    private static AclPermission applicationPermission(GitRouteOperation.Permission permission) {
        return switch (permission) {
            case EDIT -> AclPermission.MANAGE_APPLICATIONS;
            case GIT_CONNECT -> AclPermission.CONNECT_TO_GIT;
            case DEFAULT_BRANCH -> AclPermission.MANAGE_DEFAULT_BRANCHES;
        };
    }
}
