// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** Replay must finish before a receipt is visible. Publication can only merge offers. */
public final class DirectTransferTest {
    private static GraphRecipe<String> recipe(String id, String key, long n) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(key, n)), Map.of("G", 1L));
    }

    private static final GraphRecipe<String> OLD = recipe("expensive", "raw", 2);
    private static final GraphRecipe<String> CHEAP = recipe("cheap", "raw", 1);
    private static final GraphRecipe<String> SPARE = recipe("backup", "spare", 1);
    private static final List<GraphRecipe<String>> ALL = List.of(OLD, CHEAP, SPARE);
    private static final long WORK = 1_000_000;

    private static PlanningBudget budget(long work) {
        return new PlanningBudget(0, work, WORK, 8192, 16L << 20, () -> false, System::nanoTime);
    }

    private static GraphPlan<String> bill(GraphRecipe<String> recipe, Map<String, Long> stock) {
        var key = recipe.inputs().keySet().iterator().next();
        return new GraphPlan<>("G", 1, false, new PlanStep.Batch(recipe.id(), 1), Map.of(recipe.id(), recipe),
                recipe.inputs(), Map.of(), Map.of(key, recipe.inputs().get(key) - stock.getOrDefault(key, 0L)),
                PlanningStatus.refill(false).in(PlanningStatus.Model.INCOMPLETE), 0, 0);
    }

    private static void replay(GraphPlan<String> p, Map<String, Long> stock, Set<String> excluded) {
        PlanVerifier.verify(p.fundedForVerification());
        PlanVerifier.verifyRuntimeInventory(p.fundedForVerification());
        var b = budget(WORK);
        var check = new RefillWitnessCheck<>(new GraphCompiler<>(ALL), stock, Set.of(), Map.of(), excluded, true, b);
        try {
            while (!check.step(p)) {}
            if (!check.accepted() || !check.netProduction(p)) throw new AssertionError("Bad production " + p.missing());
        } finally { check.reset(); }
        if (b.reservedBytes() != 0) throw new AssertionError("Validation leak");
    }

    private static GraphPlan<String> solve(Map<String, Long> stock, PlanningBudget b) {
        try (var search = new SeriesBatchAllocation<>(new GraphCompiler<>(ALL), "G", 1, stock, Map.of(),
                Set.of(), true, false, b, 0)) {
            search.allowBill();
            try {
                while (!search.step()) {}
            } catch (PlanningBudget.Exhausted stop) {
                if (stop.limit() != PlanningStatus.Stop.SEARCH_LIMIT || !b.workRejected()) throw stop;
            }
            var p = search.result();
            if (p != null) {
                if (!p.patternTimes().equals(Map.of("cheap", 1L)) || p.status().executable() == stock.isEmpty() ||
                        !p.initial().equals(Map.of("raw", 1L))) throw new AssertionError("Incorrect input prefix");
                replay(p, stock, Set.of());
            }
            return p;
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("Leaked replacement");
        }
    }

    private static long transfer(Map<String, Long> stock, GraphPlan<String> offer, Set<String> excluded,
                                 long work, boolean wins) {
        var b = budget(work);
        var first = bill(OLD, stock);
        try (var merge = new RefillPublication<>(first, offer, b).recheck(
                new RefillWitnessCheck<>(new GraphCompiler<>(ALL), stock, Set.of(), Map.of(), excluded, true, b))) {
            boolean improved = false;
            try {
                do {
                    var done = merge.step();
                    var p = merge.result();
                    if (improved && !p.patternTimes().containsKey("cheap"))
                        throw new AssertionError("Regressed while ranking");
                    improved = p.patternTimes().containsKey("cheap");
                    if (done) break;
                } while (true);
            } catch (PlanningBudget.Exhausted stop) {
                if (stop.limit() != PlanningStatus.Stop.SEARCH_LIMIT || work == WORK) throw stop;
            }
            long before = b.nodes();
            var retained = merge.result();
            if (b.nodes() != before) throw new AssertionError("Repeated comparison after cut");
            replay(retained, stock, excluded);
            for (var p : retained.alternatives()) replay(p, stock, excluded);
            if (retained.patternTimes().containsKey("cheap") && !wins)
                throw new AssertionError("Published an unoffered or excluded binding");
            if (wins && (improved || work == WORK) && (retained.status().executable() == stock.isEmpty() ||
                    !retained.patternTimes().equals(Map.of("cheap", 1L))))
                throw new AssertionError("Lost accepted offer");
            return b.searchWork();
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("Merge leak");
        }
    }

    public static void main(String[] args) {
        for (var stock : List.of(Map.<String, Long>of(), Map.of("raw", 1L))) {
            var b = budget(WORK);
            var offer = solve(stock, b);
            long paid = b.searchWork();
            if (offer == null || paid < 2 || solve(stock, budget(paid - 1)) != null ||
                    solve(stock, budget(paid)) == null) throw new AssertionError("Replay boundary");
            transfer(stock, bill(SPARE, stock), Set.of(), WORK, false);
            transfer(stock, offer, Set.of("cheap"), WORK, false);
            long cost = transfer(stock, offer, Set.of(), WORK, true);
            for (long cut = 1; cut <= cost; cut++) transfer(stock, offer, Set.of(), cut, true);
        }
    }
}
