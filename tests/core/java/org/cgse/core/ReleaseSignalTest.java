// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.List;
import java.util.concurrent.*;

/** Hard deferred release signals already precede result collection and limit handoff. */
public final class ReleaseSignalTest {
    enum Mode { NORMAL, USER_CANCEL, CONFLICT, FATAL }
    enum Exit { RESULT, LIMIT, RESULT_FAULT }

    private static boolean run(Mode mode, Exit exit) throws Exception {
        var budget = new PlanningBudget(0, 100, () -> false);
        var fault = new IllegalStateException("result after release");
        Throwable signal = switch (mode) {
            case NORMAL -> null;
            case USER_CANCEL -> new CancellationException("release");
            case CONFLICT -> new PlanChannel.Conflict();
            case FATAL -> new AssertionError("release");
        };
        var work = new PlanningScheduler.Work<Integer>() {
            int released, callbacks, closed;
            public boolean advance(PlanningScheduler.Slice slice) {
                // The supplier can start only after the single coordinator leaves.
                budget.reserve(128);
                var wave = slice.fork(List.of(() -> 1));
                slice.releaseAfter(wave, () -> {
                    budget.release(128);
                    released++;
                    if (signal instanceof Error error) throw error;
                    if (signal instanceof RuntimeException stopped) throw stopped;
                });
                if (exit == Exit.LIMIT) throw new PlanningBudget.Exhausted();
                return true;
            }
            public Integer result() {
                callbacks++;
                if (exit == Exit.RESULT_FAULT) throw fault;
                return 1;
            }
            public Integer limited(PlanningBudget.Exhausted exhausted) {
                callbacks++;
                budget.charge(1);
                return 2;
            }
            public void close() { closed++; }
        };
        Throwable failure = null;
        Integer value = null;
        try (var pool = new PlanningScheduler(1, 1, 64, 10_000_000)) {
            try { value = pool.submit(work, budget).get(5, TimeUnit.SECONDS); }
            catch (ExecutionException | CancellationException stopped) { failure = PlanRetention.cause(stopped); }
        }
        var expected = signal == null && exit == Exit.RESULT_FAULT ? fault : signal;
        long charged = signal == null && exit == Exit.LIMIT ? 1 : 0;
        boolean ok = work.released == 1 && work.closed == 1 && budget.reservedBytes() == 0 &&
                work.callbacks == (signal == null ? 1 : 0) && failure == expected && budget.searchWork() == charged &&
                (failure != null || Integer.valueOf(exit == Exit.LIMIT ? 2 : 1).equals(value));
        System.out.println(mode + "/" + exit + " callbacks=" + work.callbacks + " charged=" + budget.searchWork() +
                " released=" + work.released + " closed=" + work.closed + " cause=" + failure + " ok=" + ok);
        return ok;
    }

    public static void main(String[] args) throws Exception {
        int bad = 0;
        for (var mode : Mode.values()) for (var exit : Exit.values()) if (!run(mode, exit)) bad++;
        if (bad > 0) throw new AssertionError(bad + " release ordering failure(s)");
    }
}
