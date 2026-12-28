package com.appsmith.git.helpers;

import java.io.IOException;

/**
 * Thrown when the restricted-host policy refuses the host of a Git remote. It is an {@link IOException}, so JGit
 * closes the SSH client of the session it was opening.
 */
public final class RestrictedGitHostException extends IOException {

    public RestrictedGitHostException() {
        super("Git remote host is not allowed.");
    }
}
