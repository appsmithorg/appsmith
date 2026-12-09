package com.appsmith.server.controllers;

import com.appsmith.server.constants.Url;
import com.appsmith.server.controllers.ce.AccountRecoveryControllerCE;
import com.appsmith.server.services.AccountRecoveryService;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping(Url.ACCOUNT_RECOVERY_URL)
public class AccountRecoveryController extends AccountRecoveryControllerCE {

    public AccountRecoveryController(AccountRecoveryService accountRecoveryService) {
        super(accountRecoveryService);
    }
}
