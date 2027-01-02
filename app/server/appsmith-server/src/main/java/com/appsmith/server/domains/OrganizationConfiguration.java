package com.appsmith.server.domains;

import com.appsmith.server.domains.ce.OrganizationConfigurationCE;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.experimental.FieldNameConstants;

import java.io.Serial;

@Data
@EqualsAndHashCode(callSuper = true)
@FieldNameConstants
public class OrganizationConfiguration extends OrganizationConfigurationCE {

    // The organization is cached in Redis with Java serialization. Without a fixed value, Java computes one from the
    // fields and methods, so adding a field makes every cached organization unreadable after an upgrade or a rollback.
    // This is the value Java computed for this class before it had fields. Do not change it.
    @Serial
    private static final long serialVersionUID = -8189174492797561274L;

    /** See {@link OrganizationConfigurationCE#getIsSsoSignupDisabled}. */
    private Boolean isSsoSignupDisabled;

    public static class Fields extends OrganizationConfigurationCE.Fields {}
}
