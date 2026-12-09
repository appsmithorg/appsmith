package com.appsmith.server.dtos;

import com.appsmith.server.domains.AccountRecoveryLinkType;
import com.fasterxml.jackson.annotation.JsonFormat;

import java.time.Instant;

/**
 * A one-time link from an instance administrator or from the emergency command, and the time it stops working. The
 * link is a credential. Never write it to a log.
 *
 * @param expiresAt sent as an ISO-8601 text, for example {@code 2026-01-31T10:15:30.123Z}
 * @param type      what the link does: it resets the password of an active account, it activates an invited
 *                  account, or it sets a local password for an administrator who signs in with single sign-on
 */
public record AccountRecoveryLinkResponse(
        String link, @JsonFormat(shape = JsonFormat.Shape.STRING) Instant expiresAt, AccountRecoveryLinkType type) {

    /** Leaves the link out, so that printing this object cannot put the link in a log. */
    @Override
    public String toString() {
        return "AccountRecoveryLinkResponse[expiresAt=" + expiresAt + ", type=" + type + "]";
    }
}
