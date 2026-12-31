// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** A failed split must leave the existing lanes free to finish their worker visits. */
public final class DisjointSupplyPressureTest {
    public static void main(String[] args) throws Exception {
        long two = run(2);
        for (int workers : new int[]{3, 4}) {
            long blocked = run(workers);
            // One extra wave may have yielded to attempt a donation before
            // pressure arrived. No further receiver can fit in this run.
            if (blocked > two + 1)
                throw new AssertionError(workers + " workers restarted " + blocked + " waves for " + two + " waves of work");
        }
    }

    private static long run(int workers) throws Exception {
        // Two odd cliques. Each recipe consumes two vertices of one clique,
        // so no choice of nine disjoint recipes can use all eighteen vertices.
        int size = 9;
        var rows = new ArrayList<GraphRecipe<String>>();
        var stock = new LinkedHashMap<String, Long>();
        for (String side : List.of("left", "right")) {
            for (int i = 0; i < size; i++) {
                stock.put(side + i, 1L);
                for (int j = i + 1; j < size; j++) {
                    String id = "pair" + rows.size();
                    rows.add(new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(side + i, 1),
                            new GraphRecipe.Slot<>(side + j, 1)), Map.of("out", 1L)));
                }
            }
        }
        var graph = new GraphCompiler<>(rows);
        var budget = new PlanningBudget(0, 1_000_000, 1L << 20, () -> false, System::nanoTime);
        var supply = DisjointSupply.begin(graph.producers("out"), "out", size, stock, budget);
        supply.checkScope(graph);
        var order = new PlanningScheduler.Work<Boolean>() {
            long waves, pressure;

            public boolean advance(PlanningScheduler.Slice slice) {
                while (slice.nextUncharged()) {
                    if (!supply.drain()) return false;
                    if (waves == 1 && pressure == 0) {
                        pressure = budget.availableBytes();
                        budget.reserve(pressure);
                    }
                    if (supply.step(slice)) return true;
                    if (supply.waitingFor() != null) {
                        waves++;
                        return false;
                    }
                }
                return false;
            }

            public CompletableFuture<?> waitingFor() { return supply.waitingFor(); }
            public Boolean result() { return supply.exhaustedStock() && supply.selection().isEmpty(); }
            public void close() {
                supply.close();
                budget.release(pressure);
            }
        };
        try (var scheduler = new PlanningScheduler(workers, 1, 4096, Long.MAX_VALUE)) {
            if (!scheduler.submit(order, budget).get(10, TimeUnit.SECONDS))
                throw new AssertionError("Lost cover exhaustion");
            if (order.waves == 0 || order.pressure == 0 || budget.reservedBytes() != 0)
                throw new AssertionError("No parallel work under pressure or leaked workspace");
            return order.waves;
        }
    }
}
