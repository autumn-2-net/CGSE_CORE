// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.*;

/** Only positive, physically replayed candidates may escape a stock cover. */
public final class DisjointSupplyStealTest {
    private final class Cover implements PlanningScheduler.Work<List<GraphRecipe<String>>> {
        final DisjointSupply<String> supply;
        int waves;
        boolean pressure;

        Cover(DisjointSupply<String> supply, boolean pressure) {
            this.supply = Objects.requireNonNull(supply);
            this.pressure = pressure;
        }

        public boolean advance(PlanningScheduler.Slice slice) {
            var b = slice.budget();
            // One recipe and two input checks per row. Apply pressure to
            // the first donation, independently of its initial turn length.
            long fill = pressure && b.searchWork() >= 3L * rows.size() ? b.availableBytes() : 0;
            if (fill > 0) {
                b.reserve(fill);
                pressure = false;
            }
            try {
                boolean complete = supply.step(slice);
                var projection = supply.waitingFor();
                if (fill > 0) check(projection == null && !complete, "donation ignored pressure or lost the donor");
                if (projection != null) {
                    waves++;
                    projection.cancel(false);
                    check(!supply.waitingFor().isCancelled(), "shared worker drain exposed to cancellation");
                }
                return complete;
            } finally { b.release(fill); }
        }

        public CompletableFuture<?> waitingFor() { return supply.waitingFor(); }
        public List<GraphRecipe<String>> result() { return supply.selection(); }
        public void close() { supply.close(); }
    }

    private final List<GraphRecipe<String>> rows = new ArrayList<>();
    private final Map<String, Long> stock = new LinkedHashMap<>();
    private final boolean forced;

    private void edge(String left, String right) {
        String id = "r" + rows.size();
        stock.put(left, 1L);
        stock.put(right, 1L);
        rows.add(new GraphRecipe<>(id, id,
                List.of(new GraphRecipe.Slot<>(left, 1), new GraphRecipe.Slot<>(right, 1)), Map.of("out", 1L)));
    }

    // Removing one vertex from each odd clique makes both matchable.
    // Paying g-h instead strands two odd components. Their expensive
    // subtrees are independent of the prefix and of edge registration.
    DisjointSupplyStealTest(boolean forced, boolean bridge, int n, long seed) {
        this.forced = forced;
        if (forced) edge("start", "end");
        else {
            // The first root child isolates x. The other worker is left
            // with the only viable subtree through u-x, v-y and z-w.
            edge("u", "v"); edge("u", "x"); edge("v", "x"); edge("v", "y");
            edge("y", "z"); edge("y", "w"); edge("z", "w");
        }
        edge("g", "h");
        edge("g", "a0");
        edge("h", bridge ? "b0" : "a1");
        int prefix = rows.size();
        for (String group : List.of("a", "b")) for (int i = 0; i < n; i++)
            for (int j = i + 1; j < n; j++) edge(group + i, group + j);
        Collections.shuffle(rows.subList(prefix, rows.size()), new Random(seed));
    }

    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }

    void run(PlanningScheduler scheduler, boolean pressure, boolean feasible) throws Exception {
        run(scheduler, pressure, feasible, 500_000);
    }

    void run(PlanningScheduler scheduler, boolean pressure, boolean feasible, long work) throws Exception {
        long memory = 1L << 20;
        var b = new PlanningBudget(0, work, work, 0, memory, () -> false, System::nanoTime);
        var cover = new Cover(DisjointSupply.begin(rows, "out", stock.size() / 2, stock, b), pressure);
        var chosen = scheduler.submit(cover, b).get(10, TimeUnit.SECONDS);
        check(!cover.pressure && cover.waves >= (forced ? 1 : 2), "missed a parallel donation");
        if (pressure) check(b.peakBytes() == memory, "pressure never filled the ledger");
        check(b.reservedBytes() == 0 && b.peakBytes() <= memory && b.searchWork() <= work / 8 + rows.size(),
                "cover accounting");
        check(feasible == !chosen.isEmpty(), "incorrect cover");
        if (feasible) {
            var unused = new HashSet<>(stock.keySet());
            for (var row : chosen) {
                check(rows.contains(row) && row.executionOutputs().equals(Map.of("out", 1L)), "unknown recipe");
                row.inputs().forEach((k, v) -> check(v == 1 && unused.remove(k), "double use"));
            }
            check(unused.isEmpty() && chosen.size() == stock.size() / 2, "partial prefix");
        }
    }

    public static void main(String[] args) throws Exception {
        for (int workers : new int[]{2, 4}) {
            try (var scheduler = new PlanningScheduler(workers, 2, 1, 2_000_000)) {
                for (boolean forced : List.of(false, true)) for (int n : new int[]{11, 13}) {
                    new DisjointSupplyStealTest(forced, true, n, 1239L).run(scheduler, forced, true);
                    new DisjointSupplyStealTest(forced, false, n, 8841L).run(scheduler, false, false);
                }
            }
        }
        // A short stock-cover window can fund both complementary descents
        // but cannot pay a full failed subtree before opening the sibling.
        try (var scheduler = new PlanningScheduler(2, 2, 4096, 2_000_000)) {
            new DisjointSupplyStealTest(true, true, 11, 1239L).run(scheduler, false, true, 48_000);
        }
    }
}
