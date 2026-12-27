// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.math.BigInteger;

/** The last stock check, not optional output statistics, pays for a direct replacement. */
public final class PrefixAccountingTest {
    private static Object field(Object obj, String name) throws Exception {
        var f = obj.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(obj);
    }

    private static long run(boolean next, long limit, boolean local, boolean complete) throws Exception {
        var a = MissingMaterialExpansionTest.recipe("old", Map.of("R", 3L), Map.of("G", 1L));
        var b = MissingMaterialExpansionTest.recipe("new", Map.of("R", 1L), Map.of("G", 1L));
        var stock = Map.of("R", 1L);
        var original = RefillWordPruningTest.literalPlan(List.of(a), new PlanStep.Batch("old", 1), Map.of(), stock, Set.of());
        var budget = new PlanningBudget(0, local ? 8 * limit : 4_000_000, 4_000_000, 8192, 64L << 20,() -> false, System::nanoTime, next);
        var compiler = new GraphCompiler<>(List.of(a, b));
        long at = -1;
        try (var owner = new RefillDirectCover<>(compiler, original, stock, Set.of(), Set.of(), true, budget)) {
            if (!local) budget.charge(4_000_000 - limit);
            while (!owner.step()) {
                Object nested = field(owner, "trial");
                if (nested == null) continue;
                Object checking = field(nested, "verification");
                if (checking == null) continue;
                if (at  == -1 && (int)field(checking, "phase") >= 2) {
                    at = budget.nodes();
                    @SuppressWarnings("unchecked") var p = (GraphPlan<String>)field(nested, "candidate");
                    if (!p.feasible() || p.preserveSeeds() || !p.initialExact().equals(Map.of("R", BigInteger.ONE)))
                        throw new AssertionError("not fully paid");
                    PlanVerifier.verify(p);
                }
            }
            var receipt = owner.result();
            if (complete != (receipt != null)) throw new AssertionError("receipt crossed its replay boundary " + at);
            if (complete) {
                RefillWordPruningTest.literalVerify(receipt, stock, Set.of());
                if (!receipt.feasible() || !receipt.patternTimesExact().equals(Map.of("new", BigInteger.ONE)))
                    throw new AssertionError("wrong batch");
                if (at < 0) at = budget.nodes();
            }
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("leaked replacement");
        return at;
    }
    public static void main(String[] args) throws Exception {
        for (boolean next : new boolean[]{true, false}) {
            long paid = run(next, 4_000_000, false, true);
            if (paid <= 1) throw new AssertionError("window missing");
            run(next, paid - 1, false, false);
            run(next, paid, false, true);
            run(next, paid, true, true);
        }
    }
}
