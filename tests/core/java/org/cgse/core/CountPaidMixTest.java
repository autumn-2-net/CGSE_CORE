// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import static java.math.BigInteger.valueOf;

/** The spare co-product may or may not consume the sole purchased material. */
public final class CountPaidMixTest {
    private static GraphRecipe.Slot<String> use(String key, long amount) {
        return new GraphRecipe.Slot<>(key, amount);
    }

    private static PlanningBudget budget() {
        return new PlanningBudget(0, 60_000_000, 60_000_000, 8192, 32L << 20,
                () -> false, System::nanoTime, true);
    }

    private static void check(boolean reverse, boolean consumed, boolean conversion, int length) {
        var rows = new ArrayList<GraphRecipe<String>>();
        var direct = new ArrayList<>(List.of(use("Q", 7), use("C3", 1)));
        var convert = new ArrayList<>(List.of(use("Q", 6), use("B", 15)));
        if (conversion) {
            direct.add(use("R", 5));
            convert.add(use("R", 12));
        }
        var split = new LinkedHashMap<String, Long>();
        split.put("A", 4L);
        split.put("B", 12L);
        split.put("C0", 1L);
        rows.add(new GraphRecipe<>("direct", "direct", direct, split));
        rows.add(new GraphRecipe<>("convert", "convert", convert, Map.of("A", 14L)));
        for (int i = 0; i < 3; i++) {
            String id = "return" + i;
            rows.add(new GraphRecipe<>(id, id, List.of(use("C" + i, 1)), Map.of("C" + (i + 1), 1L)));
        }
        var goal = new ArrayList<>(List.of(use("A", 25), use("B", 11), use("R", 4), use("external", 1)));
        if (consumed) goal.add(new GraphRecipe.Slot<>("R", 1, 4, true, false));
        // The raw debit may span several slices. The external input has no physical row.
        for (int i = 0; i < length; ++i) {
            String id = "part" + i;
            rows.add(new GraphRecipe<>(id, id, List.of(use("R", 1)), Map.of(id, 1L)));
            goal.add(use(id, 1));
        }
        rows.add(new GraphRecipe<>("goal", "goal", goal, Map.of("T", 1L)));
        if (reverse) Collections.reverse(rows);

        var budget = budget();
        int amount = CountJointConversionTest.AMOUNT;
        var stock = CountJointConversionTest.STOCK;
        var compiler = new GraphCompiler<>(rows);
        var external = Set.of("external");
        try (var search = new CountSupplySearch<>(compiler, "T", amount, stock, external, true, budget, 0)) {
            while (!search.step()) { /* retain the result through repricing */ }
            var plan = search.result();
            long minimum = conversion ? CountJointConversionTest.optimum() :
                    (4L + length + (consumed ? 1 : 0)) * amount - stock.get("R");
            // A local bill certifies one firing order. The full planner can
            // improve it by revisiting the conversion ratio.
            if (plan == null || !plan.missingExact().keySet().equals(Set.of("R")) ||
                    plan.missingExact().get("R").compareTo(valueOf(minimum)) < 0)
                throw new AssertionError("Invalid price below the minimum");
            if (!plan.missingExact().get("R").equals(valueOf(minimum)) &&
                    (!conversion || search.tight() || search.tightTransfer()))
                throw new AssertionError("Unexpected or falsely certified excess");
            var paid = plan.fundedForVerification();
            PlanVerifier.verify(paid);
            PlanVerifier.verifyRuntimeInventory(paid);
            var summary = SequenceSummary.of(plan.steps(), plan.recipes());
            var raw = plan.missingExact().get("R").add(valueOf(stock.get("R")));
            if (!summary.delta("T").equals(valueOf(amount)) || summary.delta("C0").signum() != 0 ||
                    !summary.required("R").equals(raw))
                throw new AssertionError("Incorrect return, delivery or physical debit");
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Retained trial");
        if (conversion) {
            budget = budget();
            var planner = new GraphPlanningWork<>(compiler, "T", amount, stock, external, true, true, budget);
            try {
                while (!planner.step()) { /* exact projection remains available */ }
                var best = planner.result();
                if (!best.missingExact().equals(Map.of("R", valueOf(CountJointConversionTest.optimum()))))
                    throw new AssertionError("Lost improvement " + best.missingExact());
                PlanVerifier.verify(best.fundedForVerification());
            } finally {
                planner.close();
            }
            if (budget.reservedBytes() != 0) throw new AssertionError("Retained planner");
        }
    }

    public static void main(String[] args) {
        for (boolean reverse : List.of(false, true)) {
            check(reverse, false, false, 0);
            check(reverse, false, false, 73);
            check(reverse, true, false, 0);
            check(reverse, false, true, 0);
        }
    }
}
