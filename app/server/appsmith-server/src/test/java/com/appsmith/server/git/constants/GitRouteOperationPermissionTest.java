package com.appsmith.server.git.constants;

import org.junit.jupiter.api.Test;

import java.util.EnumSet;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class GitRouteOperationPermissionTest {

    @Test
    void should_storeNoPermission_when_operationDoesNotEnterTheArtifactLookup() {
        // Given
        Set<GitRouteOperation> whitelisted = EnumSet.of(
                GitRouteOperation.METADATA,
                GitRouteOperation.CONNECT,
                GitRouteOperation.GET_PROTECTED_BRANCHES,
                GitRouteOperation.UPDATE_PROTECTED_BRANCHES,
                GitRouteOperation.GET_SSH_KEY,
                GitRouteOperation.GENERATE_SSH_KEYPAIR,
                GitRouteOperation.GET_AUTO_COMMIT_PROGRESS,
                GitRouteOperation.TOGGLE_AUTO_COMMIT,
                GitRouteOperation.TOGGLE_AUTO_DEPLOYMENT,
                GitRouteOperation.GENERATE_GIT_TOKEN);

        // Then
        assertThat(whitelisted).allSatisfy(operation -> {
            assertThat(operation.requiresGitOperation()).isFalse();
            assertThat(operation.getPermission()).isNull();
        });
    }

    @Test
    void should_storeTheNamedPermission_when_operationDeclaresOne() {
        // Then
        assertThat(GitRouteOperation.DISCONNECT.getPermission()).isEqualTo(GitRouteOperation.Permission.GIT_CONNECT);
        assertThat(GitRouteOperation.SET_DEFAULT_BRANCH.getPermission())
                .isEqualTo(GitRouteOperation.Permission.DEFAULT_BRANCH);
    }

    @Test
    void should_defaultToEdit_when_routedOperationDoesNotNameAPermission() {
        // Given
        Set<GitRouteOperation> namedOrSkipped = EnumSet.of(
                GitRouteOperation.DISCONNECT,
                GitRouteOperation.SET_DEFAULT_BRANCH,
                GitRouteOperation.METADATA,
                GitRouteOperation.CONNECT,
                GitRouteOperation.GET_PROTECTED_BRANCHES,
                GitRouteOperation.UPDATE_PROTECTED_BRANCHES,
                GitRouteOperation.GET_SSH_KEY,
                GitRouteOperation.GENERATE_SSH_KEYPAIR,
                GitRouteOperation.GET_AUTO_COMMIT_PROGRESS,
                GitRouteOperation.TOGGLE_AUTO_COMMIT,
                GitRouteOperation.TOGGLE_AUTO_DEPLOYMENT,
                GitRouteOperation.GENERATE_GIT_TOKEN);

        // Then
        assertThat(EnumSet.complementOf(EnumSet.copyOf(namedOrSkipped))).allSatisfy(operation -> {
            assertThat(operation.requiresGitOperation()).isTrue();
            assertThat(operation.getPermission()).isEqualTo(GitRouteOperation.Permission.EDIT);
        });
    }
}
