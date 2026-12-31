package com.appsmith.server.artifacts.gitRoute;

import com.appsmith.server.acl.AclPermission;
import com.appsmith.server.constants.ArtifactType;
import com.appsmith.server.domains.Artifact;
import com.appsmith.server.exceptions.AppsmithError;
import com.appsmith.server.exceptions.AppsmithException;
import com.appsmith.server.git.constants.GitRouteOperation;
import com.appsmith.server.git.resolver.GitArtifactHelperResolver;
import com.appsmith.server.repositories.ApplicationRepository;
import com.appsmith.server.services.GitArtifactHelper;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

@Component
public abstract class GitRouteArtifactCE {
    protected final GitArtifactHelperResolver gitArtifactHelperResolver;
    protected final ApplicationRepository applicationRepository;

    public GitRouteArtifactCE(
            ApplicationRepository applicationRepository, GitArtifactHelperResolver gitArtifactHelperResolver) {
        this.applicationRepository = applicationRepository;
        this.gitArtifactHelperResolver = gitArtifactHelperResolver;
    }

    public Mono<Artifact> getArtifact(
            ArtifactType artifactType, String artifactId, GitRouteOperation.Permission permission) {
        return switch (artifactType) {
            case APPLICATION -> {
                // Resolve through the ACL-aware helper rather than the raw, unfiltered repository
                // lookup. This git-route resolution runs before the downstream business logic; using
                // the operation's permission here makes it fail closed before any stored Git
                // credential is decrypted or used against the configured remote.
                GitArtifactHelper<? extends Artifact> artifactHelper = getArtifactHelper(artifactType);
                yield artifactHelper
                        .getArtifactById(artifactId, aclPermission(artifactHelper, permission))
                        .switchIfEmpty(Mono.error(
                                new AppsmithException(AppsmithError.NO_RESOURCE_FOUND, artifactType, artifactId)))
                        .map(app -> (Artifact) app);
            }
            default -> Mono.error(new AppsmithException(AppsmithError.GIT_ROUTE_HANDLER_NOT_FOUND, artifactType));
        };
    }

    /**
     * Maps the operation's permission to the artifact ACL stored on the document. Application and package helpers
     * return different {@link AclPermission} values for the same kind.
     */
    protected AclPermission aclPermission(
            GitArtifactHelper<? extends Artifact> artifactHelper, GitRouteOperation.Permission permission) {
        return switch (permission) {
            case EDIT -> artifactHelper.getArtifactEditPermission();
            case GIT_CONNECT -> artifactHelper.getArtifactGitConnectPermission();
            case DEFAULT_BRANCH -> artifactHelper.getArtifactManageDefaultBranchPermission();
        };
    }

    public GitArtifactHelper<? extends Artifact> getArtifactHelper(ArtifactType artifactType) {
        return this.gitArtifactHelperResolver.getArtifactHelper(artifactType);
    }
}
