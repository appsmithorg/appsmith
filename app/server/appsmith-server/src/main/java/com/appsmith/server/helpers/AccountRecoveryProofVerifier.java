package com.appsmith.server.helpers;

import com.appsmith.server.exceptions.AppsmithError;
import com.appsmith.server.exceptions.AppsmithException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpRequestDecorator;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.netty.http.server.HttpServerRequest;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.UserPrincipal;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Decides whether a request to the emergency account recovery route comes from {@code appsmithctl recover-account}.
 * The route has no session and no password, so this check is its only gate.
 * <p>
 * The command proves itself with a one-time proof:
 * <ol>
 *   <li>It creates 32 random bytes, the proof.</li>
 *   <li>It writes the SHA-256 of the proof and a deadline to the proof file in the proof folder.</li>
 *   <li>It sends the proof in the request.</li>
 * </ol>
 * So a valid request shows two things: its sender can connect to the loopback address of the server, and its sender
 * can write a file in the proof folder as the user of this process.
 * <p>
 * A request passes only when all of these hold. They are checked in this order:
 * <ul>
 *   <li>It arrived directly on a loopback connection, with no forwarding header.</li>
 *   <li>The proof folder is a directory and not a symbolic link, and neither the group nor others can write to
 *       it.</li>
 *   <li>The proof file is a regular file and not a symbolic link, with mode 0600.</li>
 *   <li>The proof file and the proof folder are owned by the user of this process.</li>
 *   <li>The file is the same file, with the same owner and mode, after its content was read.</li>
 *   <li>The deadline in the file is in the future, and at most 60 seconds ahead.</li>
 *   <li>The file could be deleted. So one file works for one request, whether the proof is right or wrong.</li>
 *   <li>The SHA-256 of the proof in the request equals the one in the file.</li>
 *   <li>The deadline is still in the future after the file was deleted and the proof was compared.</li>
 * </ul>
 * Limits of these checks:
 * <ul>
 *   <li>Only the proof folder itself is checked, not its parent folders.</li>
 *   <li>One file works once within this process. Two servers that share one proof folder are not covered.</li>
 * </ul>
 * Every other request fails with {@link AppsmithError#ACCOUNT_RECOVERY_PROOF_REJECTED}. The error never says which
 * check failed. A warning names the failed check, and holds no proof, hash or path. No setting turns a check off.
 */
@Slf4j
@Component
public class AccountRecoveryProofVerifier {

    /** Keep in sync with {@code PROOF_FILE_NAME} in {@code app/client/packages/rts/src/ctl/recover_account.ts}. */
    public static final String PROOF_FILE_NAME = "account-recovery-proof.json";

    /** Keep in sync with {@code PROOF_LIFETIME_MS} in {@code recover_account.ts}. */
    static final Duration MAX_TIME_TO_DEADLINE = Duration.ofSeconds(60);

    private static final int MAX_FILE_SIZE_IN_BYTES = 1024;
    private static final Pattern SHA_256_HEX = Pattern.compile("[0-9a-f]{64}");
    private static final Set<PosixFilePermission> OWNER_READ_AND_WRITE =
            Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);
    private static final String FORWARDED_HEADER = "Forwarded";
    private static final String X_FORWARDED_HEADER_PREFIX = "X-Forwarded-";
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    /** The check that failed. The name goes to the log only, never to the response. */
    enum Refusal {
        NOT_A_DIRECT_LOOPBACK_REQUEST,
        DIRECTORY,
        FILE_NOT_READABLE,
        FILE_NOT_REGULAR,
        FILE_OWNER,
        FILE_MODE,
        FILE_CHANGED,
        FILE_CONTENT,
        DEADLINE_PASSED,
        DEADLINE_TOO_FAR_AHEAD,
        FILE_NOT_DELETED,
        PROOF_MALFORMED,
        PROOF_MISMATCH
    }

    private final Path proofDirectory;

    public AccountRecoveryProofVerifier(@Value("${appsmith.account.recovery.proof.dir}") String proofDirectory) {
        this.proofDirectory = Path.of(proofDirectory);
    }

    /**
     * Completes when the request passes every check. Otherwise fails with
     * {@link AppsmithError#ACCOUNT_RECOVERY_PROOF_REJECTED}.
     * <ul>
     *   <li>A request that did not arrive directly on a loopback connection is refused first. The proof file is
     *       not read or deleted for it.</li>
     *   <li>The file is read on a thread that may block, not on an event loop thread.</li>
     * </ul>
     */
    public Mono<Void> verify(ServerHttpRequest request, String proof) {
        if (!isDirectLoopbackRequest(request)) {
            return refuse(Refusal.NOT_A_DIRECT_LOOPBACK_REQUEST);
        }
        return Mono.fromCallable(() -> consumeProofFile(proof))
                .subscribeOn(Schedulers.boundedElastic())
                .flatMap(refusal -> refusal.isPresent() ? refuse(refusal.get()) : Mono.empty());
    }

    private static Mono<Void> refuse(Refusal refusal) {
        log.warn("Emergency account recovery request refused. Failed check: {}", refusal);
        return Mono.error(new AppsmithException(AppsmithError.ACCOUNT_RECOVERY_PROOF_REJECTED));
    }

    /**
     * Reads the connection from the Reactor Netty request, not from the Spring request.
     * <ul>
     *   <li>The server runs with {@code server.forward-headers-strategy=NATIVE} and a
     *       {@code ForwardedHeaderTransformer}. For a request with forwarding headers, both replace the remote
     *       address of the Spring request with the address in the header, and the transformer removes the headers.
     *       So the Spring request cannot show where a request came from.</li>
     *   <li>A request that is not a Reactor Netty request is refused.</li>
     * </ul>
     */
    private static boolean isDirectLoopbackRequest(ServerHttpRequest request) {
        Object nativeRequest;
        try {
            nativeRequest = ServerHttpRequestDecorator.getNativeRequest(request);
        } catch (IllegalArgumentException | IllegalStateException e) {
            return false;
        }
        return nativeRequest instanceof HttpServerRequest nettyRequest
                && isDirectLoopbackConnection(
                        nettyRequest.connectionRemoteAddress(),
                        nettyRequest.requestHeaders().names());
    }

    /**
     * @param peer        the address at the other end of the socket
     * @param headerNames the names of the headers as they arrived on the socket
     * @return true when the peer is a loopback address and no header is {@code Forwarded} or starts with
     *         {@code X-Forwarded-}. Caddy adds such headers to every request it passes on, so a request that came
     *         through Caddy is refused.
     */
    static boolean isDirectLoopbackConnection(SocketAddress peer, Iterable<String> headerNames) {
        if (!(peer instanceof InetSocketAddress address)
                || address.getAddress() == null
                || !address.getAddress().isLoopbackAddress()) {
            return false;
        }
        for (String name : headerNames) {
            if (FORWARDED_HEADER.equalsIgnoreCase(name)
                    || name.regionMatches(true, 0, X_FORWARDED_HEADER_PREFIX, 0, X_FORWARDED_HEADER_PREFIX.length())) {
                return false;
            }
        }
        return true;
    }

    /**
     * Checks the proof folder and the proof file, deletes the file, and then compares the proof. This call blocks.
     * <ul>
     *   <li>Only one thread runs this method at a time. Without that, two requests could both read the file before
     *       either deletes it, and a delete does not fail for the second request on every file system.</li>
     *   <li>The file is deleted before the proof is compared, so a wrong proof also uses up the file.</li>
     *   <li>When the file cannot be deleted, the request is refused, also when the proof is right.</li>
     *   <li>A file that fails a check before the delete step is left as it is.</li>
     *   <li>An error while the folder or the file is read counts as a refusal.</li>
     *   <li>The delete step can take time. So the deadline is checked again as the last step, and a proof that
     *       expired in the meantime is refused.</li>
     * </ul>
     *
     * @return the check that failed, or empty when the proof is accepted
     */
    synchronized Optional<Refusal> consumeProofFile(String proof) {
        Path file = proofDirectory.resolve(PROOF_FILE_NAME);
        ProofRecord record;
        try {
            PosixFileAttributes directoryAttributes = readProofDirectoryAttributes();
            record = readProofRecord(file, directoryAttributes);
        } catch (RefusedException e) {
            return Optional.of(e.refusal);
        } catch (IOException | RuntimeException e) {
            return Optional.of(Refusal.FILE_NOT_READABLE);
        }

        try {
            deleteProofFile(file);
        } catch (IOException | RuntimeException e) {
            return Optional.of(Refusal.FILE_NOT_DELETED);
        }

        if (proof == null || !SHA_256_HEX.matcher(proof).matches()) {
            return Optional.of(Refusal.PROOF_MALFORMED);
        }
        byte[] digest = sha256(HexFormat.of().parseHex(proof));
        if (!MessageDigest.isEqual(digest, record.sha256())) {
            return Optional.of(Refusal.PROOF_MISMATCH);
        }
        if (!Instant.now().isBefore(record.deadline())) {
            return Optional.of(Refusal.DEADLINE_PASSED);
        }
        return Optional.empty();
    }

    /**
     * Returns the attributes of the proof folder, after the checks that need no owner.
     * <ul>
     *   <li>The path must be a directory. A symbolic link is not followed, so it is refused.</li>
     *   <li>Neither the group nor others may write to it. A user who can write to the folder can replace the
     *       proof file.</li>
     *   <li>A folder that does not exist or cannot be read is refused.</li>
     * </ul>
     * The image creates the folder at startup as the user of the container, with mode 0755. That also holds when
     * the container runs as an arbitrary user id, because every process in it has that user id.
     */
    private PosixFileAttributes readProofDirectoryAttributes() throws RefusedException {
        PosixFileAttributes attributes;
        try {
            attributes = Files.readAttributes(proofDirectory, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (IOException | RuntimeException e) {
            throw new RefusedException(Refusal.DIRECTORY);
        }
        if (!attributes.isDirectory()
                || attributes.permissions().contains(PosixFilePermission.GROUP_WRITE)
                || attributes.permissions().contains(PosixFilePermission.OTHERS_WRITE)) {
            throw new RefusedException(Refusal.DIRECTORY);
        }
        return attributes;
    }

    /**
     * Returns the SHA-256 and the deadline in the proof file, after the checks on the file, its owner and its
     * deadline.
     */
    private ProofRecord readProofRecord(Path file, PosixFileAttributes directoryAttributes)
            throws IOException, RefusedException {
        // A symbolic link is not followed, so it is not a regular file here.
        PosixFileAttributes attributes =
                Files.readAttributes(file, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isRegularFile()) {
            throw new RefusedException(Refusal.FILE_NOT_REGULAR);
        }
        // The owner is asked for only now, so a request without a proof file writes nothing to the folder.
        UserPrincipal owner = ownerOfNewFiles();
        if (!attributes.owner().equals(owner)) {
            throw new RefusedException(Refusal.FILE_OWNER);
        }
        if (!directoryAttributes.owner().equals(owner)) {
            throw new RefusedException(Refusal.DIRECTORY);
        }
        if (!attributes.permissions().equals(OWNER_READ_AND_WRITE)) {
            throw new RefusedException(Refusal.FILE_MODE);
        }
        if (attributes.size() > MAX_FILE_SIZE_IN_BYTES) {
            throw new RefusedException(Refusal.FILE_CONTENT);
        }

        byte[] content = readProofFile(file);

        // The checks above looked at a path, and the read opened that path again. A file that took the place of the
        // checked one in between has another file key.
        PosixFileAttributes attributesAfterRead =
                Files.readAttributes(file, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (attributes.fileKey() == null
                || !attributes.fileKey().equals(attributesAfterRead.fileKey())
                || !attributes.owner().equals(attributesAfterRead.owner())
                || !attributes.permissions().equals(attributesAfterRead.permissions())) {
            throw new RefusedException(Refusal.FILE_CHANGED);
        }

        JsonNode record;
        try {
            record = OBJECT_MAPPER.readTree(content);
        } catch (JsonProcessingException e) {
            throw new RefusedException(Refusal.FILE_CONTENT);
        }
        JsonNode sha256 = record == null ? null : record.get("sha256");
        JsonNode expiresAt = record == null ? null : record.get("expiresAt");
        if (content.length > MAX_FILE_SIZE_IN_BYTES
                || sha256 == null
                || !sha256.isTextual()
                || !SHA_256_HEX.matcher(sha256.textValue()).matches()
                || expiresAt == null
                || !expiresAt.isIntegralNumber()
                || !expiresAt.canConvertToLong()) {
            throw new RefusedException(Refusal.FILE_CONTENT);
        }

        Instant now = Instant.now();
        Instant deadline = Instant.ofEpochMilli(expiresAt.longValue());
        if (!now.isBefore(deadline)) {
            throw new RefusedException(Refusal.DEADLINE_PASSED);
        }
        if (deadline.isAfter(now.plus(MAX_TIME_TO_DEADLINE))) {
            throw new RefusedException(Refusal.DEADLINE_TOO_FAR_AHEAD);
        }
        return new ProofRecord(HexFormat.of().parseHex(sha256.textValue()), deadline);
    }

    /** Reads the proof file without following a symbolic link. Not private, so a test can replace it. */
    byte[] readProofFile(Path file) throws IOException {
        try (InputStream input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            return input.readNBytes(MAX_FILE_SIZE_IN_BYTES + 1);
        }
    }

    /** Deletes the proof file. Not private, so a test can replace it. */
    void deleteProofFile(Path file) throws IOException {
        Files.delete(file);
    }

    /**
     * Returns the owner that a file gets when this process creates it in the proof folder. The proof file and the
     * proof folder must have the same owner. The owner is read from a new file because Java has no call for the
     * user id of the process, and a lookup by user name fails for a user that has no name in the container. Not
     * private, so a test can replace it.
     */
    UserPrincipal ownerOfNewFiles() throws IOException {
        Path probe = Files.createTempFile(proofDirectory, "account-recovery-owner-", ".tmp");
        try {
            return Files.getOwner(probe, LinkOption.NOFOLLOW_LINKS);
        } finally {
            Files.deleteIfExists(probe);
        }
    }

    private static byte[] sha256(byte[] bytes) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(bytes);
        } catch (NoSuchAlgorithmException e) {
            // Every Java runtime has SHA-256.
            throw new IllegalStateException(e);
        }
    }

    /** What a proof file holds, after its checks: the SHA-256 of the proof, and the deadline of the proof. */
    private record ProofRecord(byte[] sha256, Instant deadline) {}

    private static final class RefusedException extends Exception {
        private final Refusal refusal;

        private RefusedException(Refusal refusal) {
            super(refusal.name(), null, false, false);
            this.refusal = refusal;
        }
    }
}
