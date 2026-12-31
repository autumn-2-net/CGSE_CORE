// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;

import static java.math.BigInteger.ONE;
import static java.math.BigInteger.ZERO;

/** A peeled suffix keeps the count producer through inverse mapping and scheduling. */
public final class CountShellTransferTest {
    public static void main(String[] args) {
        for (boolean reverse : List.of(false, true)) {
            run(reverse, false);
            run(reverse, true);
        }
        System.out.println("Residual candidate attribution, retirement and interrupted lift passed");
    }

    private static void run(boolean reverse, boolean cancel) {
        var catalog = new LinkedHashMap<String, GraphRecipe<String>>();
        var demand = new LinkedHashMap<String, Long>();
        for (int position = 0; position < 4; position++) {
            int i = reverse ? 3 - position : position;
            String key = "item" + i;
            demand.put(key, i + 1L);
            for (long cost : List.of(1L, 2L)) {
                String id = i + "-" + cost;
                catalog.put(id, HistoricalFixtures.r(id, Map.of("raw", cost), Map.of(key, 1L)));
            }
        }
        catalog.put("finish", HistoricalFixtures.r("finish", demand, Map.of("goal", 1L)));
        var b = new PlanningBudget(0, 200_000, 8L << 20, () -> false, System::nanoTime);
        b.enableAlgorithmMetrics();
        try (var model = RecipeCountModel.forShell(List.copyOf(catalog.values()), Map.of("goal", ONE),
                Map.of("raw", 10L), Set.of(), b); var shell = CountShellProjectionTest.compile(model, "goal")) {
            long base = b.reservedBytes();
            try (var p = new CountShellSearch<>(model, shell)) {
                var queue = new AnytimeQueue(b);
                queue.add(p, "count_suffix", PlanningBudget.WORK_SCALE, 0);
                boolean done;
                do {
                    try (var turn = queue.select().begin()) { done = p.step(); }
                    if (!done && (p.counts() != null || p.witness() != null))
                        throw new AssertionError("exposed a vector before restoring the word");
                    if (cancel && !done && candidates(b) != 0) {
                        b.cancel();
                        try { p.step(); throw new AssertionError("ignored cancellation"); }
                        catch (CancellationException expected) {}
                        if (p.counts() != null || p.witness() != null) throw new AssertionError("cancelled word escaped");
                        break;
                    }
                } while (!done);
                if (b.reservedBytes() != base) throw new AssertionError("retired residual retained");
                if (done) {
                    if (cancel || p.witness() == null) throw new AssertionError("missing handoff");
                    var owner = b.sourceOf(p.counts());
                    if (owner == null || !owner.startsWith("count_quick_") || candidates(b) != 1 ||
                            b.algorithmMetrics().algorithms().get(owner).events().getOrDefault(AlgorithmEvent.CANDIDATE, 0L) != 1)
                        throw new AssertionError("lost or duplicated producer " + owner);
                    var checked = HistoricalFixtures.summary(p.witness(), catalog);
                    if (!BigInteger.TEN.equals(checked.need().get("raw")) || !ONE.equals(checked.delta().get("goal")) ||
                            demand.keySet().stream().anyMatch(k -> checked.need().getOrDefault(k, ZERO).signum() > 0))
                        throw new AssertionError("unfunded prefix");
                    long work = b.searchWork();
                    if (!p.step() || work != b.searchWork()) throw new AssertionError("restarted the residual");
                }
            }
        }
        if (b.reservedBytes() != 0) throw new AssertionError("leaked shell ownership");
    }

    private static long candidates(PlanningBudget b) {
        return b.algorithmMetrics().algorithms().values().stream()
                .mapToLong(usage -> usage.events().getOrDefault(AlgorithmEvent.CANDIDATE, 0L)).sum();
    }
}
