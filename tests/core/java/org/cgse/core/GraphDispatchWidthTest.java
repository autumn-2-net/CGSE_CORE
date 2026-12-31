// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** A partially funded wave can use the funded workers. A singleton needs no future. */
public final class GraphDispatchWidthTest {
    private record Run(List<Long> waves, long peak) {}

    private static Run run(int workers, int quantum, long memory) throws Exception {
        int n = 513;
        var rows = new ArrayList<GraphRecipe<Integer>>();
        for (int i = 0; i < n; i++)
            rows.add(new GraphRecipe<>("r" + i, "r" + i, List.of(new GraphRecipe.Slot<>(i, 1)),
                    Map.of((i + 1) % n, 1L)));
        var budget = new PlanningBudget(0, 100_000, 100_000, 0, memory, () -> false, System::nanoTime);
        var graph = new GraphCompiler<>(rows).begin(0, Map.of(), Set.of(), budget);
        try (var scheduler = new PlanningScheduler(workers, 1, quantum, Long.MAX_VALUE)) {
            var job = new PlanningScheduler.Work<Boolean>() {
                final List<Long> waves = new ArrayList<>();
                long issued;

                public boolean advance(PlanningScheduler.Slice slice) {
                    // This is the sole job. Between the issuing and receiving
                    // coordinator visits, every other slice belongs to a supplier.
                    if (issued != 0) {
                        waves.add(scheduler.slices() - issued - 1);
                        issued = 0;
                    }
                    while (slice.nextUncharged()) {
                        long before = scheduler.slices();
                        if (graph.step(slice)) return true;
                        if (graph.waitingFor() != null) {
                            issued = before;
                            return false;
                        }
                    }
                    return false;
                }

                public CompletableFuture<?> waitingFor() { return graph.waitingFor(); }
                public Boolean result() {
                    var parts = graph.result().regions();
                    return parts.size() == 1 && parts.get(0).cyclic() && parts.get(0).recipes().size() == n;
                }
                public void close() { graph.close(); }
            };
            if (!scheduler.submit(job, budget).get(30, TimeUnit.SECONDS) ||
                    budget.reservedBytes() != 0 || budget.peakBytes() > memory || job.waves.contains(1L))
                throw new AssertionError("Incorrect ring, memory or dispatch " + job.waves);
            return new Run(job.waves, budget.peakBytes());
        }
    }

    public static void main(String[] args) throws Exception {
        long memory = 8L << 20;
        int quantum = 100_000;
        if (!run(4, 1, memory).waves.isEmpty()) throw new AssertionError("Empty slice fanned out");
        var full = run(4, quantum, memory);
        var three = run(3, quantum, memory);
        var partial = run(4, quantum, three.peak);
        if (!full.waves.contains(4L) || !three.waves.contains(3L) || !partial.waves.contains(3L))
            throw new AssertionError("Lost funded parallelism " + full + " " + three + " " + partial);
    }
}
