// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.List;
import java.util.concurrent.*;

/** Hard cleanup errors stop work which is ahead of a queued or retiring coordinator. */
public final class ReleaseSiblingStopTest {
    enum Exit { RETIRING, QUEUED, ACTIVE }

    static void run(Exit exit, Throwable stop) throws Exception {
        var memory = new PlanningMemory(4096);
        var budget = new PlanningBudget(0, 100, 4096, () -> false, () -> 0L).memory(memory);
        var sub = budget.independentSolve(() -> false);
        var order = new PlanningScheduler.Work<Integer>() {
            int visits, released, started, closed;

            public boolean advance(PlanningScheduler.Slice slice) {
                if (++visits > 1) throw new AssertionError("advanced after cleanup failure");
                sub.reserve(128);
                var child = slice.withBudget(sub);
                var first = exit == Exit.ACTIVE ? CompletableFuture.completedFuture(1) : child.fork(List.of(() -> 1));
                child.releaseAfter(first, () -> {
                    sub.release(128);
                    released++;
                    if (stop instanceof Error fatal) throw fatal;
                    if (stop instanceof RuntimeException signal) throw signal;
                });
                if (exit == Exit.ACTIVE) budget.checkpoint();
                child.fork(List.of(() -> ++started));
                return exit != Exit.QUEUED;
            }

            public Integer result() { throw new AssertionError("published after a hard stop"); }
            public void close() { closed++; }
        };
        Throwable failure = null;
        try (var pool = new PlanningScheduler(1, 3, 1, 10_000_000L)) {
            try { pool.submit(order, budget).get(5, TimeUnit.SECONDS); }
            catch (ExecutionException | CancellationException stopped) { failure = PlanRetention.cause(stopped); }
        }
        if (failure != stop || order.started != 0 || order.visits != 1 || order.closed != 1 ||
                order.released != 1 || memory.used() != 0 || sub.reservedBytes() != 0)
            throw new AssertionError(exit + " started=" + order.started + " cause=" + failure, failure);
    }

    public static void main(String[] args) throws Exception {
        for (var exit : Exit.values()) {
            run(exit, new AssertionError("fatal release"));
            run(exit, new CancellationException("cancelled release"));
            run(exit, new PlanChannel.Conflict());
        }
    }
}
