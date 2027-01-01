// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

/** Warm cut checks may inspect only the visited boundary. Compare an uncached traversal for every edit. */
public final class GraphSelectionCacheTest {
    private static void check(boolean valid, String message) {
        if (!valid) throw new AssertionError(message);
    }

    private static PlanningBudget budget(long compile) {
        return new PlanningBudget(0, 1, compile, 0, 8L << 20, () -> false, System::nanoTime);
    }

    private static GraphRecipe<Integer> edge(int output) {
        return new GraphRecipe<>("r" + output, "make", List.of(new GraphRecipe.Slot<>(output - 1, 1)), Map.of(output, 1L));
    }

    private static GraphCompiler.Compiled<Integer> warm(GraphCompiler<Integer> c, int target,
                                                        Set<Integer> supplied, boolean force, PlanningBudget b) {
        try (var work = new GraphCompilation<>(c, target, Set.of(), Map.of(), Set.of(), supplied, force, b)) {
            CountFrontierChecks.finish(b, 1, () -> work.step(null));
            return work.result();
        } finally {
            check(b.reservedBytes() == 0, "leaked compilation");
        }
    }

    private static void edits() {
        var compiler = new GraphCompiler<>(List.of(edge(1), edge(2), edge(3), edge(4)));
        for (boolean force : List.of(true, false, true)) {
            for (int mask = 0; mask < 64; mask++) {
                var emit = new HashSet<Integer>();
                for (int i = 0; i < 6; i++) if ((mask & 1 << i) != 0) emit.add(i);
                var result = warm(compiler, 4, emit, force, budget(1_000));
                if (force) emit.remove(4);
                try (var cold = compiler.beginStockView(4, Set.of(), Map.of(), Set.of(), emit, budget(1_000))) {
                    while (!cold.step()) {}
                    check(result.equals(cold.result()), "incorrect reuse " + force + " " + emit);
                }
            }
        }
    }

    private static void unrelated() {
        var compiler = new GraphCompiler<>(List.of(edge(1), edge(2)));
        var cold = budget(1_000);
        var graph = warm(compiler, 2, Set.of(1, 2, 3), true, cold);
        check(graph.recipes().size() == 1 && compiler.cached(2, Map.of(), Set.of()) == null, "cut escaped");
        var large = new LinkedHashSet<Integer>();
        large.add(1);
        for (int i = 10; i < 8192; i++) large.add(i);
        var a = budget(1);
        var b = budget(1);
        b.charge(1);
        b.compilationCharge(1);
        check(warm(compiler, 2, Set.of(1, 3), true, a) == graph, "exact boundary missed");
        check(warm(compiler, 2, large, false, b) == graph, "unrelated network change rebuilt graph");
        check(a.cacheWork().equals(b.cacheWork()) && b.compilationWork() == 1 && b.searchWork() == 1, "unrelated leaves charged");
        var reopen = budget(1_000);
        check(warm(compiler, 2, Set.of(0, 3), true, reopen).recipes().size() == 2, "lost the reopened source");
        check(reopen.compilationWork() > 0, "new source selection was charged as a cache lookup");
    }

    private static void cancelled() {
        var inputs = new ArrayList<GraphRecipe.Slot<Integer>>();
        var keys = new LinkedHashSet<Integer>();
        for (int i = 0; i < 1024; i++) {
            inputs.add(new GraphRecipe.Slot<>(i, 1));
            keys.add(i);
        }
        var c = new GraphCompiler<>(List.of(new GraphRecipe<>("join", "join", inputs, Map.of(-1, 1L))));
        var graph = warm(c, -1, keys, false, budget(20_000));
        var stop = new AtomicBoolean();
        var b = new PlanningBudget(0, 1, 1, 0, 1L << 20, stop::get, System::nanoTime);
        try (var work = new GraphCompilation<>(c, -1, Set.of(), Map.of(), Set.of(), keys, false, b)) {
            check(!CountFrontierChecks.visit(b, 1, () -> work.step(null)), "non-preemptible comparison");
            stop.set(true);
            try { work.step(null); throw new AssertionError("swallowed cancellation"); }
            catch (CancellationException expected) {}
        }
        check(b.nodes() == 0 && b.reservedBytes() == 0, "cancelled hit leaked");
        check(warm(c, -1, keys, false, budget(1)) == graph, "cancelled reader invalidated cache");
    }

    public static void main(String[] args) {
        edits();
        unrelated();
        cancelled();
    }
}
