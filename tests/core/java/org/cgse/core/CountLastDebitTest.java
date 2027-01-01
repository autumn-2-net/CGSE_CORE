// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;

/** Check last-debit separation in physical units, including nonzero ending balances. */
public final class CountLastDebitTest {
    private static PlanningBudget budget() {
        return new PlanningBudget(0, 100_000, 100_000, 8192, 16L << 20, () -> false, System::nanoTime);
    }

    private static GraphRecipe<String> recipe(String id, Map<String, Long> in, Map<String, Long> out) {
        var slots = new ArrayList<GraphRecipe.Slot<String>>();
        new TreeMap<>(in).forEach((k, v) -> slots.add(new GraphRecipe.Slot<>(k, v)));
        return new GraphRecipe<>(id, id, slots, new TreeMap<>(out));
    }

    private static void plans(List<GraphRecipe<String>> recipes, long n, long opening,
                              long residue, long fresh) {
        var compiler = new GraphCompiler<>(recipes);
        for (int z = 0; z <= 2; z++) {
            var stock = Map.of("D", opening, "Y", residue, "E", fresh - (z > 0 ? 1 : 0),
                    "F", 2 * fresh - (z == 2 ? 1 : 0));
            var need = z == 0 ? Map.of() : z == 1 ? Map.of("E", ONE) : Map.of("E", ONE, "F", ONE);
            var b = budget();
            try (var flow = new BalanceTrial<>(compiler, "T", n, stock, Set.of(), false, z != 0, b, System.nanoTime())) {
                while (!flow.step()) {}
                var plan = flow.result();
                if (plan == null || (z == 0) != plan.status().executable() || !need.equals(plan.missingExact()))
                    throw new AssertionError("turn " + n + ", shortage " + need + ", " + b.diagnostics());
                var actual = PlanVerifier.initialExact(plan.steps(), plan.recipes(), "T", n, plan.seeds());
                if (!actual.equals(plan.initialExact())) throw new AssertionError("initial");
                var shortages = new HashMap<String, BigInteger>();
                actual.forEach((k, v) -> {
                    var shortfall = v.subtract(valueOf(stock.getOrDefault(k, 0L)));
                    if (shortfall.signum() > 0) shortages.put(k, shortfall);
                });
                if (!shortages.equals(need)) throw new AssertionError(shortages);
                var paid = new GraphPlan<>("T", n, false, plan.steps(), plan.recipes(), actual, plan.seeds(),
                        Map.of(), PlanningStatus.funded(), 0, 0);
                PlanVerifier.verify(paid);
                PlanVerifier.verifyRuntimeInventory(paid);
            }
            if (b.reservedBytes() != 0) throw new AssertionError("reservation leak");
        }
    }

    private static void turns(Random random) {
        for (int i = 0; i < 48; i++) {
            long d = random.nextInt(2000) + 1, u = random.nextInt(500) + 1;
            var rules = new ArrayList<GraphRecipe<String>>();
            rules.add(recipe("fresh", Map.of("E", 1L, "F", 2L), Map.of("Y", u)));

            // Before the nth delivery, at most 3 + 4(n - 1) D are available.
            // Greedily spend triples each turn and cover the rest with fresh
            // Y. At n = 1 mod 3 the pooled optimum leaves ONE D, not zero.
            // Two consumers prevent contraction to an exclusive drain.
            long n = switch (i % 4) { case 0 -> 1; case 1 -> 4; case 2 -> 67; default -> 30_001; };
            rules.add(recipe("turn", Map.of("Y", 2 * u), Map.of("T", 1L, "D", 4 * d)));
            rules.add(recipe("first", Map.of("D", 3 * d), Map.of("Y", u)));
            rules.add(recipe("second", Map.of("D", 8 * d), Map.of("Y", u)));
            Collections.shuffle(rules, random);
            plans(rules, n, 3 * d + random.nextInt((int) d), random.nextInt((int) u),
                    2 * n - (3 + 4 * (n - 1)) / 3);

            // A whole terminal return is unavailable until after delivery.
            // Spend q + extra first and q each following turn. The fresh
            // route is the only other way to pay for Y.
            rules.removeIf(r -> !r.id().equals("fresh"));
            n = i % 2 == 0 ? 1_000_000_007 : 1 + random.nextInt(71);
            long q = 2 + random.nextInt(7000);
            long extra = random.nextInt(3) + 1, ratio = 1 + random.nextInt(7);
            long b = extra * ratio + 1 + random.nextInt(5);
            String key = "D";
            long size = d;
            for (int j = i % 5; j > 0; j--) {
                long v = 1 + random.nextInt(200);
                String next = "H" + j;
                rules.add(recipe("relay" + j, Map.of(key, size), Map.of(next, v)));
                key = next;
                size = v;
            }
            rules.add(recipe("reclaim", Map.of(key, size), Map.of("Y", u * ratio)));
            rules.add(recipe("finish", Map.of("Y", (q * ratio + b) * u), Map.of("T", 1L, "D", q * d)));
            Collections.shuffle(rules, random);
            plans(rules, n, (q + extra) * d + random.nextInt((int) d), random.nextInt((int) u),
                    n * b - extra * ratio);
        }
    }

