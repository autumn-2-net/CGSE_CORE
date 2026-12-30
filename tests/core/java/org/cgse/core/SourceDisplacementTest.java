// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.*;

/** A cheaper carrier purchase can need a producer displaced by the previous payment change. */
public final class SourceDisplacementTest {
    private static GraphRecipe<String> lot(String id, String key, long cost, String item, long yield) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(key, cost)), Map.of(item, yield));
    }

    public static void main(String[] args) {
        var sink = new GraphRecipe<>("sink", "sink", List.of(
                new GraphRecipe.Slot<>("x", 2), new GraphRecipe.Slot<>("y", 7)), Map.of("T", 1L));
        var rows = List.of(lot("r1", "a", 2, "x", 3),
                lot("r2", "a", 1, "y", 2),
                lot("xy", "x", 1, "y", 1), lot("yx", "y", 1, "x", 1), sink);
        var stock = new LinkedHashMap<String, Long>();
        stock.put("a", 2L);
        stock.put("y", 3L);
        // Exchanges preserve x + y. Two a can add at most four to the three held tokens.
        // Both paying two x and paying another a independently reach the nine-token sink.
        var expected = new HashSet<>(Set.of(Map.of("x", 2L), Map.of("a", 1L)));
        var budget = new PlanningBudget(0, 180_000, 32L << 20, () -> false, System::nanoTime);
        var work = new GraphPlanningWork<>(new GraphCompiler<>(rows), "T", 1, stock, false, true, budget)
                .catalysts(CatalystPolicy.MINIMAL);
        try {
            while (!work.step()) {}
            var plan = work.result();
            var receipts = new ArrayList<>(List.of(plan));
            receipts.addAll(plan.alternatives());
            for (var p : receipts) {
                if (!p.target().equals("T") || p.amount() != 1 || p.missing().containsKey("T"))
                    throw new AssertionError("Wrong delivery");
                for (var row : p.recipes().values())
                    if (!rows.contains(row)) throw new AssertionError("Different source");
                RefillWordPruningTest.literalVerify(p, stock, Set.of());
                var bill = new HashMap<String, Long>();
                p.initial().forEach((k, v) -> {
                    long gap = v - stock.getOrDefault(k, 0L);
                    if (gap > 0) bill.put(k, gap);
                });
                if (!bill.equals(p.missing())) throw new AssertionError("Incorrect shortage");
                expected.remove(bill);
            }
            if (!expected.isEmpty()) throw new AssertionError("Lost incomparable payment " + expected);
        } finally {
            work.close();
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Workspace retained");
    }
}
