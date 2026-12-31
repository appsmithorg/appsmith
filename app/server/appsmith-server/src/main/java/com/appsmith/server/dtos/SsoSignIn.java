package com.appsmith.server.dtos;

import com.appsmith.server.domains.LoginSource;

/**
 * What an SSO sign-in says about its user, as the identity link service needs it.
 *
 * @param provider      the OAuth2 registration: {@code google}, {@code github}, {@code oidc} or {@code keycloak}
 * @param issuer        who names the user: the ID token's {@code iss}, or a fixed value for a provider whose issuer
 *                      is not part of the user's identity
 * @param subject       the provider's ID for the user, which it never changes: {@code sub}, or GitHub's user ID
 * @param email         the email the sign-in names, or the provider's username when it sends no email
 * @param emailVerified the provider's {@code email_verified}; {@code null} when it sends none
 * @param setup         the SAML setup the sign-in validated, which its link belongs to; {@code null} when the sign-in
 *                      names none, and then the link service reads the stored one
 */
public record SsoSignIn(
        String provider, String issuer, String subject, String email, Boolean emailVerified, String setup) {

    public SsoSignIn(String provider, String issuer, String subject, String email, Boolean emailVerified) {
        this(provider, issuer, subject, email, emailVerified, null);
    }

    /** This sign-in within the SAML setup {@code setup}. */
    public SsoSignIn withSetup(String setup) {
        return new SsoSignIn(provider, issuer, subject, email, emailVerified, setup);
    }

    public LoginSource loginSource() {
        return LoginSource.fromString(provider);
    }
}
