// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** The same shared raw stock must pay for every lot, including returns and competing producers. */
public final class AllocationFrontierTest {
    private static PlanningBudget budget(long memory) {
        return new PlanningBudget(0, 500_000, memory, () -> false, System::nanoTime);
    }

    private static GraphPlan<String> allocate(List<GraphRecipe<String>> recipes, Map<String, Long> stock,
                                              PlanningBudget budget, int ticket) {
        var search = new AllocationSearch<>(new GraphCompiler<>(recipes), "T", 1, stock, Set.of(), Map.of(),
                false, true, Set.of(), budget, System.nanoTime());
        try {
            if (ticket == 0) while (!search.step()) {}
            else CountFrontierChecks.finish(budget, ticket, search::step);
            return search.result();
        } finally {
            search.discard();
            if (budget.reservedBytes() != 0) throw new AssertionError("Allocation retained its branch workspace");
        }
    }

    private static void verify(GraphPlan<String> plan, Map<String, Long> stock, Map<String, Long> missing) {
        if (plan == null || plan.status().executable() != missing.isEmpty() || !plan.missing().equals(missing))
            throw new AssertionError("Expected " + missing + ", got " +
                    (plan == null ? "no result" : plan.status() + " " + plan.missing()));
        var paid = plan.status().executable() ? plan : plan.fundedForVerification();
        PlanVerifier.verify(paid);
        PlanVerifier.verifyRuntimeInventory(paid);
        var audit = PrimitivePlanOracle.summary(plan.steps(), plan.recipes(), new IdentityHashMap<>());
        if (!BigInteger.ONE.equals(audit.delta().get("T"))) throw new AssertionError("Incorrect delivery");
        for (var entry : audit.need().entrySet()) {
            var key = entry.getKey();
            var gap = entry.getValue().subtract(BigInteger.valueOf(stock.getOrDefault(key, 0L))).max(BigInteger.ZERO);
            if (!gap.equals(BigInteger.valueOf(missing.getOrDefault(key, 0L))))
                throw new AssertionError("Unpaid prefix for " + key);
        }
    }

