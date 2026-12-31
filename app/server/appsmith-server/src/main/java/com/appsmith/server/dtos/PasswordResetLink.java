package com.appsmith.server.dtos;

import com.appsmith.server.domains.AccountRecoveryLinkType;

import java.time.Instant;

/**
 * A password reset link, the time it stops working, and what it does for the account. The link is a credential.
 * Never write it to a log.
 */
public record PasswordResetLink(String url, Instant expiresAt, AccountRecoveryLinkType type) {

    /** Leaves the link out, so that printing this object cannot put the link in a log. */
    @Override
    public String toString() {
        return "PasswordResetLink[expiresAt=" + expiresAt + ", type=" + type + "]";
    }
}
