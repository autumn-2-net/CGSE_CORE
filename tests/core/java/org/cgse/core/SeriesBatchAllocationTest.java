// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;

/** Independent whole-order cover by enumerating the physical counts on each arm. */
public final class SeriesBatchAllocationTest {
    private static GraphRecipe<String> edge(String id, String in, long c, String out, long a) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(in, c)), Map.of(out, a));
    }

    private static PlanningBudget budget(long bytes) {
        return new PlanningBudget(0, 250_000, 250_000, 8192, bytes, () -> false, System::nanoTime);
    }

    private static int batches(int amount, int yield) {
        return Math.max(0, (amount + yield - 1) / yield);
    }

    /** Dynamic programming over actual item units, independent of the transformed lots. */
    private static int arm(Random rng, String key, int n, List<GraphRecipe<String>> rules,
                           Map<String, Long> stock, boolean divisible) {
        int[] dp = new int[n + 1];
        Arrays.fill(dp, Integer.MAX_VALUE);
        dp[0] = 0;
        int choices = 2 + rng.nextInt(4);
        for (int i = 0; i < choices; i++) {
            String name = key + "_" + i;
            int price = 1 + rng.nextInt(11), a = 1 + rng.nextInt(5), b = 1 + rng.nextInt(3), c = 1 + rng.nextInt(4);
            int d = divisible ? 1 : 1 + rng.nextInt(5), e = divisible ? 1 : 1 + rng.nextInt(4);
            int s = rng.nextInt(4), u = rng.nextInt(6);
            rules.add(edge("m" + name, "feed", price, "m" + name, a));
            rules.add(edge("p" + name, "m" + name, d, "p" + name, b));
            rules.add(edge(name, "p" + name, e, key, c));
            if (s > 0) stock.put("m" + name, (long) s);
            if (u > 0) stock.put("p" + name, (long) u);
            int[] next = dp.clone();
            for (int count = 0; count <= batches(n, c); count++) {
                int middle = batches(count * e - u, b);
                int cost = batches(middle * d - s, a) * price;
                for (int h = 0; h <= n; h++) if (dp[h] != Integer.MAX_VALUE) {
                    int t = Math.min(n, h + c * count);
                    next[t] = Math.min(next[t], dp[h] + cost);
                }
            }
            dp = next;
        }
        return dp[n];
    }

    private static void oracle(boolean preview) {
        var rng = new Random(20261218);
        int checked = 0;
        for (int trial = 0; trial < 512; trial++) {
            var rules = new ArrayList<GraphRecipe<String>>();
            var stock = new HashMap<String, Long>();
            int n = 1 + rng.nextInt(96);
            boolean divisible = trial % 2 == 0;
            int demand = arm(rng, "X", n, rules, stock, divisible) + arm(rng, "Y", n, rules, stock, divisible);
            int units = rng.nextInt(6);
            stock.put("feed", (long) units);
            int cost = batches(demand - units, 5) * 3;
            int deficit = Math.min(cost, rng.nextInt(3));
            stock.put("ore", (long) cost - deficit);
            rules.add(edge("feed", "ore", 3, "feed", 5));
            rules.add(new GraphRecipe<>("T", "T", List.of(new GraphRecipe.Slot<>("X", 1),
                    new GraphRecipe.Slot<>("Y", 1)), Map.of("T", 1L)));
            Collections.shuffle(rules, rng);
            var compiler = new GraphCompiler<>(rules);
            var b = budget(16L << 20);
            try (var search = new SeriesBatchAllocation<>(compiler, "T", n, stock, Map.of(), Set.of(),
                    true, false, b, System.nanoTime())) {
                if (preview) search.allowBill();
                while (!search.step()) {}
                var plan = search.result();
                if (plan == null) {
                    if (divisible || search.minimumShortfall()) throw new AssertionError("Lost cover " + trial);
                } else {
                    checked++;
                    var expected = deficit == 0 ? Map.of() : Map.of("ore", BigInteger.valueOf(deficit));
                    if (!plan.missingExact().equals(expected) || plan.status().executable() != (deficit == 0) ||
                            search.minimumShortfall() != (deficit > 0))
                        throw new AssertionError(trial + " " + expected + " " + plan.missingExact());
                    var actual = PlanVerifier.initialExact(plan.steps(), plan.recipes(), "T", n, plan.seeds());
                    if (!actual.equals(plan.initialExact()) || actual.getOrDefault("ore", BigInteger.ZERO).intValueExact() != cost)
                        throw new AssertionError("Wrong minimum at " + trial + " " + cost + " " + actual);
                    var replay = new GraphPlan<>("T", n, false, plan.steps(), plan.recipes(), actual,
                            plan.seeds(), Map.of(), PlanningStatus.funded(), 0, 0);
                    PlanVerifier.verify(replay);
                    PlanVerifier.verifyRuntimeInventory(replay);
                }
            }
            if (b.reservedBytes() != 0) throw new AssertionError("Retained trial");
        }
        System.out.println("Series minima checked " + checked + ", unsupported trials " + (512 - checked));
    }

    private static void guards() {
        var mix = List.of(edge("a", "ore", 4, "a", 3), edge("b", "ore", 7, "b", 8),
                edge("at", "a", 1, "T", 1), edge("bt", "b", 1, "T", 1));
        for (var test : List.of("cycle", "other", "shared", "return", "cancel", "memory", "wide", "force")) {
            var rules = new ArrayList<>(mix);
            switch (test) {
                case "cycle" -> rules.add(edge("back", "a", 1, "ore", 1));
                case "other" -> rules.add(edge("other", "U", 1, "T", 1));
                case "shared" -> rules.add(edge("second", "a", 1, "T", 2));
                case "return" -> rules.add(new GraphRecipe<>("co", "co", List.of(new GraphRecipe.Slot<>("ore", 1)),
                        Map.of("T", 1L, "X", 1L)));
                case "wide" -> rules.add(edge("feed", "dust", Long.MAX_VALUE, "ore", 1));
            }
            var b = budget(16L << 20);
            var opening = test.equals("force") ? Map.of("T", 5L) : Map.<String, Long>of();
            long reserve = test.equals("memory") ? b.availableBytes() - 1600 : 0;
            if (!b.tryReserve(reserve)) throw new AssertionError();
            try (var trial = new SeriesBatchAllocation<>(new GraphCompiler<>(rules), "T", Long.MAX_VALUE,
                    opening, Map.of(), Set.of(), true, false, b, System.nanoTime())) {
                if (test.equals("cancel")) {
                    trial.step();
                    b.cancel();
                    try { trial.step(); throw new AssertionError("Cancellation ignored"); }
                    catch (CancellationException expected) {}
                } else {
                    while (!trial.step()) {}
                    if (trial.minimumShortfall() != test.equals("wide")) throw new AssertionError(test);
                    if (test.equals("wide")) {
                        var plan = trial.result();
                        var expected = BigInteger.ONE.shiftLeft(60).multiply(BigInteger.valueOf(7))
                                .multiply(BigInteger.valueOf(Long.MAX_VALUE));
                        if (!Map.of("dust", expected).equals(plan.missingExact())) throw new AssertionError("Truncated");
                        var funded = new GraphPlan<>("T", plan.amount(), false, plan.steps(),
                                plan.recipes(), plan.initialExact(), plan.seeds(), Map.of(), PlanningStatus.funded(), 0, 0);
                        PlanVerifier.verify(funded);
                        try {
                            PlanVerifier.verifyRuntimeInventory(funded);
                            throw new AssertionError("Unrepresentable initial reservation accepted");
                        } catch (ArithmeticException expectedOverflow) {}
                    }
                }
            }
            b.release(reserve);
            if (b.reservedBytes() != 0) throw new AssertionError(test);
        }
    }

    public static void main(String[] args) {
        oracle(false);
        oracle(true);
        guards();
        System.out.println("SeriesBatchAllocationTest PASS");
    }
}
