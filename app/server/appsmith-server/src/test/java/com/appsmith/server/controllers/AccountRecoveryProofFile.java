package com.appsmith.server.controllers;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.HexFormat;

/**
 * Writes the proof file of the emergency account recovery route the way {@code appsmithctl recover-account} does, for
 * the tests of that route.
 */
final class AccountRecoveryProofFile {

    private static final String DIRECTORY_NAME = "appsmith-account-recovery-test";

    /**
     * Points the server at the proof folder of the tests. The test classes of the route use the same text, so they
     * share one Spring context.
     */
    static final String DIRECTORY_PROPERTY = "appsmith.account.recovery.proof.dir=${java.io.tmpdir}/" + DIRECTORY_NAME;

    static final Path DIRECTORY = Path.of(System.getProperty("java.io.tmpdir"), DIRECTORY_NAME);
    static final Path FILE = DIRECTORY.resolve("account-recovery-proof.json");

    private static final SecureRandom RANDOM = new SecureRandom();

    private AccountRecoveryProofFile() {}

    /** Returns a new proof: 32 random bytes as 64 lowercase hex characters. */
    static String newProof() {
        byte[] proof = new byte[32];
        RANDOM.nextBytes(proof);
        return HexFormat.of().formatHex(proof);
    }

    /** Writes the proof file for the proof, with mode 0600. Replaces a file that is already there. */
    static void write(String proof, Instant expiresAt) {
        writeContent(content(proof, expiresAt));
    }

    static void writeContent(String content) {
        try {
            Files.createDirectories(DIRECTORY);
            // The server refuses a folder that the group or others can write to, whatever the umask of the build is.
            Files.setPosixFilePermissions(DIRECTORY, PosixFilePermissions.fromString("rwx------"));
            Files.deleteIfExists(FILE);
            Files.writeString(FILE, content, StandardCharsets.UTF_8);
            Files.setPosixFilePermissions(FILE, PosixFilePermissions.fromString("rw-------"));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static String content(String proof, Instant expiresAt) {
        try {
            byte[] digest =
                    MessageDigest.getInstance("SHA-256").digest(HexFormat.of().parseHex(proof));
            return "{\"sha256\":\"" + HexFormat.of().formatHex(digest) + "\",\"expiresAt\":" + expiresAt.toEpochMilli()
                    + "}";
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Removes everything a test left in the proof folder. */
    static void clear() {
        try {
            if (!Files.isDirectory(DIRECTORY)) {
                return;
            }
            try (var files = Files.list(DIRECTORY)) {
                for (Path file : files.toList()) {
                    Files.deleteIfExists(file);
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
