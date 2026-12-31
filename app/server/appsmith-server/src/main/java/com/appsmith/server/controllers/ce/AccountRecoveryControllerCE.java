package com.appsmith.server.controllers.ce;

import com.appsmith.external.views.Views;
import com.appsmith.server.constants.Url;
import com.appsmith.server.dtos.AccountRecoveryLinkRequest;
import com.appsmith.server.dtos.AccountRecoveryLinkResponse;
import com.appsmith.server.dtos.ResponseDTO;
import com.appsmith.server.services.AccountRecoveryService;
import com.fasterxml.jackson.annotation.JsonView;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import reactor.core.publisher.Mono;

@RequestMapping(Url.ACCOUNT_RECOVERY_URL)
@RequiredArgsConstructor
public class AccountRecoveryControllerCE {

    private final AccountRecoveryService accountRecoveryService;

    /**
     * Generates a one-time recovery link for another account. The service allows this only for an instance
     * administrator who re-enters their own password. The link is built from {@code APPSMITH_BASE_URL}. The Origin header
     * is only compared with it. The response holds a credential. Spring Security sends
     * {@code Cache-Control: no-store} for every route, so the response is not cached. The request and the response
     * are never written to a log.
     */
    @JsonView(Views.Public.class)
    @PostMapping("/links")
    public Mono<ResponseDTO<AccountRecoveryLinkResponse>> generateRecoveryLink(
            @Valid @RequestBody AccountRecoveryLinkRequest request, @RequestHeader("Origin") String originHeader) {
        return accountRecoveryService
                .generateRecoveryLink(request, originHeader)
                .map(link -> new ResponseDTO<>(HttpStatus.OK, link));
    }
}
