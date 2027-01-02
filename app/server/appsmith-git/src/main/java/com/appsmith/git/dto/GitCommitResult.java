package com.appsmith.git.dto;

/**
 * Outcome of a local Git commit attempt. {@code created} is false when the working tree was clean
 * ({@code EmptyCommitException}); push and the human-readable {@code message} still proceed.
 */
public record GitCommitResult(String message, boolean created) {

    public static GitCommitResult created(String message) {
        return new GitCommitResult(message, true);
    }

    public static GitCommitResult empty(String message) {
        return new GitCommitResult(message, false);
    }

    public GitCommitResult withMessage(String newMessage) {
        return new GitCommitResult(newMessage, created);
    }
}
