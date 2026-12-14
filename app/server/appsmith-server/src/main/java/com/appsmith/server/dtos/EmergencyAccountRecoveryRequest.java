package com.appsmith.server.dtos;

/**
 * A request from the emergency command {@code appsmithctl recover-account} for a one-time recovery link.
 *
 * @param email                 the email of the instance administrator to recover
 * @param proof                 the one-time proof of the command: 32 random bytes as 64 lowercase hex characters
 * @param allowSsoLocalPassword true when the operator confirmed that an administrator who signs in with single
 *                              sign-on may get a local password
 * @param baseUrl               the address that the operator typed into the command, for example
 *                              {@code https://appsmith.example.com}. It is used only when
 *                              {@code APPSMITH_BASE_URL} is not set. It may be null.
 */
public record EmergencyAccountRecoveryRequest(
        String email, String proof, Boolean allowSsoLocalPassword, String baseUrl) {

    /** Leaves the proof and the email out, so that printing this object cannot put either in a log. */
    @Override
    public String toString() {
        return "EmergencyAccountRecoveryRequest[allowSsoLocalPassword=" + allowSsoLocalPassword + "]";
    }
}
