package com.appsmith.server.services.ce;

import com.appsmith.server.dtos.AccountRecoveryLinkRequest;
import com.appsmith.server.dtos.AccountRecoveryLinkResponse;
import com.appsmith.server.dtos.EmergencyAccountRecoveryRequest;
import org.springframework.http.server.reactive.ServerHttpRequest;
import reactor.core.publisher.Mono;

public interface AccountRecoveryServiceCE {

    /**
     * Generates a one-time recovery link for another account, for an instance administrator who re-enters their own
     * password. No email is sent. The administrator hands the link to the account holder.
     *
     * @param origin the Origin header of the request
     */
    Mono<AccountRecoveryLinkResponse> generateRecoveryLink(AccountRecoveryLinkRequest request, String origin);

    /**
     * Generates a one-time recovery link for an instance administrator, for the emergency command
     * {@code appsmithctl recover-account}. Nobody is signed in. The request must carry a valid one-time proof
     * and arrive directly on a loopback connection. No email is sent.
     *
     * @param httpRequest the HTTP request, to check the connection it arrived on
     */
    Mono<AccountRecoveryLinkResponse> generateEmergencyRecoveryLink(
            EmergencyAccountRecoveryRequest request, ServerHttpRequest httpRequest);
}
