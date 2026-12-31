// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

/** Read arcs, production and net gain must all survive a caller's last tick. */
public final class CountModelCompilationTest {
    private static final int N = 96;
    private static final Map<String, Long> STOCK = Map.of("T", 1L, "tool", 1L, "p0", 2L);

    public static void main(String[] args) {
        for (int warm = 0; warm <= 2; warm++) {
            check(run(warm, false).equals(run(warm, true)), "Resumption repeated or lost work");
            cancel(warm);
        }
    }

    private static GraphCompiler<String> graph(int warm) {
        var recipes = new ArrayList<GraphRecipe<String>>();
        for (int i = 0; i < N; i++) {
            var inputs = List.of(new GraphRecipe.Slot<>("p" + i, 1), new GraphRecipe.Slot<>("tool", 1));
            recipes.add(new GraphRecipe<>("r" + i, "r" + i, inputs, Map.of(i == N-1 ? "T" : "p" + (i+1), 1L, "tool", 1L)));
        }
        var graph = new GraphCompiler<>(recipes);
        for (int i = 0; i < warm; i++) {
            var b = new PlanningBudget(0, 8192, () -> false);
            try (var model = RecipeCountModel.create(graph, "T", 1, Map.of(), Map.of(), Set.of(), Set.of(), false, b)) {
                check(model != null, "Missing preheat");
            }
            check(b.reservedBytes() == 0, "Preheat leaked");
        }
        return graph;
    }

    private static PlanningBudget budget(AtomicBoolean stop) {
        return new PlanningBudget(0, 8192, 8192, 0, 1L << 20, stop::get, System::nanoTime);
    }

    private static CountModelCompilation<String> build(GraphCompiler<String> graph, PlanningBudget b) {
        return new CountModelCompilation<>(graph, "T", 2, STOCK, Map.of(), Set.of(), Set.of(), true, false, b);
    }

    private record Cost(long order, long search, long service, long peak) {}

    private static Cost run(int warm, boolean sliced) {
        var graph = graph(warm);
        var b = budget(new AtomicBoolean());
        try (var work = build(graph, b)) {
            int visits = 0;
            for (;;) {
                long before = b.serviceTicks();
                boolean done = sliced ? CountFrontierChecks.visit(b, 1, work::step) : work.step();
                if (sliced) check(b.serviceTicks() - before < 2L * PlanningBudget.WORK_SCALE, "Unsplit preparation");
                if (done) break;
                check(++visits < 8192, "Preparation restarted");
            }
            long end = b.serviceTicks();
            check(work.step() && b.serviceTicks() == end && (!sliced || visits > N), "Late or missing work");
            try (var model = work.take()) {
                check(model != null && model.keys.size() == N+2 && model.constraints.size() == N+4, "Wrong domain");
                check(model.constraints.get(0).upper().equals(BigInteger.ONE.negate()), "Wrong RHS");
                for (int i = N+2; i < N+4; i++) {
                    var row = model.constraints.get(i);
                    check(row.upper().equals(BigInteger.valueOf(-2)) &&
                            row.terms().equals(Map.of(0, BigInteger.ONE.negate())), "Missing production certificate");
                }
                check(model.productionGoals.get("T").intValueExact() == 2, "Wrong production target");
            }
        }
        check(b.reservedBytes() == 0 && b.cachePreparationWork() == 0, "Preparation leaked or wrote");
        check((b.compilationWork() == 0) == (warm > 0), "Closure erroneously rebuilt or omitted");
        // Cold visits 3 distinct ports per recipe. A hit updates only each RHS.
        // Certificate scans recipe+4 ports, all products and tool, then two output rows.
        long expected = (warm == 2 ? N+2 : N*3) + 5L*N + N+2 + 2L*N;
        check(b.searchWork() == expected, "Wrong search account " + b.searchWork() + " vs " + expected);
        return new Cost(b.threadTicks(), b.threadSearchTicks(), b.serviceTicks(), b.peakBytes());
    }

    private static void cancel(int warm) {
        var graph = graph(warm);
        var stop = new AtomicBoolean();
        var b = budget(stop);
        try (var work = build(graph, b)) {
            while (b.searchWork() < N*4)
                check(!CountFrontierChecks.visit(b, 1, work::step), "Missing partial flow");
            stop.set(true);
            try {
                work.step();
                throw new AssertionError("Cancelled flow completed");
            } catch (CancellationException expected) {
                check(b.reservedBytes() > 0, "No interrupted workspace");
            }
        }
        check(b.reservedBytes() == 0, "Cancelled flow leaked");
    }

    private static void check(boolean ok, String message) { if (!ok) throw new AssertionError(message); }
}
