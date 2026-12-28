package com.appsmith.server.services.ce;

import com.appsmith.server.domains.User;
import com.appsmith.server.dtos.McpTokenResponseDTO;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public interface McpTokenServiceCE {

    // name is optional (the user-facing key label); a blank/null name is defaulted to "Token created <date>".
    // keySpanDays should be one of 30, 60, 90, 180, 365. It defaults to 30, if absent.
    Mono<McpTokenResponseDTO> create(User user, String name, Integer keySpanDays);

    default Mono<McpTokenResponseDTO> create(User user, String name) {
        return create(user, name, null);
    }

    Flux<McpTokenResponseDTO> list(User user);

    Mono<McpTokenResponseDTO> rotate(User user, String keyId);

    Mono<Boolean> revoke(User user, String keyId);

    Mono<User> authenticate(String userKey);

    /**
     * Revokes every MCP key of the account and its active tokens, and removes them from the auth cache, so the keys
     * read as revoked and free their places. It does not decide what is accepted: a token stops being accepted when
     * the account's generation is raised ({@code User.mcpTokenGeneration}). Fails when a key or token cannot be
     * written. Safe to repeat.
     */
    Mono<Void> revokeAllOfUser(String userId);

    // Checks the token against the auth cache only and never reads the token store. Empty when the cache holds no
    // live entry that matches the token. The cache is written only after the store accepted the same token.
    Mono<User> authenticateCached(String userKey);
}
