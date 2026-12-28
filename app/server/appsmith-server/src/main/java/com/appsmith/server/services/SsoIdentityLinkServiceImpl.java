package com.appsmith.server.services;

import com.appsmith.server.configurations.CommonConfig;
import com.appsmith.server.helpers.UserOrganizationHelper;
import com.appsmith.server.helpers.UserUtils;
import com.appsmith.server.repositories.UserRepository;
import com.appsmith.server.services.ce.SsoIdentityLinkServiceCEImpl;
import org.springframework.data.mongodb.core.ReactiveMongoTemplate;
import org.springframework.stereotype.Service;

@Service
public class SsoIdentityLinkServiceImpl extends SsoIdentityLinkServiceCEImpl implements SsoIdentityLinkService {

    public SsoIdentityLinkServiceImpl(
            ReactiveMongoTemplate mongoTemplate,
            UserRepository userRepository,
            UserOrganizationHelper userOrganizationHelper,
            UserUtils userUtils,
            CommonConfig commonConfig,
            AnalyticsService analyticsService,
            SessionUserService sessionUserService,
            McpTokenService mcpTokenService) {
        super(
                mongoTemplate,
                userRepository,
                userOrganizationHelper,
                userUtils,
                commonConfig,
                analyticsService,
                sessionUserService,
                mcpTokenService);
    }
}
