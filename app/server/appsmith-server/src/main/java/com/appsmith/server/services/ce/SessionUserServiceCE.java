package com.appsmith.server.services.ce;

import com.appsmith.server.domains.User;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.util.function.Tuple2;

import java.util.List;

public interface SessionUserServiceCE {

    Mono<User> getCurrentUser();

    Mono<User> refreshCurrentUser(ServerWebExchange exchange);

    Mono<Void> logoutAllSessions(String email);

    /**
     * Ends every session that is signed in to the account with this ID, except the session with
     * {@code keptSessionId}, which may be null. Matches by ID, so an account with the same email in another
     * organization keeps its sessions. Fails when the session store cannot be read or written.
     */
    Mono<Void> logoutSessionsOfUser(String userId, String keptSessionId);

    /** Whether the session with this ID is in the session store now. Fails when the store cannot be read. */
    Mono<Boolean> isSessionStored(String sessionId);

    Mono<List<String>> getSessionKeysByUserEmail(String email);

    Mono<Long> deleteSessionsByKeys(List<String> keys);

    Flux<Tuple2<String, User>> getSessionKeysWithUserSessions();
}
