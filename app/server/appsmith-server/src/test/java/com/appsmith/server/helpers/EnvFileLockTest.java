package com.appsmith.server.helpers;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class EnvFileLockTest {

    /**
     * The wait for another thread in this JVM counts toward the same deadline. A caller must give up after its own
     * wait, not wait for the holder to finish and then start a new wait for the file lock.
     */
    @Test
    void withLock_otherThreadHoldsLock_timesOutWithinWait(@TempDir Path tempDir) throws Exception {
        Path envFile = tempDir.resolve("docker.env");
        Files.writeString(envFile, "");
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<?> holder = pool.submit(() -> EnvFileLock.withLock(
                    envFile,
                    5_000,
                    () -> {
                        locked.countDown();
                        try {
                            release.await(10, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        return null;
                    },
                    (reason, cause) -> {
                        throw new IllegalStateException("Holder could not take the lock: " + reason, cause);
                    }));
            assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();

            long start = System.nanoTime();
            String result = EnvFileLock.withLock(envFile, 300, () -> "work", (reason, cause) -> reason.name());
            long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

            assertThat(result).isEqualTo("TIMED_OUT");
            assertThat(elapsedMillis).isLessThan(3_000);

            release.countDown();
            holder.get(10, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    /** Once the holder releases the lock, the next caller takes it and runs its work. */
    @Test
    void withLock_lockFree_runsWork(@TempDir Path tempDir) throws Exception {
        Path envFile = tempDir.resolve("docker.env");
        Files.writeString(envFile, "");

        String result = EnvFileLock.withLock(envFile, 300, () -> "work", (reason, cause) -> reason.name());

        assertThat(result).isEqualTo("work");
        assertThat(EnvFileLock.lockFileFor(envFile)).exists();
    }
}
