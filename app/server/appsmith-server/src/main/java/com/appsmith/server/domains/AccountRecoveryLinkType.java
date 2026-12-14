package com.appsmith.server.domains;

/**
 * What a link from an instance administrator or from the emergency command does for the account. The server chooses
 * the type when it issues the link.
 */
public enum AccountRecoveryLinkType {
    /** Resets the password of an account that is enabled. It never activates an account. */
    RECOVERY,
    /** Sets the first password of an account that is not enabled yet, and activates the account. */
    ACTIVATION,
    /**
     * Sets a local password for an enabled instance administrator who signs in with single sign-on. Only the
     * emergency command {@code appsmithctl recover-account} issues this type. The other two types never work for an
     * account that signs in with single sign-on.
     */
    SSO_LOCAL_PASSWORD
}
