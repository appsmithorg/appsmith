package com.appsmith.server.authentication.handlers.ce;

import com.appsmith.server.domains.User;
import com.appsmith.server.exceptions.AppsmithError;
import com.appsmith.server.exceptions.AppsmithException;
import com.appsmith.server.helpers.ce.bridge.Bridge;
import com.appsmith.server.repositories.UserRepository;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

/** The refusal of a blocked account at an OAuth2 or OIDC sign-in. */
@Slf4j
final class BlockedUserSignIn {

    private BlockedUserSignIn() {}

    /**
     * Refuses a blocked account with the generic sign-in error. The error is an {@link AppsmithException}, so
     * {@code checkAndCreateUser} turns it into an OAuth2 authentication error, and the login page shows its generic
     * error.
     */
    static Mono<User> refuseBlocked(User user) {
        if (user.isBlocked()) {
            return refusal(user);
        }
        return Mono.just(user);
    }

    /**
     * Enables an account that is not enabled yet, such as an invited one. The write applies only while the account is
     * not blocked, so a block set after the account was read stays, and the sign-in is refused as in
     * {@link #refuseBlocked}.
     */
    static Mono<User> enableUnlessBlocked(UserRepository repository, User user) {
        return repository
                .updateUnlessBlocked(user.getId(), Bridge.update().set(User.Fields.isEnabled, true))
                .flatMap(updated -> {
                    if (!Boolean.TRUE.equals(updated)) {
                        return refusal(user);
                    }
                    user.setIsEnabled(true);
                    return Mono.just(user);
                });
    }

    private static Mono<User> refusal(User user) {
        log.warn("SSO sign-in refused: user {} is blocked", user.getId());
        return Mono.error(new AppsmithException(AppsmithError.UNAUTHORIZED_ACCESS));
    }
}
