package com.appsmith.server.helpers;

import com.appsmith.git.helpers.RestrictedGitHostException;
import com.appsmith.server.exceptions.AppsmithError;
import com.appsmith.server.exceptions.AppsmithException;
import org.apache.commons.lang3.exception.ExceptionUtils;

import java.util.function.Supplier;

/** Recognises a Git remote host that the restricted-host policy refused, and keeps it as its own error. */
public final class GitRemoteHostErrors {

    private GitRemoteHostErrors() {}

    /**
     * Returns true when the restricted-host policy refused the Git remote's host: the cause chain holds the refusal,
     * or the error already reports it as {@link AppsmithError#GIT_REMOTE_HOST_NOT_ALLOWED}.
     */
    public static boolean isRemoteHostNotAllowed(Throwable error) {
        if (error instanceof AppsmithException appsmithException
                && appsmithException.getError() == AppsmithError.GIT_REMOTE_HOST_NOT_ALLOWED) {
            return true;
        }
        return ExceptionUtils.indexOfType(error, RestrictedGitHostException.class) != -1;
    }

    /**
     * Reports a refused Git remote host as {@link AppsmithError#GIT_REMOTE_HOST_NOT_ALLOWED}, and any other error as
     * {@code otherwise} builds it.
     */
    public static AppsmithException remoteHostNotAllowedOr(Throwable error, Supplier<AppsmithException> otherwise) {
        return isRemoteHostNotAllowed(error)
                ? new AppsmithException(AppsmithError.GIT_REMOTE_HOST_NOT_ALLOWED)
                : otherwise.get();
    }
}
