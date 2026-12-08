package com.appsmith.server.helpers;

import com.appsmith.server.exceptions.AppsmithError;
import com.appsmith.server.exceptions.AppsmithException;
import com.appsmith.server.helpers.AccountRecoveryProofVerifier.Refusal;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import reactor.test.StepVerifier;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The one-time proof of the emergency account recovery route. The proof file works for one request. A request that
 * did not arrive directly on a loopback connection is refused before the file is looked at.
 */
class AccountRecoveryProofVerifierTest {

    private static final String PROOF = "0123456789abcdef".repeat(4);
    private static final String OTHER_PROOF = "fedcba9876543210".repeat(4);

    @TempDir
    Path directory;

    private Path proofFile;
    private AccountRecoveryProofVerifier verifier;

    @BeforeEach
    void setUp() {
        proofFile = directory.resolve(AccountRecoveryProofVerifier.PROOF_FILE_NAME);
        verifier = new AccountRecoveryProofVerifier(directory.toString());
    }

    @Test
    void should_acceptProofAndDeleteFile_when_fileMatchesProof() throws IOException {
        // Given
        writeProofFile(PROOF, Instant.now().plusSeconds(30));

        // When
        Refusal refusal = verifier.consumeProofFile(PROOF).orElse(null);

        // Then
        assertThat(refusal).isNull();
        assertThat(proofFile).doesNotExist();
        assertThat(directory).isEmptyDirectory();
    }

    @Test
    void should_refuseSecondUse_when_proofWasAlreadyAccepted() throws IOException {
        // Given
        writeProofFile(PROOF, Instant.now().plusSeconds(30));
        assertThat(verifier.consumeProofFile(PROOF)).isEmpty();

        // When
        Refusal refusal = verifier.consumeProofFile(PROOF).orElse(null);

        // Then
        assertThat(refusal).isEqualTo(Refusal.FILE_NOT_READABLE);
    }

    @Test
    void should_refuseAndDeleteFile_when_proofDoesNotMatchFile() throws IOException {
        // Given
        writeProofFile(PROOF, Instant.now().plusSeconds(30));

        // When
        Refusal refusal = verifier.consumeProofFile(OTHER_PROOF).orElse(null);

        // Then
        assertThat(refusal).isEqualTo(Refusal.PROOF_MISMATCH);
        assertThat(proofFile).doesNotExist();
    }

    @ParameterizedTest(name = "proof is \"{0}\"")
    @ValueSource(
            strings = {
                "",
                "not-hex",
                // One character short.
                "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcde",
                // Upper case.
                "0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF"
            })
    void should_refuseAndDeleteFile_when_proofIsNot64LowercaseHexCharacters(String proof) throws IOException {
        // Given
        writeProofFile(PROOF, Instant.now().plusSeconds(30));

        // When
        Refusal refusal = verifier.consumeProofFile(proof).orElse(null);

        // Then
        assertThat(refusal).isEqualTo(Refusal.PROOF_MALFORMED);
        assertThat(proofFile).doesNotExist();
    }

    @Test
    void should_refuseAndDeleteFile_when_proofIsMissing() throws IOException {
        // Given
        writeProofFile(PROOF, Instant.now().plusSeconds(30));

        // When
        Refusal refusal = verifier.consumeProofFile(null).orElse(null);

        // Then
        assertThat(refusal).isEqualTo(Refusal.PROOF_MALFORMED);
        assertThat(proofFile).doesNotExist();
    }

    @Test
    void should_refuse_when_fileDoesNotExist() {
        // Given
        assertThat(proofFile).doesNotExist();

        // When
        Refusal refusal = verifier.consumeProofFile(PROOF).orElse(null);

        // Then
        assertThat(refusal).isEqualTo(Refusal.FILE_NOT_READABLE);
    }

    @Test
    void should_refuse_when_deadlineHasPassed() throws IOException {
        // Given
        writeProofFile(PROOF, Instant.now().minusSeconds(1));

        // When
        Refusal refusal = verifier.consumeProofFile(PROOF).orElse(null);

        // Then
        assertThat(refusal).isEqualTo(Refusal.DEADLINE_PASSED);
    }

    @ParameterizedTest(name = "deadline is {0} seconds ahead")
    @ValueSource(longs = {61, 120})
    void should_refuse_when_deadlineIsMoreThan60SecondsAhead(long secondsAhead) throws IOException {
        // Given
        writeProofFile(PROOF, Instant.now().plusSeconds(secondsAhead));

        // When
        Refusal refusal = verifier.consumeProofFile(PROOF).orElse(null);

        // Then
        assertThat(refusal).isEqualTo(Refusal.DEADLINE_TOO_FAR_AHEAD);
    }