    private static GraphRecipe<String> row(String id, String in, String out) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(in, 1)), Map.of(out, 1L));
    }

    private static void deep() {
        // Spending C on S prevents Y. Spend Z instead and return the single
        // Y token through 2,100 alternating production rounds.
        var stock = Map.of("A", 1L, "C", 1L, "Z", 1L);
        var recipes = List.of(
                new GraphRecipe<>("finish", "finish", List.of(new GraphRecipe.Slot<>("S", 1),
                        new GraphRecipe.Slot<>("Y", 1), new GraphRecipe.Slot<>("X", 2100)), Map.of("T", 1L)),
                row("early", "C", "S"), row("later", "Z", "S"), row("start", "C", "Y"),
                new GraphRecipe<>("forward", "forward", List.of(new GraphRecipe.Slot<>("A", 1),
                        new GraphRecipe.Slot<>("Y", 1)), Map.of("B", 1L, "X", 1L, "Y", 1L)),
                row("back", "B", "A"));
        verify(allocate(recipes, stock, budget(16L << 20), 17), stock, Map.of());
        var tight = allocate(recipes, stock, budget(1L << 20), 0);
        if (tight != null) verify(tight, stock, Map.of());
    }

    private static void alternatives(long n, long q, int width, int ticket) {
        // Every raw unit is needed. Exactly q must go to the joint producer.
        // Any more overspends coupons. Any fewer misses at least one Q.
        var stock = new LinkedHashMap<String, Long>();
        stock.put("raw", n);
        stock.put("coupon", q);
        var rows = new ArrayList<GraphRecipe<String>>();
        rows.add(new GraphRecipe<>("finish", "finish", List.of(new GraphRecipe.Slot<>("P", n),
                new GraphRecipe.Slot<>("Q", q)), Map.of("T", 1L)));
        for (int i = 0; i < width; i++) {
            String gate = "gate" + i;
            stock.put(gate, 1L);
            rows.add(new GraphRecipe<>("ordinary" + i, "ordinary", List.of(new GraphRecipe.Slot<>("raw", 1),
                    new GraphRecipe.Slot<>(gate, 1)), Map.of("P", 1L, gate, 1L)));
        }
        rows.add(new GraphRecipe<>("joint", "joint", List.of(new GraphRecipe.Slot<>("raw", 1),
                new GraphRecipe.Slot<>("coupon", 1)), Map.of("P", 1L, "Q", 1L)));
        verify(allocate(rows, stock, budget(16L << 20), ticket), stock, Map.of());

        if (width == 32) {
            stock.put("raw", n - 1);
            var b = budget(16L << 20);
            var owner = new GraphPlanningWork<>(new GraphCompiler<>(rows), "T", 1, stock, false, true, b);
            try {
                while (!owner.step()) {}
                verify(owner.result(), stock, Map.of("raw", 1L));
            } finally {
                owner.close();
                if (b.reservedBytes() != 0) throw new AssertionError("Refill retained its allocation");
            }
        }
    }

    private static void prefixes() {
        String stock = "graph.allocation.stock", demand = "graph.allocation.demand";
        var inputs = Map.of("ore", 1L);
        var recipes = List.of(row("finish", "part", "T"), row("make", "ore", "part"));
        for (var disabled : List.of(Set.<String>of(), Set.of(stock), Set.of(demand), Set.of(stock, demand))) {
            var bill = budget(1L << 20).disableAlgorithms(disabled);
            bill.enableAlgorithmMetrics();
            var plan = allocate(recipes, inputs, bill, 1);
            verify(plan, inputs, Map.of());
            var report = bill.algorithmMetrics();
            for (var id : disabled) if (report.algorithms().containsKey(id))
                throw new AssertionError("Disabled prefix was scheduled " + id);
            if (disabled.size() < 2) {
                String origin = bill.sourceOf(plan);
                if (!Set.of(stock, demand).contains(origin) || disabled.contains(origin))
                    throw new AssertionError("Verified prefix lost its owner " + origin);
            }
            if (!report.instances().equals(bill.algorithmMetrics().instances()))
                throw new AssertionError("Allocation ticket outlived result");
        }

        // One raw unit is split across P and Q by the joint producer.
        // Every operating policy must reject spending that unit twice.
        var joint = new GraphRecipe<>("joint", "joint", List.of(new GraphRecipe.Slot<>("ore", 1)),
                Map.of("P", 1L, "Q", 1L));
        var finish = new GraphRecipe<>("finish", "finish", List.of(new GraphRecipe.Slot<>("P", 1),
                new GraphRecipe.Slot<>("Q", 1)), Map.of("T", 1L));
        var left = row("p", "ore", "P");
        var right = row("q", "ore", "Q");
        for (var catalog : List.of(List.of(joint, left, right, finish), List.of(finish, right, left, joint))) {
            var complete = budget(1L << 20);
            verify(allocate(catalog, inputs, complete, 0), inputs, Map.of());
            for (long bytes : new long[]{512, 1024, 2048, 4096, 8192, 16384}) {
                var tight = budget(bytes);
                var answer = allocate(catalog, inputs, tight, 0);
                if (answer != null) verify(answer, inputs, Map.of());
                if (tight.peakBytes() > bytes) throw new AssertionError("Workspace exceeded the order limit");
            }
        }
    }

    public static void main(String[] args) {
        prefixes();
        deep();
        for (long n : new long[]{31, 32, 33, Long.MAX_VALUE}) {
            alternatives(n, 1, 1, 17);
            alternatives(n, n / 2, 1, 0);
            alternatives(n, n - 1, 1, 1);
        }
        alternatives(1_000_000, 999_997, 32, 17);
        alternatives(1_000_000, 999_997, 1024, 17);
    }
}
