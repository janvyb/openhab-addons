/*
 * Copyright (c) 2010-2026 Contributors to the openHAB project
 *
 * See the NOTICE file(s) distributed with this work for additional
 * information.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * http://www.eclipse.org/legal/epl-2.0
 *
 * SPDX-License-Identifier: EPL-2.0
 */
package org.openhab.binding.nuki.internal.dataexchange;

import static org.junit.jupiter.api.Assertions.*;

import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Tests for {@link CancellableLock}.
 *
 * @author Jan Vybíral - Initial contribution
 */
@NonNullByDefault
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class CancellableLockTest {

    private final CancellableLock lock = new CancellableLock();

    @AfterEach
    void tearDown() {
        lock.close();
    }

    /**
     * A thread that waits for the lock. Its outcome is null if it acquired the lock, or the exception it failed with.
     * The constructor returns once the thread is blocked waiting for the lock.
     */
    private static class Waiter {
        final CompletableFuture<@Nullable Throwable> outcome = new CompletableFuture<>();
        final Thread thread;

        Waiter(CancellableLock lock) {
            thread = new Thread(() -> {
                try (CancellableLock.Permit permit = lock.acquire()) {
                    outcome.complete(null);
                } catch (Throwable t) {
                    outcome.complete(t);
                }
            });
            thread.setDaemon(true);
            thread.start();
            awaitWaiting(thread);
        }
    }

    private static void awaitWaiting(Thread thread) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (thread.getState() != Thread.State.WAITING && System.nanoTime() < deadline) {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(5));
        }
        assertEquals(Thread.State.WAITING, thread.getState(), "thread did not wait for the lock");
    }

    @Test
    void acquireAndReleaseCanBeRepeated() throws Exception {
        try (CancellableLock.Permit permit = lock.acquire()) {
        }
        try (CancellableLock.Permit permit = lock.acquire()) {
        }
    }

    @Test
    void waiterAcquiresLockWhenHolderReleasesIt() throws Exception {
        Waiter waiter;
        try (CancellableLock.Permit permit = lock.acquire()) {
            waiter = new Waiter(lock);
            assertFalse(waiter.outcome.isDone());
        }
        assertNull(waiter.outcome.get(10, TimeUnit.SECONDS));
    }

    @Test
    void cancelAllRunsCancelActionOfHolder() throws Exception {
        AtomicInteger cancelled = new AtomicInteger();
        try (CancellableLock.Permit permit = lock.acquire()) {
            permit.onCancel(cancelled::incrementAndGet);

            lock.cancelAll();

            assertEquals(1, cancelled.get());
        }
    }

    @Test
    void cancelAllFailsWaitingThreads() throws Exception {
        Waiter first;
        Waiter second;
        try (CancellableLock.Permit permit = lock.acquire()) {
            first = new Waiter(lock);
            second = new Waiter(lock);

            lock.cancelAll();
        }
        assertInstanceOf(CancellationException.class, first.outcome.get(10, TimeUnit.SECONDS));
        assertInstanceOf(CancellationException.class, second.outcome.get(10, TimeUnit.SECONDS));
    }

    @Test
    void cancelledWaitersDoNotKeepTheLock() throws Exception {
        Waiter waiter;
        try (CancellableLock.Permit permit = lock.acquire()) {
            waiter = new Waiter(lock);
            lock.cancelAll();
        }
        assertInstanceOf(CancellationException.class, waiter.outcome.get(10, TimeUnit.SECONDS));
        // would block forever if the cancelled waiter had left the lock locked
        try (CancellableLock.Permit permit = lock.acquire()) {
        }
    }

    @Test
    void lockIsUsableAfterCancelAll() throws Exception {
        lock.cancelAll();

        AtomicInteger cancelled = new AtomicInteger();
        try (CancellableLock.Permit permit = lock.acquire()) {
            permit.onCancel(cancelled::incrementAndGet);
        }
        assertEquals(0, cancelled.get());
    }

    @Test
    void cancelAllDoesNotCancelHolderThatAcquiredAfterIt() throws Exception {
        lock.cancelAll();
        AtomicInteger cancelled = new AtomicInteger();
        try (CancellableLock.Permit permit = lock.acquire()) {
            permit.onCancel(cancelled::incrementAndGet);
            // a second cancellation is what cancels it
            lock.cancelAll();
            assertEquals(1, cancelled.get());
        }
    }

    @Test
    void onCancelFailsIfHolderWasAlreadyCancelled() throws Exception {
        try (CancellableLock.Permit permit = lock.acquire()) {
            lock.cancelAll();

            AtomicInteger cancelled = new AtomicInteger();
            assertThrows(CancellationException.class, () -> permit.onCancel(cancelled::incrementAndGet));
            assertEquals(0, cancelled.get());
        }
    }

    @Test
    void acquireFailsAfterClose() {
        lock.close();

        assertThrows(CancellationException.class, lock::acquire);
    }

    @Test
    void closeCancelsHolderAndWaiters() throws Exception {
        AtomicInteger cancelled = new AtomicInteger();
        Waiter waiter;
        try (CancellableLock.Permit permit = lock.acquire()) {
            permit.onCancel(cancelled::incrementAndGet);
            waiter = new Waiter(lock);

            lock.close();

            assertEquals(1, cancelled.get());
        }
        assertInstanceOf(CancellationException.class, waiter.outcome.get(10, TimeUnit.SECONDS));
    }

    @Test
    void interruptingWaiterFailsItAndLeavesLockUsable() throws Exception {
        Waiter waiter;
        try (CancellableLock.Permit permit = lock.acquire()) {
            waiter = new Waiter(lock);

            waiter.thread.interrupt();

            assertInstanceOf(InterruptedException.class, waiter.outcome.get(10, TimeUnit.SECONDS));
        }
        // the interrupted waiter must not have taken or leaked the lock
        try (CancellableLock.Permit permit = lock.acquire()) {
        }
    }
}
