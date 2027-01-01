// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Removing optional work cannot confer proof status on a failed selection. */
public final class GraphServiceIsolationTest {
    private static final Set<String> OPTIONAL = Set.of(
            "graph.counts", "graph.balance", "graph.allocation", "graph.first_supply", "graph.stock_supply",
            "graph.source_scout", "graph.stock_view", "graph.output_view", "graph.quantity", "graph.count_proposals",
            "graph.conflict", "graph.seeds", "graph.positive_refill", "graph.receipt_exchange", "graph.bootstrap",
            "graph.opening.first", "graph.opening.price", "graph.opening.metered", "graph.coproducts",
            "graph.series", "graph.return_series", "graph.terminal_prices", "graph.program.trim",
            "graph.program.order", "graph.program.factor");

    private static GraphRecipe<String> make(String raw) {
        return new GraphRecipe<>(raw, raw, List.of(new GraphRecipe.Slot<>(raw, 1)), Map.of("product", 1L));
    }

    private record Outcome(PlanningStatus result, Map<String, BigInteger> patternTimes,
                           Map<String, BigInteger> missing, long work) {}

    private static Outcome run(long amount, Map<String, Long> stock, Set<String> disabled, boolean trace) {
        var budget = new PlanningBudget(0, 500_000, 16L << 20, () -> false, System::nanoTime)
                .disableAlgorithms(disabled);
        if (trace) budget.enableAlgorithmMetrics();
        var compiler = new GraphCompiler<>(List.of(make("ore"), make("scrap")));
        var work = new GraphPlanningWork<>(compiler, "product", amount, stock, false, true, budget);
        try {
            while (!work.step()) {
                if (work.latest().status().originalInfeasible()) throw new AssertionError("False proof during search");
            }
            var plan = work.result();
            if (plan != work.latest().plan() || work.latest().status().originalInfeasible())
                throw new AssertionError("Unstable terminal event " + plan.status());
            if (!plan.status().executable() && !plan.status().conditionalPreview() && plan.status().unresolved() == false)
                throw new AssertionError("Failed search classified as " + plan.status() + " " + disabled);
            if (!plan.status().executable() && (amount == 1 || disabled.isEmpty()))
                throw new AssertionError("Missing trivial or baseline solution");
            if (!plan.status().executable() && !plan.status().conditionalPreview())
                return new Outcome(plan.status(), Map.of(), Map.of(), budget.nodes());
            var funded = plan.fundedForVerification();
            PlanVerifier.verify(funded);
            PlanVerifier.verifyRuntimeInventory(funded);
            var made = BigInteger.ZERO;
            for (var raw : List.of("ore", "scrap")) {
                var paid = BigInteger.valueOf(stock.getOrDefault(raw, 0L))
                        .add(plan.missingExact().getOrDefault(raw, BigInteger.ZERO));
                var runs = plan.patternTimesExact().getOrDefault(raw, BigInteger.ZERO);
                if (runs.compareTo(paid) > 0) throw new AssertionError("Spent unpaid material");
                made = made.add(runs);
            }
            if (made.compareTo(BigInteger.valueOf(amount)) < 0) throw new AssertionError("Under-delivery");
            if (trace && plan.status().executable()) {
                String id = budget.sourceOf(plan);
                if (id == null || disabled.contains(id)) throw new AssertionError("Wrong producer " + id);
            }
            return new Outcome(plan.status(), plan.patternTimesExact(), plan.missingExact(), budget.nodes());
        } finally {
            work.close();
            if (budget.reservedBytes() != 0) throw new AssertionError("Unreleased service");
            if (trace) {
                var retired = budget.algorithmMetrics().instances();
                if (!retired.equals(budget.algorithmMetrics().instances()))
                    throw new AssertionError("Retired graph tickets continue accruing wait");
            }
        }
    }

    public static void main(String[] args) {
        var stock = Map.of("ore", 1L, "scrap", 1L);
        for (long n : new long[] {1, 2}) {
            for (var disabled : List.of(Set.<String>of(), OPTIONAL)) {
                var plain = run(n, stock, disabled, false);
                var traced = run(n, stock, disabled, true);
                if (!plain.equals(traced)) throw new AssertionError("Tracing changed search");
            }
            for (String id : OPTIONAL) run(n, stock, Set.of(id), true);
        }
    }
}
