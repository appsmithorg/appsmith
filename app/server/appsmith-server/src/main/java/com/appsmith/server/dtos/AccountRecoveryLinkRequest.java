package com.appsmith.server.dtos;

import jakarta.validation.constraints.NotBlank;

/**
 * A request from an instance administrator for a one-time recovery link.
 *
 * @param email           the email of the account to recover
 * @param currentPassword the administrator's own current password
 */
public record AccountRecoveryLinkRequest(@NotBlank String email, @NotBlank String currentPassword) {

    /** Leaves the password out, so that printing this object cannot put the password in a log. */
    @Override
    public String toString() {
        return "AccountRecoveryLinkRequest[email=" + email + "]";
    }
}