    // With an independent use of Y, spending the last D after the return
    // can be required. A co-product can likewise be the real demand.
    private static void branches() {
        for (boolean shared : List.of(false, true)) {
            var rules = new ArrayList<GraphRecipe<String>>();
            rules.add(recipe("buy", Map.of("E", 1L, "F", 2L), Map.of("Y", 1L)));
            rules.add(recipe("reclaim", Map.of("D", 1L),
                    shared ? Map.of("Y", 1L) : Map.of("Y", 1L, "Z", 1L)));
            rules.add(recipe("return", Map.of("Y", 2L), Map.of("W", 1L, "D", 1L)));
            rules.add(recipe("goal", Map.of("W", 1L, shared ? "Y" : "Z", shared ? 1L : 2L), Map.of("T", 1L)));
            // Reclaim the opening D, buy one Y, return, reclaim, deliver.
            plans(rules, 1, 1, 0, 1);
        }
    }

    // A legal word must survive separation. If the proposed ending is
    // lowered, every cut has to be paid by that same independent word.
    private static void physicalBalances(Random rng) {
        int separated = 0;
        for (int sample = 0; sample < 4096; sample++) {
            int places = 2 + rng.nextInt(7), recipes = 2 + rng.nextInt(9);
            int[][] delta = new int[places][recipes];
            for (var row : delta)
                for (int i = 0; i < recipes; i++) row[i] = rng.nextInt(13) - 6;
            int[] held = new int[places], opening = new int[places];
            int runs = 1 + rng.nextInt(24);
            for (int n = 0; n < runs; n++) {
                int j = rng.nextInt(recipes);
                for (int p = 0; p < places; p++) {
                    held[p] += delta[p][j];
                    if (held[p] < 0) {
                        opening[p] -= held[p];
                        held[p] = 0;
                    }
                }
            }
            for (int mode = 0; mode <= 1; mode++) {
                int[] goal = held.clone();
                var b = budget();
                try (var trap = new CountStockTrap(recipes, b)) {
                    for (int p = 0; p < places; p++) {
                        if (mode != 0) goal[p] = rng.nextInt(Math.min(3, held[p]) + 1);
                        if (!trap.begin(p, opening[p] > goal[p], goal[p] == 0))
                            throw new AssertionError("stock");
                        for (int j = 0; j < recipes; j++) {
                            int v = delta[p][j];
                            if ((v < 0 || v > goal[p]) && !trap.arc(j, Integer.signum(v)))
                                throw new AssertionError("arc");
                        }
                    }
                    while (!trap.step()) {}
                    for (var cut : trap.cuts()) {
                        boolean paid = false;
                        for (int p : cut.increases()) paid |= held[p] > goal[p];
                        if (!paid) throw new AssertionError("legal sequence rejected " + sample);
                        separated++;
                    }
                }
                if (b.reservedBytes() != 0) throw new AssertionError("trap retained");
            }
        }
        if (separated == 0) throw new AssertionError("no strict cut");
    }

    // A gain of A still needs its first A. And a point spending both
    // stocks down to zero has no possible last debit. A legal word after
    // the two supplies is gain^4, recycle^8, use^4, finish^8 (6 A left).
    private static void coupledRefunds() {
        var routes = List.of(
                recipe("gain", Map.of("A", 1L, "B", 7L), Map.of("A", 5L, "X", 1L)),
                recipe("recycle", Map.of("A", 5L, "B", 4L), Map.of("A", 1L, "B", 1L, "Y", 1L)),
                recipe("use", Map.of("A", 4L, "B", 2L), Map.of("A", 2L, "X", 1L)),
                recipe("alternate", Map.of("A", 6L, "B", 3L), Map.of("A", 1L, "Y", 1L)));
        var stock = Map.of("P", 30L, "Q", 60L);
        for (int i = 0; i < 24; i++) {
            var remaining = new ArrayList<>(routes);
            var rules = new ArrayList<GraphRecipe<String>>();
            int rank = i;
            while (!remaining.isEmpty()) {
                int n = remaining.size();
                rules.add(remaining.remove(rank % n));
                rank /= n;
            }
            rules.add(recipe("A", Map.of("P", 1L), Map.of("A", 1L)));
            rules.add(recipe("B", Map.of("Q", 1L), Map.of("B", 1L)));
            rules.add(recipe("finish", Map.of("X", 1L, "Y", 1L), Map.of("T", 1L)));
            var b = budget();
            var plan = new GraphPlanner<>(new GraphCompiler<>(rules)).plan("T", 8, stock, false, true, b);
            if (!plan.status().executable() || !plan.missingExact().isEmpty())
                throw new AssertionError("lost permutation " + i + " " + b.diagnostics());
            PlanVerifier.verify(plan);
            PlanVerifier.verifyRuntimeInventory(plan);
            plan.initialExact().forEach((k, need) -> {
                if (need.compareTo(valueOf(stock.getOrDefault(k, 0L))) > 0) throw new AssertionError(k);
            });
            if (b.reservedBytes() != 0) throw new AssertionError("permutation workspace");
        }
    }

    public static void main(String[] args) {
        coupledRefunds();
        physicalBalances(new Random(7990203));
        turns(new Random(8837921));
        branches();
        System.out.println("CountLastDebitTest PASS");
    }
}
