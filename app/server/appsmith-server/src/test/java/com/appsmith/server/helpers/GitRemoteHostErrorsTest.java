package com.appsmith.server.helpers;

import com.appsmith.git.helpers.RestrictedGitHostException;
import com.appsmith.server.exceptions.AppsmithError;
import com.appsmith.server.exceptions.AppsmithException;
import org.eclipse.jgit.api.errors.TransportException;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

class GitRemoteHostErrorsTest {

    @ParameterizedTest
    @MethodSource("remoteHostErrors")
    void should_recogniseRemoteHostRefusal_when_errorHoldsIt(Throwable error, boolean expected) {
        // Given: error and expected come from remoteHostErrors()

        // When
        boolean refused = GitRemoteHostErrors.isRemoteHostNotAllowed(error);

        // Then
        assertThat(refused).isEqualTo(expected);
    }

    @ParameterizedTest
    @MethodSource("remoteHostMappings")
    void should_reportRemoteHostRefusalOrFallback_when_mappingAnError(Throwable error, AppsmithError expected) {
        // Given: error and expected come from remoteHostMappings()

        // When
        AppsmithException mapped = GitRemoteHostErrors.remoteHostNotAllowedOr(
                error, () -> new AppsmithException(AppsmithError.GIT_ACTION_FAILED, "push", "failed"));

        // Then
        assertThat(mapped.getError()).isEqualTo(expected);
    }

    static Stream<Arguments> remoteHostErrors() {
        return Stream.of(
                Arguments.of(new TransportException("refused", new RestrictedGitHostException()), true),
                Arguments.of(new AppsmithException(AppsmithError.GIT_REMOTE_HOST_NOT_ALLOWED), true),
                Arguments.of(new AppsmithException(AppsmithError.GIT_ACTION_FAILED, "push", "failed"), false),
                Arguments.of(new TransportException("auth failed"), false));
    }

    static Stream<Arguments> remoteHostMappings() {
        return Stream.of(
                Arguments.of(
                        new AppsmithException(AppsmithError.GIT_REMOTE_HOST_NOT_ALLOWED),
                        AppsmithError.GIT_REMOTE_HOST_NOT_ALLOWED),
                Arguments.of(
                        new TransportException("refused", new RestrictedGitHostException()),
                        AppsmithError.GIT_REMOTE_HOST_NOT_ALLOWED),
                Arguments.of(new IllegalStateException("push failed"), AppsmithError.GIT_ACTION_FAILED));
    }
}
