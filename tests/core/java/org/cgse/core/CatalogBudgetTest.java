// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.CancellationException;

/** An optional immutable catalog may change future costs, never the order that prepares it. */
public final class CatalogBudgetTest {
    private static List<GraphRecipe<Integer>> chain(int n) {
        var rows = new ArrayList<GraphRecipe<Integer>>();
        for (int i = 0; i < n; i++)
            rows.add(new GraphRecipe<>("r" + i, "r" + i, List.of(new GraphRecipe.Slot<>(i, 1)), Map.of(i + 1, 1L)));
        return rows;
    }

    private static PlanningBudget budget(long search, long compile, long cache, long bytes) {
        return new PlanningBudget(0, search, compile, cache, bytes, () -> false, System::nanoTime);
    }

    private static GraphCompiler.Compiled<Integer> compile(GraphCompiler<Integer> compiler, int end, PlanningBudget b) {
        try (var a = compiler.begin(end, Map.of(), Set.of(), b)) {
            while (!a.step()) {}
            return a.result();
        } finally {
            if (b.reservedBytes() != 0 || b.searchWork() != 0) throw new AssertionError("Compile accounting");
        }
    }

    private static void closure(GraphCompiler<Integer> compiler, int end, boolean paid, PlanningBudget b) {
        var held = paid ? Map.of(0, 1L) : Map.<Integer, Long>of();
        try (var a = new MissingStockAnalysis<>(compiler, end, held, Set.of(), Set.of(), Set.of(), true, b)) {
            while (!a.step()) {}
            if (a.blocked() == paid) throw new AssertionError("Changed startup reachability");
        }
        if (b.reservedBytes() != 0 || b.compilationWork() != 0) throw new AssertionError("Startup accounting");
    }

    private static void independent() {
        int n = 72;
        var rows = chain(n);
        long bytes = 4L << 20;
        var cold = budget(1, 50_000, 0, bytes);
        var reference = compile(new GraphCompiler<>(rows), n, cold);
        var scan = budget(50_000, 1, 0, bytes);
        closure(new GraphCompiler<>(rows), n, false, scan);
        for (int cache : new int[]{0, 1, 2_000}) {
            for (boolean tight : new boolean[]{false, true}) {
                boolean retained = cache == 2_000 && !tight;
                var c = new GraphCompiler<>(rows);
                c.catalogIndex();
                var b = budget(1, cold.compilationWork(), cache, tight ? cold.peakBytes() : bytes);
                if (!reference.equals(compile(c, n, b)) || cold.compilationWork() != b.compilationWork()
                        || (c.catalogIndex() != null) != retained || b.cachePreparationWork() > cache)
                    throw new AssertionError("Optional indexing changed compilation " + cache + "/" + tight);
                var d = new GraphCompiler<>(rows);
                d.catalogIndex();
                var s = budget(scan.searchWork(), 1, cache, tight ? scan.peakBytes() : bytes);
                closure(d, n, false, s);
                if (s.searchTicks() != scan.searchTicks() || (d.catalogIndex() != null) != retained
                        || s.cachePreparationWork() > cache)
                    throw new AssertionError("Optional indexing changed first use " + cache + "/" + tight);
                closure(d, n, true, budget(50_000, 1, 0, bytes));
            }
        }
        var c = new GraphCompiler<>(rows);
        c.catalogIndex();
        compile(c, n, budget(1, cold.compilationWork(), 2_000, bytes));
        var index = c.catalogIndex();
        for (int target = 2; target < 30; target++) compile(c, target, budget(1, 50_000, 0, bytes));
        if (c.cacheMetrics().caches().get("topology").evictions() == 0 || c.catalogIndex() != index
                || !reference.equals(compile(c, n, budget(1, 50_000, 0, bytes))))
            throw new AssertionError("Topology eviction lost catalog semantics");
        closure(c, n, false, budget(50_000, 1, 0, bytes));
        closure(c, n, true, budget(50_000, 1, 0, bytes));
    }

    private static void wide() {
        int n = 8_193;
        var c = new GraphCompiler<>(chain(n));
        var b = budget(1, 1, 100_000, 32L << 20);
        try (var builder = new GraphCatalogIndex.Builder<>(c.catalog(), b)) {
            while (!builder.prepare()) {}
            var index = builder.result();
            if (index == null || index.resourceCount() != n + 1 || index.estimatedBytes() > 8L << 20)
                throw new AssertionError("Affordable catalog declined");
            for (int i = 0; i < n; i++)
                if (!Arrays.equals(index.consumers(i), new int[]{i}) || !Arrays.equals(index.producers(i + 1), new int[]{i}))
                    throw new AssertionError("Misbound row " + i);
        }
        if (b.reservedBytes() != 0 || b.nodes() != 0 || b.cachePreparationWork() == 0)
            throw new AssertionError("Catalog charged the order");
    }

    // A peer can finish from its private traversal while the publisher is
    // suspended. Closing either traversal must leave an immutable index or
    // allow a fresh attempt to build one.
    private static void interleaved(boolean abandon) {
        int n = 96;
        var c = new GraphCompiler<>(chain(n));
        var first = budget(100_000, 100_000, 10_000, 4L << 20);
        var peer = budget(100_000, 100_000, 10_000, 4L << 20);
        try (var blocked = new MissingStockAnalysis<>(c, n, Map.of(), Set.of(), Set.of(), Set.of(), true, first);
             var compile = c.begin(n, Map.of(), Set.of(), peer)) {
            if (compile.step()) throw new AssertionError("Peer did not start a traversal");
            while (first.cachePreparationWork() == 0)
                if (blocked.step()) throw new AssertionError("Did not exercise concurrent preparation");
            long held = first.reservedBytes();
            while (!compile.step()) {}
            if (compile.result().recipes().size() != n || peer.cachePreparationWork() != 0 ||
                    first.reservedBytes() != held || c.catalogIndex() != null)
                throw new AssertionError("Peer duplicated, published or took over partial work");
            if (!abandon) {
                while (!blocked.step()) {}
                if (!blocked.blocked()) throw new AssertionError("Peer changed an inventory verdict");
            }
        }
        if (first.reservedBytes() != 0 || peer.reservedBytes() != 0 || abandon == (c.catalogIndex() != null))
            throw new AssertionError("Builder ownership leaked");
        var later = budget(50_000, 1, 10_000, 4L << 20);
        closure(c, n, true, later);
        if (c.catalogIndex() == null || (later.cachePreparationWork() > 0) != abandon)
            throw new AssertionError("Abandonment or completed index not visible");
    }

    private static void cancel() {
        var rows = chain(12);
        int interruptions = 0;
        for (int i = 0; i < 64; i++) {
            var c = new GraphCompiler<>(rows);
            c.catalogIndex();
            int[] left = {i};
            var active = new PlanningBudget[1];
            var b = active[0] = new PlanningBudget(0, 10_000, 10_000, 1_000, 1L << 20,
                    () -> active[0] != null && active[0].cachePreparationWork() > 0 && --left[0] < 0,
                    System::nanoTime);
            try {
                compile(c, rows.size(), b);
            } catch (CancellationException expected) {
                if (c.catalogIndex() != null) throw new AssertionError("Partial publication");
                interruptions++;
                closure(c, rows.size(), false, budget(50_000, 1, 2_000, 1L << 20));
                if (c.catalogIndex() == null) throw new AssertionError("Cancelled publisher still owns preparation");
            }
        }
        if (interruptions == 0) throw new AssertionError("No cancellation inside preparation");
    }

    public static void main(String[] args) {
        independent();
        interleaved(true);
        interleaved(false);
        wide();
        cancel();
    }
}
