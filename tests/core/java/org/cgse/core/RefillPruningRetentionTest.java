// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.*;

/** Only completed physical checks can publish a cheaper bill or net-production certificate. */
public final class RefillPruningRetentionTest {
    private static void check(boolean value, String message) { if (!value) throw new AssertionError(message); }
    private static PlanningBudget budget() { return new PlanningBudget(0, 1_000_000, 32L << 20, () -> false, System::nanoTime); }
    private static void retained(boolean terminal) {
        var stock = terminal ? Map.of("A", 1L) : Map.<String, Long>of();
        var grow = new GraphRecipe<String>("make", "make", List.of(new GraphRecipe.Slot<>("raw", 1), new GraphRecipe.Slot<>("A", 1)), Map.of("A", 2L));
        var finish = new GraphRecipe<String>("finish", "finish", List.of(new GraphRecipe.Slot<>("A", 2)), Map.of("T", 1L));
        var recipes = List.of(grow, finish);
        var bindings = new LinkedHashMap<String, GraphRecipe<String>>(); for (var r : recipes) bindings.put(r.id(), r);
        var old = new GraphPlan<>("T", 1, false,
                new PlanStep.Sequence(List.of(new PlanStep.Batch("make", 3), new PlanStep.Batch("finish", 1))),
                bindings, Map.of("raw", 3L, "A", 1L), Map.of(), terminal ? Map.of("raw", 3L) : Map.of("raw", 3L, "A", 1L), GraphPlan.Result.MISSING_INPUT, 0, 0);
        old.markNetProductionVerified();
        var compiler = new GraphCompiler<>(recipes);
        long paid;
        var b = budget();
        try (var expansion = new MissingMaterialExpansion<>(compiler, old, stock, Set.of(), Set.of(), true, false, b)) {
            while (!expansion.step()) {}
            var improved = expansion.result();
            check(improved.patternTimes().equals(Map.of("make", 1L, "finish", 1L)), "pruning fixture did not improve");
            check(improved.missing().equals(terminal ? Map.of("raw", 1L) : Map.of("raw", 1L, "A", 1L)), "pruning bill");
            check(expansion.productionVerifiedResult(improved), "completed pruning lost its production certificate");
            paid = b.searchWork();
        }
        check(b.reservedBytes() == 0, "pruning leaked memory");
        boolean sawCut = false;
        for (long limit = 1; limit <= paid; limit++) {
            b = new PlanningBudget(0, limit, () -> false);
            try (var expansion = new MissingMaterialExpansion<>(compiler, old, stock, Set.of(), Set.of(), true, false, b)) {
                try { while (!expansion.step()) {} }
                catch (PlanningBudget.Exhausted e) {
                    check(e.limit() == PlanningBudget.Limit.SEARCH_LIMIT, "unrelated interruption");
                    sawCut = true;
                }
                var p = expansion.result();
                if (p == null) {
                    check(!terminal || expansion.retainsTerminal(old), "lost completed terminal baseline");
                    p = old;
                }
                check(expansion.productionVerifiedResult(p), "production proof lost at cutoff");
                check(p.patternTimes().equals(old.patternTimes()) || p.patternTimes().equals(Map.of("make", 1L, "finish", 1L)),
                        "partially pruned manufacturing word");
                check(p.missing().get("raw").equals(p.patternTimes().get("make")) && p.missing().getOrDefault("A", 0L) == (terminal ? 0L : 1L),
                        "word and bill disagree");
            }
            check(b.reservedBytes() == 0, "interrupted expansion leaked memory");
        }
        check(sawCut, "missing budget interruption");
    }
    private static void unverifiedAndLowNet() {
        var r = new GraphRecipe<String>("make", "make", List.of(new GraphRecipe.Slot<>("raw", 1), new GraphRecipe.Slot<>("A", 1)), Map.of("A", 2L));
        var old = new GraphPlan<>("T", 1, false, new PlanStep.Batch("make", 3), Map.of("make", r),
                Map.of("raw", 3L, "A", 1L, "T", 1L), Map.of(), Map.of("raw", 3L, "A", 1L), GraphPlan.Result.MISSING_INPUT, 0, 0);
        var b = budget();
        try (var pruning = new RefillWordPruning<>(old, Map.of("T", 1L), Set.of(), false, false, b)) {
            while (!pruning.step()) check(!pruning.result().netProductionVerified(), "premature net output certificate");
            check(!pruning.result().netProductionVerified(), "target-stock delivery with zero net production certified");
        }
        check(b.reservedBytes() == 0, "low-net pruning leaked memory");
    }
    public static void main(String[] args) {
        retained(true); retained(false); unverifiedAndLowNet();
        System.out.println("RefillPruningRetentionTest passed");
    }
}
