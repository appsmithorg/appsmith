package com.appsmith.server.solutions;

import com.appsmith.server.helpers.EnvFileLock;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

/**
 * Runs in a separate JVM so tests can check that {@link EnvFileLock} works between processes, like pods that share one
 * env file. It prints {@link #LOCKED} once it holds the lock.
 *
 * <ul>
 *   <li>{@code hold <envFile> <millis>}: holds the lock for {@code millis}, then exits.
 *   <li>{@code append <envFile> <millis> <line>}: under the lock, reads the env file, waits {@code millis}, then writes
 *       what it read plus {@code line}. A writer that does not wait for the lock loses its change.
 *   <li>{@code partial <envFile> <millis> <partialLine> <fullLine>}: under the lock, writes what it read plus
 *       {@code partialLine} (a cut-off write), then prints {@link #LOCKED}, waits {@code millis}, and writes what it
 *       read plus {@code fullLine}. A reader that does not wait for the lock can see the cut-off value.
 * </ul>
 */
public final class EnvFileLockChildProcess {

    static final String LOCKED = "LOCKED";

    private EnvFileLockChildProcess() {}

    public static void main(String[] args) throws IOException {
        String mode = args[0];
        Path envFile = Path.of(args[1]);
        long millis = Long.parseLong(args[2]);
        EnvFileLock.withLock(
                envFile,
                TimeUnit.SECONDS.toMillis(30),
                () -> {
                    String before = Files.readString(envFile);
                    if ("partial".equals(mode)) {
                        // Stop part way through the write, so the env file holds a cut-off secret line.
                        Files.writeString(envFile, before + args[3], StandardCharsets.UTF_8);
                    }
                    System.out.println(LOCKED);
                    System.out.flush();
                    sleep(millis);
                    if ("append".equals(mode)) {
                        Files.writeString(envFile, before + args[3] + "\n", StandardCharsets.UTF_8);
                    } else if ("partial".equals(mode)) {
                        Files.writeString(envFile, before + args[4] + "\n", StandardCharsets.UTF_8);
                    }
                    return null;
                },
                (reason, cause) -> {
                    throw new IOException("Child process could not take the lock: " + reason, cause);
                });
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
