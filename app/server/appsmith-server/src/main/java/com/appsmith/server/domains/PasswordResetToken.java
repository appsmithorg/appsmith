package com.appsmith.server.domains;

import com.appsmith.external.models.BaseDomain;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.ToString;
import org.springframework.data.annotation.Version;
import org.springframework.data.mongodb.core.mapping.Document;
import org.springframework.data.mongodb.core.mapping.Field;

import java.time.Instant;

@Getter
@Setter
@ToString
@NoArgsConstructor
@Document
public class PasswordResetToken extends BaseDomain {
    // Stored as "tokenHashV2". An older server, from before password links had an expiry, reads "tokenHash".
    // It checks none of the rules below. It finds no hash in a document of this version, so it refuses every
    // token that this version issues. This holds during a rolling upgrade and after a rollback.
    @ToString.Exclude
    @Field("tokenHashV2")
    String tokenHash;
    // When the token stops working. Set each time a token is issued. A token with no expiry is refused.
    Instant expiresAt;
    // Who issued the token. Set each time a token is issued.
    // - null: the token was requested through forgot password.
    // - Otherwise: who issued it. This is the user id of an instance administrator, or the fixed marker
    //   FieldName.ACCOUNT_RECOVERY_ISSUER_EMERGENCY_COMMAND for the emergency command. Never read it as a user id
    //   without checking for the marker.
    String issuedBy;
    // What a token with an issuer does. Set each time a token is issued.
    // - null: the token was requested through forgot password. A token with an issuer that was saved before this
    //   field existed also has null, and works as RECOVERY.
    // - RECOVERY: resets the password of an enabled account.
    // - ACTIVATION: sets the first password of an account that is not enabled, and activates it.
    // - SSO_LOCAL_PASSWORD: sets a local password for an instance administrator who signs in with single sign-on.
    AccountRecoveryLinkType linkType;
    String email;
    // The id of the account the token was issued for. Set each time a token is issued. The token works only for
    // this account, so it does not pass to another account that later gets the same email.
    String userId;
    String organizationId;
    int requestCount; // number of requests in last 24 hours
    Instant firstRequestTime; // when a request was first generated in last 24 hours
    // Counts the saves of the document. A save succeeds only when the stored number is still the number that was
    // read, so a request cannot replace a token that another request issued after the read. Such a save fails with
    // OptimisticLockingFailureException. A document from before this field has no number, and its next save
    // works as usual.
    @Version
    Long version;
}
