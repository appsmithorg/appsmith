package com.appsmith.server.repositories.ce;

import com.appsmith.server.domains.PasswordResetToken;
import com.appsmith.server.repositories.BaseRepository;
import reactor.core.publisher.Mono;

import java.time.Instant;

public interface PasswordResetTokenRepositoryCE extends BaseRepository<PasswordResetToken, String> {

    Mono<PasswordResetToken> findByEmailAndOrganizationId(String email, String organizationId);

    /**
     * Deletes the token only while it still holds the given hash and expires after the given time, in one database
     * operation. Returns the number of documents deleted: 1 for the request that uses the token, 0 when the token
     * expired or another request used or replaced it first.
     */
    Mono<Long> deleteByIdAndTokenHashAndExpiresAtAfter(String id, String tokenHash, Instant time);
}
