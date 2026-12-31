// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.*;

/** An index with a compiler owner is not a second private table of every ranking reader. */
public final class GraphConsumerIndexTest {
    static PlanningBudget budget(long bytes) {
        return new PlanningBudget(0, 1_000_000, 100_000, 100_000, bytes, () -> false, System::nanoTime);
    }

    static void check(boolean valid, String message) { if (!valid) throw new AssertionError(message); }

    public static void main(String[] args) {
        int width = 1024;
        var recipes = new ArrayList<GraphRecipe<Integer>>();
        for (int i = 1; i <= width; i++)
            recipes.add(new GraphRecipe<>("r" + i, "r", List.of(new GraphRecipe.Slot<>(i, 1)), Map.of(-i, 1L)));
        var c = new GraphCompiler<>(recipes);
        var setup = budget(2L << 20);
        var first = LargeSourceSelectionTest.prepareIndex(c, setup);
        check(first != null && first.bytes > 32L << 10, "expected a substantial consumer index");
        var small = budget(32L << 10);
        var large = budget(2L << 20);
        var stock = Map.of(1, 1L);
        try (var narrow = GraphSourceRanking.create(c, stock, Set.of(), -1, true, small);
             var wide = GraphSourceRanking.create(c, stock, Set.of(), -1, true, large)) {
            narrow.step();
            wide.step();
            // The old borrower can keep traversing those rows after the compiler
            // replaces its sparse index with the packed source and output table.
            try (var builder = GraphCatalogIndex.Builder.start(c, setup)) {
                check(builder != null, "no packed builder");
                while (!builder.prepare()) {}
                check(builder.result() != null, "packing incomplete");
            }
            while (!wide.step()) {}
            while (!narrow.step()) {}
            check(small.compilationWork() == 0 && small.searchWork() == large.searchWork(),
                    "a warm hit charged the shared index to an order again");
            check(small.peakBytes() < first.bytes, "shared table included in reader peak");
        }
        var metrics = c.cacheMetrics().caches();
        check(metrics.get("source_index").entries() == 0 && metrics.get("catalog_index").entries() == 1,
                "retained duplicate consumer coordinates");
        check(small.reservedBytes() == 0 && large.reservedBytes() == 0 && setup.reservedBytes() == 0, "leak");
        System.out.println("private=" + small.peakBytes() + " table=" + first.bytes + " warmSearch=" + small.searchWork());
    }
}
