package com.appsmith.server.controllers;

import com.appsmith.server.constants.Url;
import com.appsmith.server.controllers.ce.InternalAccountRecoveryControllerCE;
import com.appsmith.server.services.AccountRecoveryService;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping(Url.INTERNAL_ACCOUNT_RECOVERY_URL)
public class InternalAccountRecoveryController extends InternalAccountRecoveryControllerCE {

    public InternalAccountRecoveryController(AccountRecoveryService accountRecoveryService) {
        super(accountRecoveryService);
    }
}
