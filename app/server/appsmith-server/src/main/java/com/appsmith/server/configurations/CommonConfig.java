package com.appsmith.server.configurations;

import com.appsmith.server.helpers.LoadShifter;
import com.appsmith.util.JSONPrettyPrinter;
import com.appsmith.util.SerializationUtils;
import com.fasterxml.jackson.core.PrettyPrinter;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.Setter;
import org.apache.commons.codec.digest.DigestUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.StringUtils;
import reactor.core.scheduler.Scheduler;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

@Getter
@Setter
@Configuration
public class CommonConfig {

    public static final Integer LATEST_INSTANCE_SCHEMA_VERSION = 2;

    @Setter(AccessLevel.NONE)
    private Set<String> adminEmails = Collections.emptySet();

    @Value("${oauth2.allowed-domains}")
    private String allowedDomainsForOauthString;

    private List<String> allowedDomainsForOauth;

    @Value("${signup.allowed-domains}")
    private String allowedDomainsString;

    /**
     * {@code APPSMITH_SIGNUP_DISABLED}, as set by the operator. Blank means it is not set. Each organization stores its
     * own signup settings. This value only decides what a new instance starts with.
     */
    @Value("${signup.disabled:}")
    private String signupDisabled;

    // Is this instance hosted on Appsmith cloud?
    // isCloudHosting should be true only for our cloud instance
    @Value("${is.cloud-hosting:false}")
    private boolean isCloudHosting;

    @Value("${github_repo}")
    private String repo;

    @Value("${appsmith.admin.envfile:}")
    public String envFilePath;

    // The connection URLs the server process actually runs with — as opposed to whatever
    // docker.env holds, which can be stale or unused when the deployment overrides these
    // via real environment variables (external DB/Redis, Helm, clustering).
    @Value("${appsmith.db.url:}")
    private String dbUrl;

    @Value("${appsmith.redis.url:}")
    private String redisUrl;

    @Value("${appsmith.mcp.internal-secret:}")
    private String mcpInternalSecret;

    @Value("${disable.telemetry:true}")
    private boolean isTelemetryDisabled;

    /**
     * Lets an admin keep telemetry on, but stop this instance from sending its admins' email addresses to Appsmith for
     * security updates. No emails are sent when telemetry is off.
     */
    @Value("${APPSMITH_SHARE_ADMIN_EMAILS:true}")
    private boolean isAdminEmailSharingEnabled;

    private List<String> allowedDomains;

    private String mongoDBVersion;

    private static final String MIN_SUPPORTED_MONGODB_VERSION = "5.0.0";

    private static String adminEmailDomainHash;

    @Bean
    public Scheduler elasticScheduler() {
        return LoadShifter.elasticScheduler;
    }

    @Bean
    public Validator validator() {
        try (ValidatorFactory validatorFactory = Validation.buildDefaultValidatorFactory()) {
            return validatorFactory.getValidator();
        }
    }

    @Bean
    public PrettyPrinter prettyPrinter() {
        return new JSONPrettyPrinter();
    }

    @Bean
    public ObjectMapper objectMapper() {
        return SerializationUtils.getDefaultObjectMapper(null);
    }

    @Bean
    public Gson gsonInstance() {
        GsonBuilder gsonBuilder = new GsonBuilder();
        SerializationUtils.typeAdapterRegistration().customize(gsonBuilder);
        return gsonBuilder.create();
    }

    public List<String> getOauthAllowedDomains() {
        if (allowedDomainsForOauth == null) {
            final Set<String> domains = new HashSet<>();
            if (StringUtils.hasText(allowedDomainsForOauthString)) {
                domains.addAll(Arrays.asList(allowedDomainsForOauthString.trim().split("\\s*,[,\\s]*")));
            }
            domains.addAll(getAllowedDomains());
            allowedDomainsForOauth = new ArrayList<>(domains);
        }

        return allowedDomainsForOauth;
    }

    public List<String> getAllowedDomains() {
        if (allowedDomains == null) {
            allowedDomains = StringUtils.hasText(allowedDomainsString)
                    ? Arrays.asList(allowedDomainsString.trim().split("\\s*,[,\\s]*"))
                    : Collections.emptyList();
        }

        return allowedDomains;
    }

    @Autowired
    public void setAdminEmails(@Value("${admin.emails}") String value) {
        adminEmails = Set.of(value.trim().split("\\s*,\\s*"));
    }

    public Long getCurrentTimeInstantEpochMilli() {
        return Instant.now().toEpochMilli();
    }

    public String getAdminEmailDomainHash() {
        if (StringUtils.hasLength(adminEmailDomainHash)) {
            return adminEmailDomainHash;
        }
        adminEmailDomainHash = this.adminEmails.stream()
                .map(email -> email.split("@"))
                .filter(emailParts -> emailParts.length == 2)
                .findFirst()
                .map(email -> email[1])
                .map(DigestUtils::sha256Hex)
                .orElse("");
        return adminEmailDomainHash;
    }
}
