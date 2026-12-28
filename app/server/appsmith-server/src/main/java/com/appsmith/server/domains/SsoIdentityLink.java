package com.appsmith.server.domains;

import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.experimental.FieldNameConstants;
import org.apache.commons.codec.digest.DigestUtils;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.mapping.Document;
import org.springframework.util.StringUtils;

import java.time.Instant;

/**
 * Which Appsmith account an SSO provider's user signs in as. The provider's user is named by what the provider never
 * changes for them: the issuer and {@code sub} of an OIDC provider, GitHub's numeric user ID. Once a link exists, that
 * user signs in to the linked account whatever email the provider sends. Written only by
 * {@code SsoIdentityLinkService}.
 */
@Getter
@Setter
@NoArgsConstructor
@FieldNameConstants
@Document(SsoIdentityLink.COLLECTION)
public class SsoIdentityLink {

    public static final String COLLECTION = "ssoIdentityLink";

    /**
     * The issuer of SAML users under either engine. Keycloak's own issuer is the address Appsmith reaches it at, which
     * changes with the base URL, and native SAML has none; Keycloak's user ID, which both engines give as {@code sub},
     * names the user.
     */
    public static final String KEYCLOAK_ISSUER = "keycloak";

    /** The issuer of GitHub users, whose numeric user ID names them. */
    public static final String GITHUB_ISSUER = "https://github.com";

    /** How a link to an account came to be. */
    public enum LinkedVia {
        /** The sign-in created the account. */
        NEW_ACCOUNT,
        /** The account's stored claims name the same provider user: it signed in to this account before. */
        PRIOR_SIGN_IN,
        /** The provider said the email is verified ({@code email_verified}). */
        VERIFIED_EMAIL,
        /** The administrator trusts the emails this provider sends (Trust email). */
        TRUSTED_PROVIDER,
        /** The provider was set up before identity links existed, and keeps linking by email until reviewed. */
        KEPT_EMAIL_LINKING,
        /** A SCIM-provisioned account signing in with SSO for the first time. */
        PROVISIONED_ACCOUNT,
        /** A GitHub account that no GitHub user is linked to yet: a GitHub login has no {@code @}. */
        GITHUB_ACCOUNT,
        /** Native SAML: the user opened the link mailed to the address. */
        EMAIL_PROOF
    }

    /**
     * {@code organizationId:provider:SHA-256(issuer + newline + subject)}, so a sign-in reads its link by id. A SAML
     * link also hashes its {@link #setup}: {@code SHA-256(issuer + newline + subject + newline + setup)}.
     */
    @Id
    private String id;

    private String organizationId;

    /** The OAuth2 registration the sign-in came through: {@code google}, {@code github}, {@code oidc}, {@code keycloak}. */
    private String provider;

    private String issuer;

    private String subject;

    /**
     * The SAML setup a {@code keycloak} link belongs to ({@code SamlSubjectStore#setupOf}), as native SAML keys the
     * {@code sub} it gives an IdP user by it, so a link made before a disconnect and a new setup is not found after
     * them. {@code null} for the other providers, and for a SAML link made while no setup was stored.
     */
    private String setup;

    private String userId;

    private LinkedVia linkedVia;

    private Instant createdAt;

    public static String idOf(String organizationId, String provider, String issuer, String subject) {
        return idOf(organizationId, provider, issuer, subject, null);
    }

    /** As above, within the SAML setup {@code setup}; an empty one leaves the id as above. */
    public static String idOf(String organizationId, String provider, String issuer, String subject, String setup) {
        String named = issuer + "\n" + subject + (StringUtils.hasText(setup) ? "\n" + setup : "");
        return organizationId + ":" + provider + ":" + DigestUtils.sha256Hex(named);
    }
}
