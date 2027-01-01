// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/** One firing must still consider the first-purchase projection and preserve its delivery. */
public final class OpeningCandidateTest {
    private static GraphRecipe<String> row(String id, String input, long debit, String output, long gain) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(input, debit, 0)), Map.of(output, gain));
    }

    private static void check(boolean valid) {
        if (!valid) throw new AssertionError();
    }

    private static void solve(boolean reverse, long rods) throws Exception {
        var rows = new ArrayList<>(List.of(
                new GraphRecipe<>("finish", "finish", List.of(new GraphRecipe.Slot<>("R", 36, 0),
                        new GraphRecipe.Slot<>("B", 60, 1), new GraphRecipe.Slot<>("raw", 1, 2)), Map.of("T", 22L)),
                row("feedback", "T", 1, "X", 1), row("left", "X", 1, "R", 9),
                row("second", "T", 1, "Y", 1), row("right", "Y", 1, "B", 10)));
        if (reverse) Collections.reverse(rows);
        // Before any target, R + 9X cannot increase. With R=26 the deficit
        // is one. After funding it, fire left then finish. Rebuild 4X + 6Y
        // with 10T, reconvert them and finish again. Another 10T recovers
        // 27R + X + 60B, leaving 24T, enough to deliver 21.
        var stock = Map.of("R", rods, "B", 60L, "X", 1L, "raw", 10000L);
        var memory = new PlanningMemory(128L << 20);
        var budget = new PlanningBudget(0, 1_000_000, 1_000_000, 8192, 128L << 20,
                () -> false, System::nanoTime).memory(memory);
        try (var scheduler = new PlanningScheduler(1, 96, 4096, 2_000_000L)) {
            var request = new RequestPlanningWork<>(new GraphCompiler<>(rows), null, "T", 21, stock,
                    Set.of(), null, true, false, "REPORT_MISSING_ITEMS",
                    new CatalystPolicy(4096, 64), true, false, budget, () -> false, ignored -> { });
            try {
                var plan = scheduler.submit(request, budget).get(30, TimeUnit.SECONDS);
                // Incomparable catalyst policies can rank other receipts first.
                // Keep this funded word in the public archive in either case.
                if (rods < 27) {
                    var options = new ArrayList<>(plan.alternatives());
                    options.add(plan);
                    plan = options.stream().filter(p -> p.missingExact().size() == 1
                            && p.missingExact().containsValue(BigInteger.ONE)).findFirst().orElseThrow(
                                    () -> new AssertionError("Missing one-unit receipt"));
                }
                var total = plan.missingExact().values().stream().reduce(BigInteger.ZERO, BigInteger::add);
                if (!total.equals(BigInteger.valueOf(27 - rods))) throw new AssertionError(plan.missingExact());
                check(plan.status().executable() == (rods == 27));
                check(plan.amount() == 21 && plan.target().equals("T") && plan.preserveSeeds());
                var funded = new GraphPlan<>("T", 21, true, plan.steps(), plan.recipes(), plan.initialExact(),
                        plan.seeds(), Map.of(), PlanningStatus.funded(), 0, 0);
                PlanVerifier.verify(funded);
                PlanVerifier.verifyRuntimeInventory(funded);
                var bill = plan.missingExact();
                funded.initialExact().forEach((key, quantity) -> check(quantity.compareTo(
                        BigInteger.valueOf(stock.getOrDefault(key, 0L)).add(
                                bill.getOrDefault(key, BigInteger.ZERO))) <= 0));
                if (plan.status().executable()) check(!request.latest().status().originalInfeasible());
            } finally {
                request.close();
                check(budget.reservedBytes() == 0 && memory.used() == 0);
            }
        }
    }

    public static void main(String[] args) throws Exception {
        solve(false, 26);
        solve(true, 26);
        solve(false, 27);
    }
}
