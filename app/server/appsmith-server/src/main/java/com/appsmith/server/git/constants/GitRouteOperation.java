package com.appsmith.server.git.constants;

/**
 * Common Git route operations for Application and Package controllers.
 *
 * Grouping:
 * - Common operations are listed first.
 * - Controller-specific operations are separated by comment delimiters.
 */
public enum GitRouteOperation {

    // Common operations
    COMMIT(true),
    CREATE_REF(true),
    CHECKOUT_REF(true),
    DISCONNECT(true, true, Permission.GIT_CONNECT),
    PULL(true),
    STATUS(true),
    FETCH_REMOTE_CHANGES(true),
    MERGE(true),
    MERGE_STATUS(true),
    DELETE_REF(true),
    ASYNC_DISCARD(true),
    DISCARD_CHANGES(true),
    LIST_REFS(true),
    AUTO_COMMIT(true),
    AUTO_COMMIT_SOLUTION(true),

    // whitelisted ones

    METADATA(false),
    CONNECT(false),
    GET_PROTECTED_BRANCHES(false),
    UPDATE_PROTECTED_BRANCHES(false),
    GET_SSH_KEY(false),
    GENERATE_SSH_KEYPAIR(false),
    GET_AUTO_COMMIT_PROGRESS(false),
    TOGGLE_AUTO_COMMIT(false),

    // EE specific features

    SET_DEFAULT_BRANCH(true, Permission.DEFAULT_BRANCH),
    DEPLOY(true),

    TOGGLE_AUTO_DEPLOYMENT(false),
    GENERATE_GIT_TOKEN(false),

    // Package specific
    PRE_TAG(true),
    PUBLISH(true),
    ;

    /**
     * Which artifact ACL the in-memory Git route uses when it loads the route artifact and its parent.
     * The parent carries the same policies as the artifact, so one value covers both lookups.
     * Absent when {@link GitRouteOperation#requiresGitOperation()} is false, because that operation never loads an
     * artifact. {@link #EDIT} is the default for every other operation that loads an artifact and does not name a
     * permission.
     */
    public enum Permission {
        EDIT,
        GIT_CONNECT,
        DEFAULT_BRANCH
    }

    private final boolean requiresGitOperation;
    private final boolean gitCleanUp;
    private final Permission permission;

    GitRouteOperation(boolean requiresGitOperation) {
        this(requiresGitOperation, false, requiresGitOperation ? Permission.EDIT : null);
    }

    GitRouteOperation(boolean requiresGitOperation, boolean gitCleanUp) {
        this(requiresGitOperation, gitCleanUp, requiresGitOperation ? Permission.EDIT : null);
    }

    GitRouteOperation(boolean requiresGitOperation, Permission permission) {
        this(requiresGitOperation, false, permission);
    }

    GitRouteOperation(boolean requiresGitOperation, boolean gitCleanUp, Permission permission) {
        this.requiresGitOperation = requiresGitOperation;
        this.gitCleanUp = gitCleanUp;
        // A whitelisted operation never reaches the artifact lookup, so a permission passed with it is dropped.
        // An explicit null is kept when the operation does reach that lookup.
        this.permission = requiresGitOperation ? permission : null;
    }

    public boolean requiresGitOperation() {
        return requiresGitOperation;
    }

    public boolean gitCleanUp() {
        return gitCleanUp;
    }

    public Permission getPermission() {
        return permission;
    }
}
