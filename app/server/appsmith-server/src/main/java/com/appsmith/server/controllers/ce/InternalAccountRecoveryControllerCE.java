package com.appsmith.server.controllers.ce;

import com.appsmith.external.views.Views;
import com.appsmith.server.constants.Url;
import com.appsmith.server.dtos.AccountRecoveryLinkResponse;
import com.appsmith.server.dtos.EmergencyAccountRecoveryRequest;
import com.appsmith.server.dtos.ResponseDTO;
import com.appsmith.server.services.AccountRecoveryService;
import com.fasterxml.jackson.annotation.JsonView;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import reactor.core.publisher.Mono;

@RequestMapping(Url.INTERNAL_ACCOUNT_RECOVERY_URL)
@RequiredArgsConstructor
public class InternalAccountRecoveryControllerCE {

    private final AccountRecoveryService accountRecoveryService;

    /**
     * Generates a one-time recovery link for an instance administrator, for {@code appsmithctl recover-account}.
     * The operator runs that command in the Appsmith container when no instance administrator can sign in.
     * <ul>
     *   <li>The route needs no session. The service refuses every request that has no valid one-time proof or did
     *       not arrive directly on a loopback connection.</li>
     *   <li>The fields of the request are not validated here. So a JSON body with a missing field gets the same
     *       refusal as any other request without a valid proof.</li>
     *   <li>The response holds a credential. Spring Security sends {@code Cache-Control: no-store} for every
     *       route, so the response is not cached. The request and the response are never written to a log.</li>
     * </ul>
     */
    @JsonView(Views.Public.class)
    @PostMapping
    public Mono<ResponseDTO<AccountRecoveryLinkResponse>> generateEmergencyRecoveryLink(
            @RequestBody EmergencyAccountRecoveryRequest request, ServerHttpRequest httpRequest) {
        return accountRecoveryService
                .generateEmergencyRecoveryLink(request, httpRequest)
                .map(link -> new ResponseDTO<>(HttpStatus.OK, link));
    }
}