    @Test
    void should_acceptProof_when_deadlineIs59SecondsAhead() throws IOException {
        // Given
        // The command sets the deadline 60 seconds ahead, and the request arrives a moment later.
        writeProofFile(PROOF, Instant.now().plusSeconds(59));

        // When
        Refusal refusal = verifier.consumeProofFile(PROOF).orElse(null);

        // Then
        assertThat(refusal).isNull();
    }

    @ParameterizedTest(name = "file mode is {0}")
    @ValueSource(strings = {"rw-r-----", "rw-r--r--", "rw-rw----", "r--------", "rwx------"})
    void should_refuse_when_fileModeIsNotOwnerReadAndWriteOnly(String mode) throws IOException {
        // Given
        writeProofFile(PROOF, Instant.now().plusSeconds(30));
        Files.setPosixFilePermissions(proofFile, PosixFilePermissions.fromString(mode));

        // When
        Refusal refusal = verifier.consumeProofFile(PROOF).orElse(null);

        // Then
        assertThat(refusal).isEqualTo(Refusal.FILE_MODE);
    }

    @Test
    void should_refuseAndKeepTarget_when_fileIsASymbolicLink() throws IOException {
        // Given
        Path target = directory.resolve("target.json");
        Files.writeString(target, proofFileContent(PROOF, Instant.now().plusSeconds(30)));
        Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("rw-------"));
        Files.createSymbolicLink(proofFile, target);

        // When
        Refusal refusal = verifier.consumeProofFile(PROOF).orElse(null);

