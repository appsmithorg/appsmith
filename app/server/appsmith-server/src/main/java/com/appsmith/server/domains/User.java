package com.appsmith.server.domains;

import com.appsmith.external.models.BaseDomain;
import com.appsmith.external.views.Views;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonView;
import lombok.Getter;
import lombok.Setter;
import lombok.ToString;
import lombok.experimental.FieldNameConstants;
import org.springframework.data.annotation.Transient;
import org.springframework.data.mongodb.core.mapping.Document;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.oauth2.core.oidc.OidcIdToken;
import org.springframework.security.oauth2.core.oidc.OidcUserInfo;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.util.StringUtils;

import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

@Getter
@Setter
@ToString
@Document
@FieldNameConstants
public class User extends BaseDomain implements UserDetails, OidcUser {

    @JsonView(Views.Public.class)
    private String name;

    @JsonView(Views.Public.class)
    private String email;

    @JsonView(Views.Public.class)
    private String hashedEmail;

    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    @JsonView(Views.Public.class)
    @ToString.Exclude
    private String password;

    @JsonView(Views.Internal.class)
    private Boolean passwordResetInitiated = false;

    @JsonView(Views.Public.class)
    private LoginSource source = LoginSource.FORM;

    @JsonView(Views.Public.class)
    private UserState state;

    @JsonView(Views.Public.class)
    private Boolean isEnabled = true;

    // An operator sets this to keep the account signed out. No sign-in path, activation link or invitation clears it.
    // `isEnabled` = false means only that the account is not activated yet, and a sign-in or a link can activate it.
    @JsonView(Views.Internal.class)
    private Boolean isBlocked;

    // Set in the same write that removes the account's unproven password at a first SSO sign-in
    // (SsoIdentityLinkService). An access reset is then pending: it ends the account's sessions and revokes its MCP
    // tokens, and clears this field. While it is set, no new MCP token is issued for the account, and every SSO
    // sign-in to the account runs the access reset first.
    @JsonView(Views.Internal.class)
    private Instant accessResetPendingSince;

    // The generation of the account's MCP tokens. A token is accepted only while it carries this value
    // (McpToken.generation). The write that marks an access reset as pending raises it, so every token issued before
    // stops being accepted with that write. Missing counts as 0.
    @JsonView(Views.Internal.class)
    private Integer mcpTokenGeneration;

    @JsonView(Views.Public.class)
    private Boolean emailVerificationRequired;

    @JsonView(Views.Public.class)
    private Boolean emailVerified;

    @JsonView(Views.Public.class)
    private Set<String> workspaceIds;

    @JsonView(Views.Public.class)
    private String examplesWorkspaceId;

    // This field is used when a user is invited to appsmith. This inviteToken is used to confirm the identity in verify
    // token flow.
    @JsonView(Views.Internal.class)
    private String inviteToken;

    @JsonView(Views.Public.class)
    Boolean isAnonymous = false;

    @Deprecated
    // TODO: Remove this field once we have migrated the data to use organizationId instead of tenantId
    @JsonView(Views.Public.class)
    private String tenantId;

    @JsonView(Views.Public.class)
    private String organizationId;

    // Field to indicate if the user is system generated or not. Expected to be `true` for system generated users, null
    // otherwise.
    // e.g. AnonymousUser is created by the system migration during the first time startup.
    @JsonView(Views.Internal.class)
    Boolean isSystemGenerated;

    @JsonView(Views.Internal.class)
    Instant lastActiveAt;

    // TODO: Populate these attributes for a user. Generally required for OAuth2 logins
    @Override
    @JsonView(Views.Public.class)
    public Map<String, Object> getAttributes() {
        return null;
    }

    @Override
    @JsonView(Views.Public.class)
    public Collection<GrantedAuthority> getAuthorities() {
        return null;
    }

    @Override
    @JsonView(Views.Public.class)
    public String getUsername() {
        return this.email;
    }

    @Override
    @JsonView(Views.Public.class)
    public boolean isAccountNonExpired() {
        return this.isEnabled;
    }

    @Override
    @JsonView(Views.Public.class)
    public boolean isAccountNonLocked() {
        // Form login refuses a locked account before it checks the password.
        return this.isEnabled && !isBlocked();
    }

    @Override
    @JsonView(Views.Public.class)
    public boolean isCredentialsNonExpired() {
        return this.isEnabled;
    }

    @Override
    @JsonView(Views.Public.class)
    public boolean isEnabled() {
        // The `isEnabled` field is `Boolean` whereas we are returning `boolean` here. If `isEnabled` field value is
        // `null`, this would throw a `NullPointerException`. Hence, checking equality with `Boolean.TRUE` instead.
        return Boolean.TRUE.equals(this.isEnabled);
    }

    // TODO: Check the return value for the functions below to ensure that correct values are being returned
    @Override
    @JsonView(Views.Public.class)
    public Map<String, Object> getClaims() {
        return new HashMap<>();
    }

    @Override
    @JsonView(Views.Public.class)
    public OidcUserInfo getUserInfo() {
        return null;
    }

    @Override
    @JsonView(Views.Public.class)
    public OidcIdToken getIdToken() {
        return null;
    }

    @Transient
    @JsonView(Views.Internal.class)
    public boolean isAnonymous() {
        return Boolean.TRUE.equals(isAnonymous);
    }

    /** Whether an operator blocked the account. Every sign-in path refuses a blocked account. */
    @Transient
    @JsonView(Views.Internal.class)
    public boolean isBlocked() {
        return Boolean.TRUE.equals(isBlocked);
    }

    @Transient
    @JsonView(Views.Internal.class)
    public String computeFirstName() {
        return (StringUtils.isEmpty(name) ? email : name).split("[\\s@]+", 2)[0];
    }

    public static class Fields extends BaseDomain.Fields {}
}
