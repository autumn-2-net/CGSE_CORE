// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Isolate conflict-pool comparisons made after the branch work has been drained. */
public final class ConflictComparisonWorkTest {
    @SuppressWarnings("unchecked")
    static boolean sample(int n) throws Exception {
        var b = new PlanningBudget(0, 1_000_000, 1_000_000, 0, 64L << 20, () -> false, () -> 0L, true);
        var recipes = new ArrayList<GraphRecipe<String>>();
        var stock = new LinkedHashMap<String, Long>();
        for (int i = 0; i < 64; ++i) {
            var raw = "A" + i;
            stock.put(raw, 1L);
            recipes.add(new GraphRecipe<>("r" + i, "r" + i, List.of(new GraphRecipe.Slot<>(raw, 1)), Map.of("T", 1L)));
        }
        boolean match;
        try (var owner = new IntegerCountSearch<>(new GraphCompiler<>(recipes), "T", 1, stock,
                Map.of(), Set.of(), Set.of(), false, true, b, 0L, null, false)) {
            owner.scout(256);
            var pending = (Deque<IntegerCountBranch<String>>) CountWorkMigrationTest.field(owner, "pending");
            var branch = pending.removeFirst();
            if (branch.model.recipes.size() != 64) throw new AssertionError("unexpected model size");
            // Each single forbidden condition x_i <= -1 is impossible for a nonnegative recipe count.
            for (int i = 0; i < n; ++i) branch.learnedChoices.add(new CountConflict(List.of(
                    new ExactLinearProgram.Constraint(Map.of(i, BigInteger.ONE), BigInteger.ONE.negate()))));
            var merge = IntegerCountSearch.class.getDeclaredMethod("merge", List.class, boolean.class);
            merge.setAccessible(true);
            long before = b.threadTicks();
            merge.invoke(owner, List.of(branch), true);
            long ticks = b.threadTicks() - before;
            long recorded = (long) CountWorkMigrationTest.field(owner, "work");
            long expected = 4L * (2L * n + (long) n * (n - 1));
            if (ticks != expected) throw new AssertionError("unexpected conflict cost " + ticks + "/" + expected);
            boolean done = owner.step();
            System.out.printf("conflicts=%d mergeTicks=%d expectedLocal=%d observedLocal=%d nextStepDone=%s paused=%s%n",
                    n, ticks, PlanningBudget.units(ticks), recorded, done, owner.paused());
            match = recorded == PlanningBudget.units(ticks) && (recorded < 256 || done && owner.paused());
        }
        if (b.reservedBytes() != 0) throw new AssertionError("lifetime");
        return match;
    }

    public static void main(String[] args) throws Exception {
        boolean ok = sample(0);
        ok &= sample(64);
        if (!ok) throw new AssertionError("charged conflict checks missing from local scout allowance");
    }
}
