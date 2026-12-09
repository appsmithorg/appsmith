package com.appsmith.server.services;

import com.appsmith.server.configurations.CloudServicesConfig;
import com.appsmith.server.configurations.ProjectProperties;
import com.appsmith.server.helpers.UserUtils;
import com.appsmith.server.services.ce.BannerServiceCEImpl;
import org.springframework.stereotype.Service;

@Service
public class BannerServiceImpl extends BannerServiceCEImpl implements BannerService {

    public BannerServiceImpl(
            CloudServicesConfig cloudServicesConfig,
            ConfigService configService,
            SessionUserService sessionUserService,
            UserUtils userUtils,
            ProjectProperties projectProperties) {
        super(cloudServicesConfig, configService, sessionUserService, userUtils, projectProperties);
    }
}
