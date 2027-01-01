// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;

/** Original inventory and retained allocation frontiers share a single budget. */
public final class CountAllocationGrantTest {
    private final Map<String, Long> stock = new LinkedHashMap<>();
    private final List<GraphRecipe<String>> recipes = new ArrayList<>();

    // Two ways to process each ore. Every batch supplies one private part
    // and three co-products for one line. Alternating lines supply a full
    // order. The private parts force every batch, even on the short order.
    private CountAllocationGrantTest(int groups, boolean shortOne) {
        var demand = new LinkedHashMap<String, Long>();
        for (int i = 0; i < groups; i++) {
            long batches = 1 + i % 3, cost = 2 + i % 5;
            stock.put("ore" + i, batches * cost - (shortOne && i == 0 ? 1 : 0));
            demand.put("part" + i, batches);
            for (int line = 0; line < 2; line++) {
                var outputs = new LinkedHashMap<String, Long>();
                outputs.put("part" + i, 1L);
                for (int d = 0; d < 3; d++) {
                    long units = 1 + (i * i * (d + 1) + i * (4 + d) + d * 3) % (7 + 4 * d);
                    String key = "item" + line + "_" + d;
                    outputs.put(key, units);
                    demand.merge(key, line == i % 2 ? batches * units : 0L, Long::sum);
                }
                recipes.add(new GraphRecipe<>("r" + i + "_" + line, "",
                        List.of(new GraphRecipe.Slot<>("ore" + i, cost)), outputs));
            }
        }
        // Keep one prepaid part without changing the required batch counts.
        stock.put("part0", 1L);
        demand.merge("part0", 1L, Long::sum);
        recipes.add(new GraphRecipe<>("assemble", "", demand.entrySet().stream()
                .map(e -> new GraphRecipe.Slot<>(e.getKey(), e.getValue())).toList(), Map.of("goal", 1L)));
    }

    public static void main(String[] args) throws Exception {
        new CountAllocationGrantTest(12, false).handoff(false);
        var shortfall = new CountAllocationGrantTest(12, true);
        shortfall.handoff(true);
        shortfall.box("ore0");
        shortfall.box("ore1");
        var larger = new CountAllocationGrantTest(29, false);
        larger.completion(false);
        larger.completion(true);
        System.out.println("Allocation handoff, priced bill, request turns, resume and cancellation passed");
    }

    private void box(String credit) {
        var budget = budget();
        var proofs = new CountProof.Journal(1L << 20);
        budget.proofJournal(proofs);
        var compiler = new GraphCompiler<>(recipes);
        try (var search = new CountFunding<>(compiler, "goal", 1, Map.copyOf(stock), Map.of(), Set.of(),
                Set.of(), false, true, Map.of(credit, BigInteger.ONE), budget, System.nanoTime())) {
            while (!search.step()) check(budget.proofJournal() == proofs, "Projection escaped a turn");
            if (credit.equals("ore0")) {
                verify(search.result(), true);
                check(search.atCap(), "Unavoidable shortage not attained");
            } else check(search.result() == null, "Spent unadmitted credit");
            check(budget.candidates().firstVerifiedSearchWork() < 0, "Positive credit marked original order executable");
            check(proofs.entries().isEmpty() && proofs.executions().isEmpty() && proofs.root() == null,
                    "Projected proof leaked to original domain");
        }
        check(budget.reservedBytes() == 0, "Purchase view leaked");
    }

    private void handoff(boolean priced) throws Exception {
        var budget = budget();
        var task = new GraphPlanner<>(new GraphCompiler<>(recipes)).begin("goal", 1, stock, false, true, budget);
        try {
            while (!task.step()) {}
            verify(task.result(), priced);
        } finally { task.close(); }
        check(budget.reservedBytes() == 0, "Inventory trial leaked");
    }

    private void completion(boolean cancel) throws Exception {
        var budget = budget();
        try (var search = new IntegerCountSearch<>(new GraphCompiler<>(recipes), "goal", 1, stock,
                Map.of(), Set.of(), Set.of(), false, true, budget, System.nanoTime())) {
            var queue = new AnytimeQueue(budget);
            queue.add(search);
            try (var initial = queue.select().begin()) {
                do { check(!search.step(), "Missing allocation frontier"); } while (!initial.yielded());
            }
            check(search.result() == null && !search.infeasible(), "Pause became a conclusion");
            long before = budget.searchWork();
            try (var resumed = queue.select().begin()) {
                do { check(!search.step(), "Missing resumed allocation frontier"); } while (!resumed.yielded());
            }
            check(budget.searchWork() >= before, "Count allocation refunded earlier work");
            if (cancel) {
                budget.cancel();
                try { search.step(); throw new AssertionError("Cancellation ignored"); }
                catch (CancellationException expected) { }
            } else {
                while (!search.step()) {}
                verify(search.result(), false);
            }
        }
        check(budget.reservedBytes() == 0, "Count continuation leaked");
    }

    private void verify(GraphPlan<String> plan, boolean priced) {
        check(plan != null && plan.status().executable() != priced, "Unexpected inventory status");
        var paid = plan.missingExact();
        check(paid.equals(priced ? Map.of("ore0", BigInteger.ONE) : Map.of()),
                "Expected exact original shortfall, received " + plan.status() + " " + paid);
        var byId = new HashMap<String, GraphRecipe<String>>();
        recipes.forEach(r -> byId.put(r.id(), r));
        var summary = HistoricalFixtures.summary(plan.steps(), byId);
        summary.need().forEach((k, n) -> check(n.compareTo(BigInteger.valueOf(stock.getOrDefault(k, 0L))
                .add(paid.getOrDefault(k, BigInteger.ZERO))) <= 0, "Unfunded prefix"));
        check(summary.delta().getOrDefault("goal", BigInteger.ZERO).signum() > 0, "Missing assembly");
    }

    private static PlanningBudget budget() { return new PlanningBudget(0, 2_000_000, 128L << 20, () -> false, System::nanoTime); }
    private static void check(boolean ok, String detail) { if (!ok) throw new AssertionError(detail); }
}
