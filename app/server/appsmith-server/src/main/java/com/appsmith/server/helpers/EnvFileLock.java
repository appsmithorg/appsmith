package com.appsmith.server.helpers;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.TimeUnit;

/**
 * Lets one writer at a time read, change and write the env file, across threads and across processes (for example,
 * pods that share one {@code docker.env}).
 *
 * <p>The lock is a separate file next to the env file. Locking the env file itself would not work: writing it opens
 * and closes the file again, and closing any handle releases this process's lock on that file.
 */
public final class EnvFileLock {

    /** Java file locks belong to the whole JVM, so threads in this JVM also take this monitor. */
    private static final Object JVM_LOCK = new Object();

    private static final long RETRY_MILLIS = 100;

    /** Why the lock was not taken. */
    public enum Unavailable {
        /** Another process held the lock for the whole wait. */
        TIMED_OUT,
        /**
         * The lock file could not be opened or locked. For example, the directory is not writable, or the file system
         * does not support locks (an NFS mount with {@code nolock}).
         */
        NOT_SUPPORTED
    }

    @FunctionalInterface
    public interface Work<T> {
        T run() throws IOException;
    }

    @FunctionalInterface
    public interface Fallback<T> {
        T run(Unavailable reason, Exception cause) throws IOException;
    }

    private EnvFileLock() {}

    public static Path lockFileFor(Path envFile) {
        return envFile.resolveSibling("." + envFile.getFileName() + ".lock");
    }

    /**
     * Runs {@code work} while holding the lock for {@code envFile}. If the lock is not taken within {@code waitMillis},
     * runs {@code fallback} instead. The fallback still runs inside the in-JVM monitor, so threads in this JVM never
     * overlap.
     *
     * <p>The lock is not reentrant. Do not call this again from inside {@code work} or {@code fallback}: Java throws
     * {@link java.nio.channels.OverlappingFileLockException} when one JVM locks the same file twice.
     */
    public static <T> T withLock(Path envFile, long waitMillis, Work<T> work, Fallback<T> fallback) throws IOException {
        Path lockFile = lockFileFor(envFile);
        synchronized (JVM_LOCK) {
            FileChannel channel;
            try {
                channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            } catch (IOException | UnsupportedOperationException e) {
                return fallback.run(Unavailable.NOT_SUPPORTED, e);
            }
            try (channel) {
                FileLock lock;
                try {
                    lock = tryLockWithin(channel, waitMillis);
                } catch (IOException | UnsupportedOperationException e) {
                    return fallback.run(Unavailable.NOT_SUPPORTED, e);
                }
                if (lock == null) {
                    return fallback.run(Unavailable.TIMED_OUT, null);
                }
                try (lock) {
                    return work.run();
                }
            }
        }
    }

    /** Returns the lock, or null if another process still holds it after {@code waitMillis}. */
    private static FileLock tryLockWithin(FileChannel channel, long waitMillis) throws IOException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMillis);
        while (true) {
            FileLock lock = channel.tryLock();
            if (lock != null) {
                return lock;
            }
            if (System.nanoTime() - deadline >= 0) {
                return null;
            }
            try {
                Thread.sleep(RETRY_MILLIS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
    }
}
