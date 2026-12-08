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

import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;

/**
 * A mutual exclusion lock whose current holder and all threads waiting for it can be cancelled at once.
 * <p>
 * Threads are served in the order they started waiting, and waiting can be interrupted. {@link #cancelAll()} runs the
 * cancel action registered by the current holder (if any) so that the holder's work is aborted and the lock released.
 * Every {@link #acquire()} that started before the call then fails with a {@link CancellationException} instead of
 * returning, as soon as the lock would have been handed to it. The lock stays usable afterwards, acquisitions that
 * start after the call are not affected. {@link #close()} additionally rejects all future acquisitions.
 *
 * @author Jan Vybíral - Initial contribution
 */
@NonNullByDefault
class CancellableLock {

    private final ReentrantLock lock = new ReentrantLock(true);
    /** Incremented by every cancellation. An acquisition is cancelled if it differs from the value it started with. */
    private final AtomicLong generation = new AtomicLong();
    private volatile boolean closed;
    private volatile @Nullable Permit holder;

    /**
     * Waits for the lock. The returned {@link Permit} must be closed to release the lock, preferably by using
     * try-with-resources.
     *
     * @throws InterruptedException if interrupted while waiting
     * @throws CancellationException if cancelled before the lock was acquired, or if the lock is closed
     */
    Permit acquire() throws InterruptedException {
        long acquireGeneration = generation.get();
        throwIfCancelled(acquireGeneration);
        lock.lockInterruptibly();
        try {
            // cancelled while waiting for the previous holder
            throwIfCancelled(acquireGeneration);
        } catch (CancellationException e) {
            lock.unlock();
            throw e;
        }
        return holder = new Permit(acquireGeneration);
    }

    /**
     * Cancels the current holder and all threads waiting for the lock, leaving the lock usable for later
     * acquisitions. Waiting threads are not woken up by this call, they fail once the holder has released the lock,
     * so the holder must register a cancel action that makes it do so promptly.
     */
    void cancelAll() {
        generation.incrementAndGet();
        Permit permit = holder;
        // A holder that acquired the lock after the increment above is not cancelled
        if (permit != null && permit.isCancelled()) {
            permit.runCancelAction();
        }
    }

    /**
     * Cancels all current and waiting holders as {@link #cancelAll()} does, and rejects all future acquisitions.
     */
    void close() {
        closed = true;
        cancelAll();
    }

    private void throwIfCancelled(long acquireGeneration) {
        if (closed || generation.get() != acquireGeneration) {
            throw new CancellationException("Cancelled");
        }
    }

    /**
     * Proof of holding the {@link CancellableLock}. Must be closed by the thread that acquired it.
     */
    class Permit implements AutoCloseable {

        private final long acquireGeneration;
        private volatile @Nullable Runnable cancelAction;

        private Permit(long acquireGeneration) {
            this.acquireGeneration = acquireGeneration;
        }

        /**
         * Registers an action that aborts the work done while holding the lock. It is run by the thread that calls
         * {@link CancellableLock#cancelAll()} or {@link CancellableLock#close()}, so it must be thread safe and
         * must not block.
         *
         * @throws CancellationException if the holder was already cancelled, in which case the action is not run
         */
        void onCancel(Runnable action) {
            // Registered before checking, and cancellation counts before reading the action, so that one of the two
            // always notices the other.
            cancelAction = action;
            if (isCancelled()) {
                throw new CancellationException("Cancelled");
            }
        }

        private boolean isCancelled() {
            return closed || generation.get() != acquireGeneration;
        }

        private void runCancelAction() {
            Runnable action = cancelAction;
            if (action != null) {
                action.run();
            }
        }

        @Override
        public void close() {
            holder = null;
            lock.unlock();
        }
    }
}
