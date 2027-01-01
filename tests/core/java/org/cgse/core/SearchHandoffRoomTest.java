// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/** A successful steal pays the handoff and still has service for the stolen cursor. */
public final class SearchHandoffRoomTest {
    public static void main(String[] args) throws Exception {
        // A short competing ancestor bounds an otherwise long worker visit.
        for (int grant : new int[]{2, 3}) run(4096, grant);
        // Multiple suppliers share one visit even when each reads a fresh local mark.
        for (int visit : new int[]{2, 3}) run(visit, 0);
    }

    private static void run(int visit, int grant) throws Exception {
        var budget = new PlanningBudget(0, 1000, () -> false);
        var queue = new AnytimeQueue(budget);
        queue.add("tree", (long) grant * PlanningBudget.WORK_SCALE, 0);
        queue.add("peer");
        int partitions = grant == 0 ? 4 : 2;
        var order = new PlanningScheduler.Work<List<Boolean>>() {
            CompletableFuture<List<Boolean>> wave;

            public boolean advance(PlanningScheduler.Slice slice) {
                if (wave != null) return true;
                Supplier<Boolean> task = () -> {
                    long before = budget.serviceTicks();
                    if (grant != 0) budget.charge(1);
                    boolean accepted = slice.tryDispatchWorker();
                    long expected = (grant == 0 ? 0 : 1) + (accepted ? 1 : 0);
                    if (budget.serviceSince(before) != expected)
                        throw new AssertionError("Incorrect worker charge");
                    if (accepted && budget.yieldRequested())
                        throw new AssertionError("No room for stolen cursor, visit=" + visit + " grant=" + grant);
                    return accepted;
                };
                try (var parent = grant == 0 ? null : queue.select().begin()) {
                    wave = slice.forkStealing(PlanningBudget.Phase.SOLVE, Collections.nCopies(partitions, task));
                }
                return false;
            }

            public CompletableFuture<?> waitingFor() { return wave; }
            public List<Boolean> result() { return wave.join(); }
        };
        try (var scheduler = new PlanningScheduler(2, 1, visit, Long.MAX_VALUE)) {
            var accepted = scheduler.submit(order, budget).get(10, TimeUnit.SECONDS);
            if (accepted.size() != partitions || budget.searchWork() != (grant == 0 ? 0 : partitions))
                throw new AssertionError("Lost partition or billed search for a steal");
            int transfers = Collections.frequency(accepted, true);
            if (grant == 0 ? transfers == 0 : transfers != (grant == 2 ? 0 : partitions))
                throw new AssertionError("Unexpected transfer result " + accepted);
        }
    }
}
