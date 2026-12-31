package com.appsmith.server.services;

import com.appsmith.server.configurations.CommonConfig;
import com.appsmith.server.helpers.AccountRecoveryProofVerifier;
import com.appsmith.server.helpers.SecureBaseUrlResolver;
import com.appsmith.server.helpers.UserUtils;
import com.appsmith.server.ratelimiting.RateLimitService;
import com.appsmith.server.repositories.UserRepository;
import com.appsmith.server.services.ce.AccountRecoveryServiceCEImpl;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

@Service
public class AccountRecoveryServiceImpl extends AccountRecoveryServiceCEImpl implements AccountRecoveryService {

    public AccountRecoveryServiceImpl(
            UserUtils userUtils,
            SessionUserService sessionUserService,
            CommonConfig commonConfig,
            UserRepository userRepository,
            RateLimitService rateLimitService,
            PasswordEncoder passwordEncoder,
            OrganizationService organizationService,
            SecureBaseUrlResolver secureBaseUrlResolver,
            UserService userService,
            AnalyticsService analyticsService,
            AccountRecoveryProofVerifier accountRecoveryProofVerifier) {
        super(
                userUtils,
                sessionUserService,
                commonConfig,
                userRepository,
                rateLimitService,
                passwordEncoder,
                organizationService,
                secureBaseUrlResolver,
                userService,
                analyticsService,
                accountRecoveryProofVerifier);
    }
}
