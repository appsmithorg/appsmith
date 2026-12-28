package com.appsmith.server.git.central;

import com.appsmith.external.dtos.GitRefDTO;
import com.appsmith.external.git.constants.ce.RefType;
import com.appsmith.external.git.dtos.FetchRemoteDTO;
import com.appsmith.server.acl.AclPermission;
import com.appsmith.server.constants.ArtifactType;
import com.appsmith.server.datasources.base.DatasourceService;
import com.appsmith.server.domains.Application;
import com.appsmith.server.domains.Artifact;
import com.appsmith.server.domains.GitArtifactMetadata;
import com.appsmith.server.domains.GitAuth;
import com.appsmith.server.dtos.ApplicationJson;
import com.appsmith.server.exceptions.AppsmithError;
import com.appsmith.server.exceptions.AppsmithException;
import com.appsmith.server.exports.internal.ExportService;
import com.appsmith.server.git.GitRedisUtils;
import com.appsmith.server.git.autocommit.helpers.GitAutoCommitHelper;
import com.appsmith.server.git.central.helpers.GitDiscardChangesAsyncEventManager;
import com.appsmith.server.git.dtos.ArtifactJsonTransformationDTO;
import com.appsmith.server.git.resolver.GitArtifactHelperResolver;
import com.appsmith.server.git.resolver.GitHandlingServiceResolver;
import com.appsmith.server.git.utils.GitAnalyticsUtils;
import com.appsmith.server.git.utils.GitProfileUtils;
import com.appsmith.server.helpers.GitPrivateRepoHelper;
import com.appsmith.server.imports.internal.ImportService;
import com.appsmith.server.plugins.base.PluginService;
import com.appsmith.server.repositories.GitDeployKeysRepository;
import com.appsmith.server.services.GitArtifactHelper;
import com.appsmith.server.services.SessionUserService;
import com.appsmith.server.services.UserDataService;
import com.appsmith.server.services.WorkspaceService;
import com.appsmith.server.solutions.DatasourcePermission;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.transaction.reactive.TransactionalOperator;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Reference creation reports a validation failure in one of two ways:
 * <ul>
 *   <li>A tag whose validation fails with an {@link AppsmithException} keeps that error.</li>
 *   <li>Every other validation failure is {@link AppsmithError#GIT_ACTION_FAILED}.</li>
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class CentralGitServiceRefValidationErrorTest {

    private static final String BASE_ARTIFACT_ID = "base-app-id";
    private static final AclPermission EDIT_PERMISSION = AclPermission.MANAGE_APPLICATIONS;

    @Mock
    private GitRedisUtils gitRedisUtils;

    @Mock
    private GitProfileUtils gitProfileUtils;

    @Mock
    private GitAnalyticsUtils gitAnalyticsUtils;

    @Mock
    private UserDataService userDataService;

    @Mock
    private SessionUserService sessionUserService;

    @Mock
    private GitArtifactHelperResolver gitArtifactHelperResolver;

    @Mock
    private GitHandlingServiceResolver gitHandlingServiceResolver;

    @Mock
    private GitPrivateRepoHelper gitPrivateRepoHelper;

    @Mock
    private GitDeployKeysRepository gitDeployKeysRepository;

    @Mock
    private DatasourceService datasourceService;

    @Mock
    private DatasourcePermission datasourcePermission;

    @Mock
    private WorkspaceService workspaceService;

    @Mock
    private PluginService pluginService;

    @Mock
    private ImportService importService;

    @Mock
    private ExportService exportService;

    @Mock
    private GitAutoCommitHelper gitAutoCommitHelper;

    @Mock
    private GitDiscardChangesAsyncEventManager gitDiscardChangesAsyncEventManager;

    @Mock
    private TransactionalOperator transactionalOperator;

    @Mock
    private GitHandlingService gitHandlingService;

    @SuppressWarnings("rawtypes")
    @Mock
    private GitArtifactHelper gitArtifactHelper;

    @Spy
    private ObservationRegistry observationRegistry = ObservationRegistry.NOOP;

    @Spy
    @InjectMocks
    private CentralGitServiceCEImpl service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        when(gitArtifactHelperResolver.getArtifactHelper(any())).thenReturn(gitArtifactHelper);
        when(gitArtifactHelper.getArtifactEditPermission()).thenReturn(EDIT_PERMISSION);
        when(gitArtifactHelper.getArtifactById(BASE_ARTIFACT_ID, EDIT_PERMISSION))
                .thenReturn(Mono.just(connectedApplication()));
        when(gitHandlingServiceResolver.getGitHandlingService(GitType.FILE_SYSTEM))
                .thenReturn(gitHandlingService);
        when(gitHandlingService.isGitAuthInvalid(any())).thenReturn(false);
        when(gitHandlingService.removeDanglingLocks(any())).thenReturn(Mono.just(true));
        when(gitHandlingService.fetchRemoteReferences(
                        any(ArtifactJsonTransformationDTO.class), any(FetchRemoteDTO.class), any(GitAuth.class)))
                .thenReturn(Mono.just("fetched"));
        when(gitHandlingService.listReferences(any(ArtifactJsonTransformationDTO.class), eq(true)))
                .thenReturn(Mono.just(List.of()));
        when(gitRedisUtils.acquireGitLock(any(), anyString(), anyString(), anyBoolean()))
                .thenReturn(Mono.just(true));
        when(gitRedisUtils.releaseFileLock(any(), anyString(), anyBoolean())).thenReturn(Mono.just(true));
        doReturn(Mono.just(new ApplicationJson()))
                .when(service)
                .getArtifactExchangeJsonForRefCreation(any(), any(), any());
    }

    @Test
    void should_keepValidationErrorCode_when_tagValidationFailsWithAppsmithException() {
        // Given
        AppsmithException validationError = new AppsmithException(AppsmithError.INVALID_PARAMETER, "refName");
        stubValidationFailure(validationError);

        // When
        Mono<? extends Artifact> result = service.createReference(
                BASE_ARTIFACT_ID, ArtifactType.APPLICATION, gitRef("v1.0.0", RefType.tag), GitType.FILE_SYSTEM);

        // Then
        StepVerifier.create(result)
                .expectErrorSatisfies(error -> {
                    assertThat(error).isSameAs(validationError);
                    assertThat(((AppsmithException) error).getError()).isEqualTo(AppsmithError.INVALID_PARAMETER);
                    assertThat(error.getMessage()).isEqualTo("Please enter a valid parameter refName.");
                })
                .verify();
        verify(gitHandlingService, never()).createGitReference(any(), any(), any(), any());
        verify(gitRedisUtils).releaseFileLock(ArtifactType.APPLICATION, BASE_ARTIFACT_ID, true);
    }

    @Test
    void should_reportGitActionFailed_when_tagValidationFailsWithOtherError() {
        // Given
        stubValidationFailure(new IllegalStateException("validation broke"));

        // When
        Mono<? extends Artifact> result = service.createReference(
                BASE_ARTIFACT_ID, ArtifactType.APPLICATION, gitRef("v1.0.0", RefType.tag), GitType.FILE_SYSTEM);

        // Then
        StepVerifier.create(result)
                .expectErrorSatisfies(error -> assertGitActionFailed(error, "validation broke"))
                .verify();
        verify(gitHandlingService, never()).createGitReference(any(), any(), any(), any());
        verify(gitRedisUtils).releaseFileLock(ArtifactType.APPLICATION, BASE_ARTIFACT_ID, true);
    }

    @Test
    void should_reportGitActionFailed_when_branchValidationFails() {
        // Given
        stubValidationFailure(new AppsmithException(AppsmithError.INVALID_PARAMETER, "refName"));

        // When
        Mono<? extends Artifact> result = service.createReference(
                BASE_ARTIFACT_ID, ArtifactType.APPLICATION, gitRef("feature", RefType.branch), GitType.FILE_SYSTEM);

        // Then
        StepVerifier.create(result)
                .expectErrorSatisfies(error -> assertGitActionFailed(error, "Please enter a valid parameter refName."))
                .verify();
        verify(gitHandlingService, never()).createGitReference(any(), any(), any(), any());
        verify(gitRedisUtils).releaseFileLock(ArtifactType.APPLICATION, BASE_ARTIFACT_ID, true);
    }

    private void stubValidationFailure(Throwable validationError) {
        doReturn(Mono.error(validationError))
                .when(service)
                .isValidationForRefCreationComplete(any(), any(), any(), any(), any(), any());
    }

    private void assertGitActionFailed(Throwable error, String details) {
        assertThat(error).isInstanceOf(AppsmithException.class);
        assertThat(((AppsmithException) error).getError()).isEqualTo(AppsmithError.GIT_ACTION_FAILED);
        assertThat(error.getMessage()).isEqualTo("git createRef failed. \nDetails: " + details);
    }

    private static Application connectedApplication() {
        GitAuth gitAuth = new GitAuth();
        gitAuth.setPrivateKey("private-key");
        gitAuth.setPublicKey("public-key");
        GitArtifactMetadata metadata = new GitArtifactMetadata();
        metadata.setDefaultArtifactId(BASE_ARTIFACT_ID);
        metadata.setRepoName("repo");
        metadata.setRefName("main");
        metadata.setRemoteUrl("git@example.com:org/repo.git");
        metadata.setGitAuth(gitAuth);
        Application application = new Application();
        application.setId(BASE_ARTIFACT_ID);
        application.setWorkspaceId("workspace-id");
        application.setGitApplicationMetadata(metadata);
        return application;
    }

    private static GitRefDTO gitRef(String refName, RefType refType) {
        GitRefDTO gitRefDTO = new GitRefDTO();
        gitRefDTO.setRefName(refName);
        gitRefDTO.setRefType(refType);
        return gitRefDTO;
    }
}