        // Then
        assertThat(refusal).isEqualTo(Refusal.FILE_NOT_REGULAR);
        assertThat(target).exists();
    }

    @Test
    void should_refuse_when_fileIsADirectory() throws IOException {
        // Given
        Files.createDirectory(
                proofFile, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));

        // When
        Refusal refusal = verifier.consumeProofFile(PROOF).orElse(null);

        // Then
        assertThat(refusal).isEqualTo(Refusal.FILE_NOT_REGULAR);
    }

    @ParameterizedTest(name = "file content is {0}")
    @ValueSource(
            strings = {
                "",
                "not json",
                "[]",
                "{}",
                "{\"sha256\":\"abc\",\"expiresAt\":99999999999999}",
                "{\"sha256\":123,\"expiresAt\":99999999999999}",
                "{\"sha256\":\"5e884898da28047151d0e56f8dc6292773603d0d6aabbdd62a11ef721d1542d8\"}",
                "{\"sha256\":\"5e884898da28047151d0e56f8dc6292773603d0d6aabbdd62a11ef721d1542d8\",\"expiresAt\":\"soon\"}",
                "{\"sha256\":\"5e884898da28047151d0e56f8dc6292773603d0d6aabbdd62a11ef721d1542d8\",\"expiresAt\":1.5}"
            })
    void should_refuse_when_fileContentIsNotAProofRecord(String content) throws IOException {
        // Given
        writeFile(content);

        // When
        Refusal refusal = verifier.consumeProofFile(PROOF).orElse(null);

        // Then
        assertThat(refusal).isEqualTo(Refusal.FILE_CONTENT);
    }

    @Test
    void should_refuse_when_fileIsLargerThanAProofRecord() throws IOException {
        // Given
        String record = proofFileContent(PROOF, Instant.now().plusSeconds(30));
        writeFile(record + " ".repeat(4096));

        // When
        Refusal refusal = verifier.consumeProofFile(PROOF).orElse(null);

        // Then
        assertThat(refusal).isEqualTo(Refusal.FILE_CONTENT);
    }

    @Test
    void should_refuseMatchingProof_when_fileCannotBeDeleted() throws IOException {
        // Given
        writeProofFile(PROOF, Instant.now().plusSeconds(30));
        AccountRecoveryProofVerifier verifierThatCannotDelete = new AccountRecoveryProofVerifier(directory.toString()) {
            @Override
            void deleteProofFile(Path file) throws IOException {
                throw new IOException("the file cannot be deleted");
            }
        };

        // When
        Refusal refusal = verifierThatCannotDelete.consumeProofFile(PROOF).orElse(null);

        // Then
        assertThat(refusal).isEqualTo(Refusal.FILE_NOT_DELETED);
    }

    @Test
    void should_refuseMatchingProof_when_fileIsNotOwnedByTheUserOfThisProcess() throws IOException {
        // Given
        writeProofFile(PROOF, Instant.now().plusSeconds(30));
        // The test cannot create a file as another user. So the verifier is told that this process runs as one.
        UserPrincipal otherUser = () -> "another-user";
        AccountRecoveryProofVerifier verifierOfOtherUser = new AccountRecoveryProofVerifier(directory.toString()) {
            @Override
            UserPrincipal ownerOfNewFiles() {
                return otherUser;
            }
        };

        // When
        Refusal refusal = verifierOfOtherUser.consumeProofFile(PROOF).orElse(null);

        // Then
        assertThat(refusal).isEqualTo(Refusal.FILE_OWNER);
        assertThat(proofFile).exists();
    }

    @ParameterizedTest(name = "folder mode is {0}")
    @ValueSource(strings = {"rwxrwx---", "rwx---rwx", "rwxrwxrwx", "rwx-w----", "rwx----w-"})
    void should_refuseMatchingProof_when_folderCanBeWrittenByGroupOrOthers(String mode) throws IOException {
        // Given
        writeProofFile(PROOF, Instant.now().plusSeconds(30));
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString(mode));

        try {
            // When
            Refusal refusal = verifier.consumeProofFile(PROOF).orElse(null);

            // Then
            assertThat(refusal).isEqualTo(Refusal.DIRECTORY);
            assertThat(proofFile).exists();
        } finally {
            Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"));
        }
    }

    @ParameterizedTest(name = "folder mode is {0}")
    @ValueSource(strings = {"rwx------", "rwxr-xr-x"})
    void should_acceptMatchingProof_when_onlyTheOwnerCanWriteToTheFolder(String mode) throws IOException {
        // Given
        writeProofFile(PROOF, Instant.now().plusSeconds(30));
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString(mode));

        try {
            // When
            Refusal refusal = verifier.consumeProofFile(PROOF).orElse(null);

            // Then
            assertThat(refusal).isNull();
        } finally {
            Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"));
        }
    }

    @Test
    void should_refuseMatchingProof_when_folderPathIsASymbolicLink() throws IOException {
        // Given
        writeProofFile(PROOF, Instant.now().plusSeconds(30));
        Path link = Files.createSymbolicLink(directory.resolveSibling(directory.getFileName() + "-link"), directory);
        AccountRecoveryProofVerifier verifierThroughLink = new AccountRecoveryProofVerifier(link.toString());

        try {
            // When
            Refusal refusal = verifierThroughLink.consumeProofFile(PROOF).orElse(null);

            // Then
            assertThat(refusal).isEqualTo(Refusal.DIRECTORY);
            assertThat(proofFile).exists();
        } finally {
            Files.deleteIfExists(link);
        }
    }

    @Test
    void should_refuseMatchingProof_when_folderDoesNotExist() {
        // Given
        AccountRecoveryProofVerifier verifierWithoutFolder =
                new AccountRecoveryProofVerifier(directory.resolve("missing").toString());

        // When
        Refusal refusal = verifierWithoutFolder.consumeProofFile(PROOF).orElse(null);

        // Then
        assertThat(refusal).isEqualTo(Refusal.DIRECTORY);
    }

    @Test
    void should_refuseMatchingProof_when_fileIsReplacedWhileItIsRead() throws IOException {
        // Given
        String content = proofFileContent(PROOF, Instant.now().plusSeconds(30));
        writeFile(content);
        AccountRecoveryProofVerifier verifierWithSwap = new AccountRecoveryProofVerifier(directory.toString()) {
            @Override
            byte[] readProofFile(Path file) throws IOException {
                byte[] read = super.readProofFile(file);
                // Another file takes the place of the one that was checked, with the same content and mode.
                Path replacement = Files.createTempFile(directory, "replacement-", ".json");
                Files.writeString(replacement, content, StandardCharsets.UTF_8);
                Files.move(replacement, file, StandardCopyOption.REPLACE_EXISTING);
                return read;
            }
        };

        // When
        Refusal refusal = verifierWithSwap.consumeProofFile(PROOF).orElse(null);

        // Then
        assertThat(refusal).isEqualTo(Refusal.FILE_CHANGED);
    }

    @Test
    void should_acceptExactlyOneRequest_when_severalThreadsPresentTheSameProofAtOnce() throws Exception {
        // Given
        int threads = 8;
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        try {
            for (int round = 0; round < 25; round++) {
                writeProofFile(PROOF, Instant.now().plusSeconds(30));
                CountDownLatch start = new CountDownLatch(1);
                List<Future<Boolean>> results = new ArrayList<>();
                for (int thread = 0; thread < threads; thread++) {
                    results.add(executor.submit(() -> {
                        start.await();
                        return verifier.consumeProofFile(PROOF).isEmpty();
                    }));
                }

                // When
                start.countDown();
                int accepted = 0;
                for (Future<Boolean> result : results) {
                    if (result.get(30, TimeUnit.SECONDS)) {
                        accepted++;
                    }
                }

                // Then
                assertThat(accepted).as("accepted requests in round %d", round).isEqualTo(1);
            }
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void should_refuseWithGenericErrorAndKeepFile_when_requestHasNoServerConnection() throws IOException {
        // Given
        writeProofFile(PROOF, Instant.now().plusSeconds(30));
        MockServerHttpRequest request = MockServerHttpRequest.post("/internal/v1/account-recovery")
                .remoteAddress(new InetSocketAddress(InetAddress.getLoopbackAddress(), 50000))
                .build();

        // When
        StepVerifier.create(verifier.verify(request, PROOF))
                // Then
                .expectErrorSatisfies(error -> {
                    assertThat(error).isInstanceOf(AppsmithException.class);
                    assertThat(((AppsmithException) error).getError())
                            .isEqualTo(AppsmithError.ACCOUNT_RECOVERY_PROOF_REJECTED);
                    assertThat(error).hasMessage(AppsmithError.ACCOUNT_RECOVERY_PROOF_REJECTED.getMessage());
                })
                .verify();
        assertThat(proofFile).exists();
    }

    @Test
    void should_acceptConnection_when_peerIsLoopbackAndNoForwardingHeaderIsSent() {
        // Given
        InetSocketAddress peer = new InetSocketAddress(InetAddress.getLoopbackAddress(), 50000);

        // When
        boolean accepted =
                AccountRecoveryProofVerifier.isDirectLoopbackConnection(peer, List.of("Host", "Content-Type"));

        // Then
        assertThat(accepted).isTrue();
    }

    @ParameterizedTest(name = "peer is {0}")
    @ValueSource(strings = {"10.0.0.5", "192.168.1.20", "203.0.113.7", "0.0.0.0", "fe80::1", "2001:db8::1"})
    void should_refuseConnection_when_peerIsNotLoopback(String address) throws UnknownHostException {
        // Given
        InetSocketAddress peer = new InetSocketAddress(InetAddress.getByName(address), 50000);

        // When
        boolean accepted = AccountRecoveryProofVerifier.isDirectLoopbackConnection(peer, List.of("Host"));

        // Then
        assertThat(accepted).isFalse();
    }

    @Test
    void should_refuseConnection_when_peerAddressIsUnknown() {
        // Given
        InetSocketAddress unresolved = InetSocketAddress.createUnresolved("localhost", 50000);

        // When
        boolean acceptedWithoutPeer = AccountRecoveryProofVerifier.isDirectLoopbackConnection(null, List.of("Host"));
        boolean acceptedUnresolved =
                AccountRecoveryProofVerifier.isDirectLoopbackConnection(unresolved, List.of("Host"));

        // Then
        assertThat(acceptedWithoutPeer).isFalse();
        assertThat(acceptedUnresolved).isFalse();
    }

    @ParameterizedTest(name = "header is {0}")
    @ValueSource(
            strings = {
                "X-Forwarded-For",
                "x-forwarded-for",
                "Forwarded",
                "FORWARDED",
                "X-Forwarded-Host",
                "X-Forwarded-Proto"
            })
    void should_refuseConnection_when_loopbackRequestCarriesAForwardingHeader(String header) {
        // Given
        InetSocketAddress peer = new InetSocketAddress(InetAddress.getLoopbackAddress(), 50000);

        // When
        boolean accepted = AccountRecoveryProofVerifier.isDirectLoopbackConnection(peer, List.of("Host", header));

        // Then
        assertThat(accepted).isFalse();
    }

    private void writeProofFile(String proof, Instant expiresAt) throws IOException {
        writeFile(proofFileContent(proof, expiresAt));
    }

    private void writeFile(String content) throws IOException {
        Files.writeString(proofFile, content, StandardCharsets.UTF_8);
        Files.setPosixFilePermissions(proofFile, PosixFilePermissions.fromString("rw-------"));
    }

    private static String proofFileContent(String proof, Instant expiresAt) {
        try {
            byte[] digest =
                    MessageDigest.getInstance("SHA-256").digest(HexFormat.of().parseHex(proof));
            return "{\"sha256\":\"" + HexFormat.of().formatHex(digest) + "\",\"expiresAt\":" + expiresAt.toEpochMilli()
                    + "}";
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
