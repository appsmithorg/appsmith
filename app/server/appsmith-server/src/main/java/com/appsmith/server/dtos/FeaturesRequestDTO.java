package com.appsmith.server.dtos;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Getter;
import lombok.Setter;

import java.util.List;

@Getter
@Setter
public class FeaturesRequestDTO {
    private String instanceId;
    private String organizationId;
    private String appsmithVersion;
    private Boolean isCloudHosting;

    /**
     * Emails of the instance admins, so that Appsmith can send them security updates. Personal data: never log it.
     * Left out of the request when there are none to send.
     */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private List<String> instanceAdminEmails;
}
