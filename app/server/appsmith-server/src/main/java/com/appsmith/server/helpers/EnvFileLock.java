package com.appsmith.server.helpers;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Lets one writer at a time read, change and write the env file, across threads and across processes (for example,
 * pods that share one {@code docker.env}).
 *
 * <p>The lock is a separate file next to the env file. Locking the env file itself would not work: writing it opens
 * and closes the file again, and closing any handle releases this process's lock on that file.
 */
public final class EnvFileLock {

    /** Java file locks belong to the whole JVM, so threads in this JVM also take this lock first. */
    private static final ReentrantLock JVM_LOCK = new ReentrantLock();

    private static final long RETRY_MILLIS = 100;

    /** Why the lock was not taken. */
    public enum Unavailable {
        /** Another thread or process held the lock for the whole wait. */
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
     * runs {@code fallback} instead. One deadline covers both the wait for other threads in this JVM and the wait for
     * other processes.
     *
     * <ul>
     *   <li>{@link Unavailable#NOT_SUPPORTED}: the fallback runs while holding the in-JVM lock, so threads in this JVM
     *       never overlap.
     *   <li>{@link Unavailable#TIMED_OUT}: the fallback may run without any lock. It must not write the env file.
     * </ul>
     *
     * <p>The file lock is not reentrant. Do not call this again from inside {@code work} or {@code fallback}: Java
     * throws {@link java.nio.channels.OverlappingFileLockException} when one JVM locks the same file twice.
     */
    public static <T> T withLock(Path envFile, long waitMillis, Work<T> work, Fallback<T> fallback) throws IOException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMillis);
        if (!lockJvmUntil(deadline)) {
            return fallback.run(Unavailable.TIMED_OUT, null);
        }
        try {
            FileChannel channel;
            try {
                channel = FileChannel.open(lockFileFor(envFile), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            } catch (IOException | UnsupportedOperationException e) {
                return fallback.run(Unavailable.NOT_SUPPORTED, e);
            }
            try (channel) {
                FileLock lock;
                try {
                    lock = tryLockUntil(channel, deadline);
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
        } finally {
            JVM_LOCK.unlock();
        }
    }

    /** Takes the in-JVM lock. Returns false if another thread still holds it at {@code deadline}. */
    private static boolean lockJvmUntil(long deadline) {
        try {
            return JVM_LOCK.tryLock(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** Returns the file lock, or null if another process still holds it at {@code deadline}. */
    private static FileLock tryLockUntil(FileChannel channel, long deadline) throws IOException {
        while (true) {
            FileLock lock = channel.tryLock();
            if (lock != null) {
                return lock;
            }
            long remainingNanos = deadline - System.nanoTime();
            if (remainingNanos <= 0) {
                return null;
            }
            // Sleep no later than the deadline, so the last try runs at the deadline and not after it.
            long sleepMillis = Math.min(RETRY_MILLIS, Math.max(1, TimeUnit.NANOSECONDS.toMillis(remainingNanos)));
            try {
                Thread.sleep(sleepMillis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
    }
}
