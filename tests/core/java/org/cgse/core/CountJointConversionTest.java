// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import static java.math.BigInteger.valueOf;

/** A single token powers the joint source. Conversion competes with a direct bill for its spare output. */
public final class CountJointConversionTest {
    static final Map<String, Long> STOCK = Map.of("R", 2L, "Q", 1586L, "C0", 1L);
    static final int AMOUNT = 29;

    static GraphCompiler<String> compiler(boolean reverse) {
        var rows = new ArrayList<GraphRecipe<String>>();
        var direct = new LinkedHashMap<String, Long>();
        direct.put("A", 4L);
        direct.put("B", 12L);
        direct.put("C0", 1L);
        rows.add(new GraphRecipe<>("direct", "direct", List.of(new GraphRecipe.Slot<>("R", 5),
                new GraphRecipe.Slot<>("Q", 7), new GraphRecipe.Slot<>("C218", 1)), direct));
        rows.add(new GraphRecipe<>("convert", "convert", List.of(new GraphRecipe.Slot<>("B", 15),
                new GraphRecipe.Slot<>("R", 12), new GraphRecipe.Slot<>("Q", 6)), Map.of("A", 14L)));
        rows.add(new GraphRecipe<>("goal", "goal", List.of(new GraphRecipe.Slot<>("A", 25),
                new GraphRecipe.Slot<>("B", 11), new GraphRecipe.Slot<>("R", 4)), Map.of("T", 1L)));
        for (int i = 0; i < 218; i++) {
            String id = "p" + i;
            rows.add(new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>("C" + i, 1)),
                    Map.of("C" + (i + 1), 1L)));
        }
        if (reverse) Collections.reverse(rows);
        return new GraphCompiler<>(rows);
    }

    static long optimum() {
        // Any one-key payment must buy R. Both production routes spend Q,
        // so these finite intervals cover every candidate with Q funded.
        long best = Long.MAX_VALUE;
        for (long x = 0; x * 7 <= STOCK.get("Q"); x++) {
            for (long y = 0; x * 7 + y * 6 <= STOCK.get("Q"); y++) {
                if (x * 4 + y * 14 >= 25 * AMOUNT && x * 12 >= 15 * y + 11 * AMOUNT)
                    best = Math.min(best, x * 5 + y * 12 + AMOUNT * 4 - STOCK.get("R"));
            }
        }
        return best;
    }

    static void verify(GraphPlan<String> plan, boolean minimum) {
        if (plan == null || plan.status().executable() || !plan.missing().keySet().equals(Set.of("R")) ||
                !plan.target().equals("T") || plan.amount() != AMOUNT || !plan.preserveSeeds())
            throw new AssertionError("Expected a single R bill");
        long needed = plan.missing().get("R");
        long min = optimum();
        if (needed < min || minimum && needed != min)
            throw new AssertionError("Bill " + needed + " versus independent minimum " + min);
        var paid = plan.fundedForVerification();
        PlanVerifier.verify(paid);
        PlanVerifier.verifyRuntimeInventory(paid);
        var fold = SequenceSummary.of(plan.steps(), plan.recipes());
        if (fold.delta("C0").signum() != 0 || !fold.required("C0").equals(valueOf(1)) ||
                !fold.delta("T").equals(valueOf(AMOUNT))) throw new AssertionError("Broken token or delivery");
        var needs = PlanVerifier.initialExact(plan.steps(), plan.recipes(), "T", AMOUNT, plan.seeds());
        needs.forEach((k, q) -> {
            long funded = STOCK.getOrDefault(k, 0L) + plan.missing().getOrDefault(k, 0L);
            if (q.compareTo(valueOf(funded)) > 0) throw new AssertionError("Double spending " + k);
        });
    }

    static PlanningBudget budget(long cap) {
        return new PlanningBudget(0, 2_000_000, 2_000_000, 8192, cap,
                () -> false, System::nanoTime);
    }

    private static void interrupted(boolean reverse) {
        var budget = budget(32L << 20);
        var prices = new CountSupplySearch<>(compiler(reverse), "T", AMOUNT, STOCK,
                Set.of(), true, budget, 0);
        GraphPlan<String> released;
        try {
            boolean done;
            do {
                done = prices.step();
                released = prices.result();
            } while (released == null && !done);
            verify(released, false);
            if (!done) {
                budget.cancel();
                try {
                    prices.step();
                    throw new AssertionError("Cancelled price search kept working");
                } catch (java.util.concurrent.CancellationException expected) {
                    verify(prices.result(), false);
                }
            }
        } finally {
            prices.close();
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Leaked bill memory");
        verify(released, false);
    }

    public static void main(String[] args) {
        for (boolean reverse : new boolean[]{false, true}) {
            interrupted(reverse);
            var b = budget(128L << 20);
            var search = new GraphPlanningWork<>(compiler(reverse), "T", AMOUNT, STOCK, true, true, b);
            try {
                while (!search.step()) { /* single worker */ }
                verify(search.result(), true);
            } finally {
                search.close();
            }
            if (b.reservedBytes() != 0) throw new AssertionError("Leaked search memory");
        }
    }
}
