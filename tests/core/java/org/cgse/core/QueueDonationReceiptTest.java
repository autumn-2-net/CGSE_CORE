// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.concurrent.*;

/** No implementation-private fields. Compare against paid neighbors after a single-child visit. */
public final class QueueDonationReceiptTest {
    private static final int SCALE = PlanningBudget.WORK_SCALE;

    private static void check(boolean condition, String what) {
        if (!condition) throw new AssertionError(what);
    }

    private static final class Lane {
        final AnytimeQueue q;
        final AnytimeQueue.Ticket own;
        Lane(PlanningBudget b) {
            q = new AnytimeQueue(b);
            own = q.add(this);
        }
        AnytimeQueue.Turn start() {
            check(q.select() == own, "unexpected lease");
            return own.begin();
        }
        void assertPaid(long expected) {
            // Both sentinels arrive later and the prior select was at floor zero.
            // At equal service, the existing owner comes first.
            var low = q.add("one tick before", 1, expected - 1);
            var high = q.add("same amount", 1, expected);
            var first = q.select();
            check(first == low, "missing descendant service");
            first.release();
            first.finish();
            check(q.select() == own, "charged a child twice");
            own.release();
            own.finish();
            check(q.select() == high, "wrong neighbor after release");
            high.release();
            high.finish();
        }
    }

    private static void transfer(String mode, boolean cancel) throws Exception {
        var b = new PlanningBudget(0, 1_000, () -> false);
        var parent = new Lane(b);
        var child = new Lane(b);
        var gate = new CountDownLatch(1);
        var worker = Executors.newSingleThreadExecutor();
        Future<?> task = null;
        Runnable delayed = null;
        try {
            try (var owner = parent.start()) {
                b.dispatch(2);
                try (var lane = child.start()) {
                    b.dispatch(3);
                    var donor = b.route();
                    Runnable visit = () -> {
                        if (!mode.equals("inline")) {
                            try { if (!gate.await(10, TimeUnit.SECONDS)) throw new AssertionError("owner stalled"); }
                            catch (InterruptedException e) { throw new AssertionError(e); }
                            b.dispatch(101); // Worker-local history must not enter its receipt.
                        }
                        try (var delegated = donor.enter(512L * SCALE)) {
                            b.charge(1);
                            b.dispatch(5);
                            if (cancel) throw new CancellationException("after the charge");
                        } catch (CancellationException stop) {
                            if (!cancel) throw stop;
                        }
                    };
                    switch (mode) {
                        case "inline" -> visit.run();
                        case "same-worker-later" -> delayed = visit;
                        case "overlap" -> {
                            gate.countDown();
                            worker.submit(visit).get(10, TimeUnit.SECONDS);
                        }
                        case "remote" -> task = worker.submit(visit);
                        default -> throw new IllegalArgumentException(mode);
                    }
                }
                b.dispatch(1);
            }
            gate.countDown();
            if (delayed != null) delayed.run();
            if (task != null) task.get(10, TimeUnit.SECONDS);
            check(b.searchWork() == 1, "service weight changed the request debit");
            child.assertPaid(9L * SCALE);
            parent.assertPaid(12L * SCALE);
        } finally {
            gate.countDown();
            worker.shutdownNow();
        }
    }

    public static void main(String[] args) throws Exception {
        for (String mode : args.length == 0 ? new String[]{"inline", "overlap", "same-worker-later", "remote"} : args) {
            for (boolean cancel : new boolean[]{false, true}) transfer(mode, cancel);
            System.out.println(mode + " passed");
        }
    }
}
