package com.appsmith.server.testhelpers;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.lang.management.LockInfo;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.awaitility.Awaitility.await;

/**
 * One thread on which a test completes a reactive call, so it can check whether the callback that follows waits for
 * a lock.
 *
 * <p>Import code writes to shared result objects from callbacks that run on several threads at the same time. Those
 * writes are safe only when each one holds the result's lock. A test cannot make an unsynchronised write lose data on
 * every run, but it can check the lock: it holds the result's lock, lets the callback run on this thread, and asks
 * whether the callback waits. That answer is the same on every run. Code that writes without the lock finishes
 * instead.
 *
 * <p>Usage: mock the reactive call to return {@link #emitWhenReleased}, start the code under test, then call
 * {@link #waitsForLockOf} with the shared result and the future of the code under test.
 */
public final class LockProbeCallbackThread implements AutoCloseable {

    private static final Duration MAX_WAIT = Duration.ofSeconds(10);

    private final CountDownLatch released = new CountDownLatch(1);
    private final ExecutorService executor;
    private volatile Thread thread;

    public LockProbeCallbackThread() {
        this.executor = Executors.newSingleThreadExecutor(runnable -> {
            Thread newThread = new Thread(runnable, "lock-probe-callback");
            newThread.setDaemon(true);
            thread = newThread;
            return newThread;
        });
    }

    /**
     * Returns a Mono that emits the supplied value on this thread after {@link #waitsForLockOf} releases it. The
     * operators after it run on this thread too.
     */
    public <T> Mono<T> emitWhenReleased(Supplier<T> value) {
        return Mono.fromCallable(() -> {
                    if (!released.await(MAX_WAIT.toSeconds(), TimeUnit.SECONDS)) {
                        throw new IllegalStateException("The test did not release the callback");
                    }
                    return value.get();
                })
                .subscribeOn(Schedulers.fromExecutorService(executor));
    }

    /**
     * Holds the lock of {@code sharedResult}, releases the callback, and waits until the callback either waits for
     * that lock or the code under test finishes.
     *
     * @return {@code true} if the callback waited for the lock, {@code false} if the code under test finished while
     *     the test held the lock
     */
    public boolean waitsForLockOf(Object sharedResult, Future<?> codeUnderTest) {
        long lockOwnerId = Thread.currentThread().threadId();
        synchronized (sharedResult) {
            released.countDown();
            await().atMost(MAX_WAIT).until(() -> isWaitingFor(sharedResult, lockOwnerId) || codeUnderTest.isDone());
            return isWaitingFor(sharedResult, lockOwnerId);
        }
    }

    private boolean isWaitingFor(Object lock, long lockOwnerId) {
        Thread callbackThread = thread;
        if (callbackThread == null) {
            return false;
        }
        ThreadInfo info = ManagementFactory.getThreadMXBean().getThreadInfo(callbackThread.threadId());
        if (info == null || info.getThreadState() != Thread.State.BLOCKED) {
            return false;
        }
        LockInfo lockInfo = info.getLockInfo();
        return lockInfo != null
                && lockInfo.getIdentityHashCode() == System.identityHashCode(lock)
                && info.getLockOwnerId() == lockOwnerId;
    }

    @Override
    public void close() {
        released.countDown();
        executor.shutdownNow();
    }
}
