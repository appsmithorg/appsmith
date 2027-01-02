package com.appsmith.server.git.constants;

import org.junit.jupiter.api.Test;

import java.util.EnumSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class GitRouteOperationPermissionTest {

    private record OperationState(
            GitRouteOperation operation, boolean requiresGitOperation, GitRouteOperation.Permission permission) {}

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

        // When
        List<OperationState> states = whitelisted.stream()
                .map(operation -> new OperationState(
                        operation, operation.requiresGitOperation(), operation.getPermission()))
                .toList();

        // Then
        assertThat(states).allSatisfy(state -> {
            assertThat(state.requiresGitOperation()).isFalse();
            assertThat(state.permission()).isNull();
        });
    }

    @Test
    void should_storeTheNamedPermission_when_operationDeclaresOne() {
        // Given
        GitRouteOperation disconnect = GitRouteOperation.DISCONNECT;
        GitRouteOperation setDefaultBranch = GitRouteOperation.SET_DEFAULT_BRANCH;

        // When
        GitRouteOperation.Permission disconnectPermission = disconnect.getPermission();
        GitRouteOperation.Permission setDefaultBranchPermission = setDefaultBranch.getPermission();

        // Then
        assertThat(disconnectPermission).isEqualTo(GitRouteOperation.Permission.GIT_CONNECT);
        assertThat(setDefaultBranchPermission).isEqualTo(GitRouteOperation.Permission.DEFAULT_BRANCH);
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
        Set<GitRouteOperation> routedOperations = EnumSet.complementOf(EnumSet.copyOf(namedOrSkipped));

        // When
        List<OperationState> states = routedOperations.stream()
                .map(operation -> new OperationState(
                        operation, operation.requiresGitOperation(), operation.getPermission()))
                .toList();

        // Then
        assertThat(states).allSatisfy(state -> {
            assertThat(state.requiresGitOperation()).isTrue();
            assertThat(state.permission()).isEqualTo(GitRouteOperation.Permission.EDIT);
        });
    }
}
