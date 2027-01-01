// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;

/** Resuming a parked stock view without a grant used to continually preempt publication. */
public final class StockFrontierAdmissionTest {
    private static PlanningBudget budget(long cap) {
        return new PlanningBudget(0, cap, 16L << 20, () -> false, System::nanoTime);
    }

    private static Map<String, Long> bill(int... pairs) {
        Map<String, Long> result = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) result.put("k" + pairs[i], (long) pairs[i + 1]);
        return result;
    }

    private static GraphRecipe<String> recipe(int index, Map<String, Long> inputs, Map<String, Long> outputs) {
        return new GraphRecipe<>("r" + index, "r" + index, inputs.entrySet().stream()
                .map(e -> new GraphRecipe.Slot<>(e.getKey(), e.getValue())).toList(), outputs);
    }

    private static void interrupted(boolean cancel) {
        var b = budget(1);
        var compiler = new GraphCompiler<>(List.of(recipe(0, bill(1, 1), bill(0, 1))));
        try (var view = new GraphStockViewPortfolio<>(compiler, "k0", 1, bill(1, 1), Set.of(), Map.of(),
                Set.of(), false, true, CatalystPolicy.MINIMAL, b, 0)) {
            b.charge(1); // A sibling spent the last available search unit.
            if (cancel) b.cancel();
            try {
                while (!view.step()) {}
                throw new AssertionError("resumed with no grant");
            } catch (PlanningBudget.Exhausted exhausted) {
                if (cancel || exhausted.limit() != PlanningStatus.Stop.SEARCH_LIMIT) throw exhausted;
            } catch (CancellationException ex) {
                if (!cancel) throw ex;
            }
            if (view.result() != null || b.remainingWork() != 0) throw new AssertionError("resumed without work");
        }
        if (b.reservedBytes() != 0) throw new AssertionError("stock view leaked memory");
    }

    // PrimaryPositiveRefillTest trial 466, preserving input and output iteration order.
    private static void order(long cap) {
        var recipes = List.of(
                recipe(0, bill(2, 1, 5, 3), bill(4, 3)), recipe(1, bill(3, 3), bill(3, 2)),
                recipe(2, bill(4, 4), bill(3, 3, 2, 1)), recipe(3, bill(3, 3, 0, 1), bill(3, 1, 1, 2)),
                recipe(4, bill(0, 2, 3, 2), bill(0, 2)), recipe(5, bill(1, 1, 2, 1), bill(3, 1)),
                recipe(6, bill(0, 1), bill(3, 3)), recipe(7, bill(2, 2), bill(0, 1, 4, 1)));
        var stock = bill(0, 4, 1, 2, 2, 2, 3, 3, 4, 6, 5, 0);
        var b = budget(cap);
        var work = new GraphPlanningWork<>(new GraphCompiler<>(recipes), "k0", 4, stock, true, true, b)
                .catalysts(CatalystPolicy.MINIMAL);
        try {
            int idle = 0;
            while (!work.step()) {
                if (b.remainingWork() == 0 && ++idle > 4096) throw new AssertionError("zero-grant loop at " + cap);
            }
            var plan = work.result();
            if (!plan.status().executable() && !plan.status().conditionalPreview()) throw new AssertionError("lost paid execution " + plan.status());
            PlanVerifier.verify(plan.status().executable() ? plan : plan.fundedForVerification());
            for (var e : plan.initialExact().entrySet()) {
                var missing = e.getValue().subtract(BigInteger.valueOf(stock.getOrDefault(e.getKey(), 0L))).max(BigInteger.ZERO);
                if (!missing.equals(plan.missingExact().getOrDefault(e.getKey(), BigInteger.ZERO)))
                    throw new AssertionError("incorrect debit " + e.getKey());
            }
            b.cancel();
            if (work.result() != plan || work.limited(new PlanningBudget.Exhausted(PlanningStatus.Stop.SEARCH_LIMIT)) != plan)
                throw new AssertionError("late cancellation replaced a published plan");
        } finally { work.close(); }
        if (b.reservedBytes() != 0) throw new AssertionError("order leaked memory");
    }

    public static void main(String[] args) {
        for (long cap = 131071; cap <= 131073; cap++) order(cap);
        interrupted(false);
        interrupted(true);
    }
}
