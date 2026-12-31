package com.appsmith.server.repositories.ce;

import com.appsmith.server.domains.LoginSource;
import com.appsmith.server.domains.User;
import com.appsmith.server.helpers.ce.bridge.BridgeUpdate;
import com.appsmith.server.repositories.AppsmithRepository;
import org.springframework.data.mongodb.core.query.UpdateDefinition;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public interface CustomUserRepositoryCE extends AppsmithRepository<User> {

    Mono<User> findByEmailAndOrganizationId(String email, String organizationId);

    Mono<Boolean> isUsersEmpty();

    Mono<Boolean> hasNoActivatedUser();

    /**
     * Enables the account only while it is still not enabled and not blocked, and sets its password and sign-in source
     * in the same write.
     *
     * @return true when this call enabled the account. False when the account is already enabled, is blocked, is
     *     deleted, or does not exist.
     */
    Mono<Boolean> activatePendingAccount(String id, String encodedPassword, LoginSource source);

    /**
     * Applies the update, and sets {@code updatedAt}, in one write that matches only while the account is not blocked
     * ({@link User#isBlocked()}). A sign-in path writes the account it checked with this method, not by saving its
     * copy: a save replaces the whole document, so it would undo a block set after the copy was read.
     *
     * @return true when the account was not blocked and was updated. False when it is blocked, is deleted, or does
     *     not exist.
     */
    Mono<Boolean> updateUnlessBlocked(String id, BridgeUpdate update);

    /**
     * Atomically claims the super user creation slot using MongoDB's findAndModify with upsert.
     * Only the first caller wins — subsequent callers see the existing sentinel document and are rejected.
     * This eliminates the TOCTOU race condition in the super user creation flow.
     *
     * @return Mono<Boolean> — true if this caller successfully claimed the slot, false otherwise.
     */
    Mono<Boolean> claimSuperUserCreationSlot();

    /**
     * Releases a previously claimed super user creation slot by removing the sentinel document.
     * Called when the super user creation flow fails after claiming the slot, so that a subsequent
     * legitimate attempt can succeed.
     */
    Mono<Void> releaseSuperUserCreationSlot();

    Flux<String> getSystemGeneratedUserEmails(String organizationId);

    Mono<Integer> updateById(String id, UpdateDefinition updateObj);

    /**
     * Counts users that are not deleted and not system generated, for support diagnostics.
     *
     * <p>No ACL. Call only behind the super-user check in {@code SupportDiagnosticsServiceCEImpl}.
     */
    Mono<Long> countForDiagnostics();
}
