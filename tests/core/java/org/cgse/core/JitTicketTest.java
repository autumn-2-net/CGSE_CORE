// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.lang.ref.Reference;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

/** A queue can keep a task it refused, or signal failure after handoff. */
public final class JitTicketTest {
    private static final class Counter implements JitSubmission.Worker {
        private final AtomicInteger calls = new AtomicInteger();
        @Override public void runSlice(long queued) {
            if (calls.incrementAndGet() != 1) throw new AssertionError("second worker");
        }
    }

    private static void check(boolean expectedStart, boolean stop, Predicate<Runnable> offer) {
        var counter = new Counter();
        var aborted = new AtomicInteger();
        var ticket = new JitSubmission(counter);
        try {
            boolean taken = ticket.forward(offer, aborted::incrementAndGet);
            if (stop || taken != expectedStart) throw new AssertionError("wrong return after handoff");
        } catch (CancellationException cancelled) {
            if (!stop) throw cancelled;
        }
        ticket.run();
        if (counter.calls.get() != (expectedStart ? 1 : 0) ||
                aborted.get() != (stop && !expectedStart ? 1 : 0))
            throw new AssertionError("start and withdrawal must be exclusive");
        Reference.reachabilityFence(counter);
    }

    public static void main(String[] args) throws Exception {
        for (boolean start : new boolean[]{false, true}) {
            check(start, false, task -> { if (start) task.run(); return false; });
            check(start, false, task -> {
                if (start) task.run();
                throw new RejectedExecutionException();
            });
            check(start, true, task -> {
                if (start) task.run();
                throw new CompletionException(new CancellationException());
            });
        }
        check(true, false, task -> { task.run(); task.run(); return true; });
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var work = new AtomicInteger();
        JitSubmission.Worker child = time -> {
            if (work.incrementAndGet() != 1) throw new AssertionError("two workers");
            entered.countDown();
            try {
                if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("worker blocked");
            } catch (InterruptedException ex) { throw new AssertionError(ex); }
        };
        var worker = Executors.newSingleThreadExecutor();
        try {
            var piece = new JitSubmission(child);
            var done = worker.submit(piece);
            if (!entered.await(5, TimeUnit.SECONDS) || !piece.started(new IllegalStateException("late bookkeeping")))
                throw new AssertionError("withdrawal raced a running worker");
            piece.run();
            release.countDown();
            done.get(5, TimeUnit.SECONDS);
            if (work.get() != 1) throw new AssertionError("worker count");
        } finally {
            release.countDown();
            worker.shutdownNow();
            Reference.reachabilityFence(child);
        }
    }
}
