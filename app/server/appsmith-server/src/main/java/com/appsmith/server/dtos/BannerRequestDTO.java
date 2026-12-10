package com.appsmith.server.dtos;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Data;
import lombok.ToString;

@Data
@JsonInclude(JsonInclude.Include.NON_NULL)
public class BannerRequestDTO {
    String instanceId;
    String organizationId;
    String appsmithVersion;

    @ToString.Exclude
    String licenseKey;

    RequestUser user;

    @Data
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class RequestUser {
        @ToString.Exclude
        String email;

        String role;
    }
}
