// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;

/** Physical words and integer cuts for routes with unequal gross debits. */
public final class CountReturnCurveTest {
    private static PlanningBudget budget() {
        return new PlanningBudget(0, 100_000, 100_000, 8192, 16L << 20, () -> false, System::nanoTime);
    }

    private static GraphRecipe<String> recipe(String id, Map<String, Long> in, Map<String, Long> out) {
        var slots = new ArrayList<GraphRecipe.Slot<String>>();
        new TreeMap<>(in).forEach((k, v) -> slots.add(new GraphRecipe.Slot<>(k, v)));
        return new GraphRecipe<>(id, id, slots, new TreeMap<>(out));
    }

    private static void check(List<GraphRecipe<String>> rules, long n, long opening, long fresh) {
        var compiler = new GraphCompiler<>(rules);
        for (int z = 0; z <= 2; z++) {
            var stock = Map.of("D", opening, "E", fresh - (z > 0 ? 1 : 0), "F", 2 * fresh - (z == 2 ? 1 : 0));
            var expected = z == 0 ? Map.of() : z == 1 ? Map.of("E", ONE) : Map.of("E", ONE, "F", ONE);
            var b = budget();
            try (var flow = new BalanceTrial<>(compiler, "T", n, stock, Set.of(), false, true, b, System.nanoTime())) {
                while (!flow.step()) {}
                var plan = flow.result();
                if (plan == null || (z == 0) != plan.status().executable() || !expected.equals(plan.missingExact()))
                    throw new AssertionError("n=" + n + ", stock=" + stock + ", " + rules + ", " + b.diagnostics());
                var initial = PlanVerifier.initialExact(plan.steps(), plan.recipes(), "T", n, plan.seeds());
                var actual = new HashMap<String, BigInteger>();
                initial.forEach((key, v) -> {
                    var gap = v.subtract(valueOf(stock.getOrDefault(key, 0L)));
                    if (gap.signum() > 0) actual.put(key, gap);
                });
                if (!actual.equals(expected) || !initial.equals(plan.initialExact())) throw new AssertionError(actual);
                var paid = new GraphPlan<>("T", n, false, plan.steps(), plan.recipes(), initial, plan.seeds(),
                        Map.of(), PlanningStatus.funded(), 0, 0);
                PlanVerifier.verify(paid);
                PlanVerifier.verifyRuntimeInventory(paid);
            }
            if (b.reservedBytes() != 0) throw new AssertionError("stock allocation retained");
        }
    }

    // Exhaustively schedule every word forwards. Purchase only the exact
    // shortfall before each firing, then put that route's refund back.
    private static int enumerate(int[] take, int[] back, int n, int held, int bought) {
        if (n == 0) return bought;
        int best = Integer.MAX_VALUE;
        for (int j = 0; j < take.length; j++) {
            int add = Math.max(0, take[j] - held);
            int left = held + add - take[j] + back[j];
            best = Math.min(best, enumerate(take, back, n - 1, left, bought + add));
        }
        return best;
    }

    private static void words() {
        var rng = new Random(6501981);
        for (int i = 0; i < 128; i++) {
            int k = 2 + rng.nextInt(4), n = 1 + rng.nextInt(6);
            var take = new int[k];
            var back = new int[k];
            var rules = new ArrayList<GraphRecipe<String>>();
            long d = 1 + rng.nextInt(300);
            rules.add(recipe("fresh", Map.of("E", 1L, "F", 2L), Map.of("D", d)));
            rules.add(recipe("finish", Map.of("A", 1L), Map.of("T", 1L)));
            for (int j = 0; j < k; j++) {
                back[j] = j == 0 && i % 2 == 0 ? 0 : 1 + rng.nextInt(15);
                take[j] = back[j] + 1 + rng.nextInt(9);
                var out = back[j] == 0 ? Map.of("A", 1L) : Map.of("A", 1L, "D", back[j] * d);
                rules.add(recipe("route" + j, Map.of("D", take[j] * d), out));
            }
            Collections.shuffle(rules, rng);
            int minimum = enumerate(take, back, n, 0, 0);
            int opening = rng.nextInt(minimum);
            check(rules, n, opening * d + rng.nextInt((int) d), minimum - opening);
        }

        // Bill for k actions: pay 2 for each of the first k-2, leaving
        // exactly 8 to pay for the two final lots of 4.
        long n = 1_000_000_007;
        check(List.of(
                recipe("high", Map.of("D", 10L), Map.of("A", 1L, "D", 8L)),
                recipe("low", Map.of("D", 4L), Map.of("A", 1L)),
                recipe("finish", Map.of("A", 3L), Map.of("T", 1L)),
                recipe("fresh", Map.of("E", 1L, "F", 2L), Map.of("D", 1L))
        ), n, 3, n * 6 + 1);
    }

    private static BalancedFlow.Material<String> row(String name, int index, int... values) {
        var m = new BalancedFlow.Material<>(name);
        m.index = index;
        for (int i = 0; i < values.length; i++) if (values[i] != 0) m.term(i, valueOf(values[i]));
        return m;
    }

    private static void admission() {
        for (int i = 0; i <= 8; i++) {
            var b = budget();
            var out = row("A", 0, 1, 1, 1);
            var d = row("D", 1, -2, -3, -4);
            d.refunds = Map.of(0, valueOf(8), 1, valueOf(5));
            d.mostRefund = valueOf(8);
            d.drain = -2;
            var x = row("X", 2, -1, -1, -1);
            switch (i) {
                case 1 -> x.projected = true;
                case 2 -> x.perPush = true;
                case 3 -> x = row(null, 2, -1, -1, -1);
                case 4 -> x.terms.remove(2);
                case 5 -> x.terms.put(1, TWO.negate());
                case 6 -> x.refunds = Map.of(2, ONE);
                case 7 -> x.support = Map.of(1, ONE.negate(), 2, ONE.negate());
                case 8 -> out.terms.remove(0);
            }
            try (var curve = new CountReturnCurve<>(List.of(out, d, x), List.of(d), Map.of(), 3, b)) {
                while (!curve.compile(null)) {}
                if (curve.omitted(0) || curve.omitted(1) != (i == 0) || curve.omitted(2) != (i == 0))
                    throw new AssertionError("unsafe coalescing " + i);
            }
            if (b.reservedBytes() != 0) throw new AssertionError("index retained");
        }
    }

    private static void guard() {
        // Minimize x+y with 2x+y >= 6. At (3,0) require a payment
        // of 8 if x stays >= 3. Keeping the escape x=2,y=2 is vital.
        var b = budget();
        try (var t = new CountDualTableau(2, b)) {
            t.begin(valueOf(-6));
            t.term(0, TWO);
            t.term(1, ONE);
            t.end();
            t.minimize(0);
            t.minimize(1);
            while (!t.step()) {}
            if (!t.attained() || !valueOf(3).equals(t.count(0))) throw new AssertionError("opening");
            t.requirePayment(List.of(new CountDualTableau.Debit(0, ONE), new CountDualTableau.Debit(1, ONE)),
                    valueOf(5), 0, valueOf(8));
            while (!t.step()) {}
            if (!t.attained() || !TWO.equals(t.count(0)) || !TWO.equals(t.count(1))) throw new AssertionError("guard");
            t.excludeUnfunded(0);
            while (!t.step()) {}
            if (!t.attained() || !ZERO.equals(t.count(0)) || !valueOf(6).equals(t.count(1)))
                throw new AssertionError("Eliminating x must preserve the y-only route");
        }
        try (var t = new CountDualTableau(1, b)) {
            t.begin(ONE.negate());
            t.term(0, ONE);
            t.end();
            t.minimize(0);
            while (!t.step()) {}
            if (!t.attained() || !ONE.equals(t.count(0))) throw new AssertionError("mandatory action");
            t.excludeUnfunded(0);
            while (!t.step()) {}
            if (t.attained()) throw new AssertionError("Unavailable mandatory action retained");
        }
        if (b.reservedBytes() != 0) throw new AssertionError("cut retained");
    }

    private static void missingOpening() {
        // Both terminal routes return their own starter. Without an
        // outside increase, exchanging the two net columns forever
        // cannot produce a first physical firing.
        var first = recipe("first", Map.of("a", 2L, "d", 1L, "x", 1L), Map.of("T", 1L, "x", 1L));
        var second = recipe("second", Map.of("a", 1L, "b", 2L, "y", 1L), Map.of("T", 1L, "y", 1L));
        for (int mode = 0; mode < 7; mode++) for (boolean reverse : List.of(false, true)) {
            var recipes = new ArrayList<>(List.of(first, second,
                    recipe("feed", Map.of("d", 2L), Map.of("a", 1L)),
                    recipe("return", Map.of("c", 2L, "y", 1L), Map.of("a", 1L, "y", 1L))));
            var stock = new LinkedHashMap<>(Map.of("a", 9L, "c", 3L, "d", 9L));
            Set<String> external = Set.of();
            switch (mode) {
                case 1 -> stock.put("x", 1L);
                case 2 -> { stock.put("y", 1L); stock.put("b", 6L); }
                case 3 -> recipes.add(recipe("open", Map.of("c", 1L), Map.of("x", 1L)));
                case 4 -> recipes.add(recipe("other", Map.of("c", 1L), Map.of("T", 1L)));
                case 5 -> {
                    stock.put("x", 1L);
                    recipes.set(0, recipe("first", Map.of("a", 2L, "d", 1L, "x", 2L),
                            Map.of("T", 1L, "x", 2L)));
                    recipes.add(recipe("grow", Map.of("x", 1L), Map.of("x", 2L)));
                }
                case 6 -> external = Set.of("x");
            }
            if (reverse) Collections.reverse(recipes);
            var b = budget();
            var compiler = new GraphCompiler<>(recipes);
            try (var run = new BalanceTrial<>(compiler, "T", 3, stock, external, true, true, b, System.nanoTime())) {
                while (!run.step()) {}
                var plan = run.result();
                if (mode == 0) {
                    if (plan != null && plan.status().executable()) throw new AssertionError("Starter appeared from its own return");
                    if (plan == null) continue; // A declined proposal says nothing about the full graph.
                } else if (plan == null || !plan.status().executable()) {
                    throw new AssertionError("Lost an independent opening " + mode);
                }
                var replay = plan.status().executable() ? plan : plan.fundedForVerification();
                PlanVerifier.verify(replay);
                PlanVerifier.verifyRuntimeInventory(replay);
                var debt = new HashMap<String, BigInteger>();
                plan.initialExact().forEach((key, amount) -> {
                    var difference = amount.subtract(valueOf(stock.getOrDefault(key, 0L)));
                    if (difference.signum() > 0) debt.put(key, difference);
                });
                external.forEach(debt::remove);
                if (!debt.equals(plan.missingExact())) throw new AssertionError("Incorrect initial inventory " + debt);
            } finally {
                if (b.reservedBytes() != 0) throw new AssertionError("Retained an opening separator");
            }
        }
    }

    public static void main(String[] args) {
        admission();
        guard();
        missingOpening();
        words();
        System.out.println("CountReturnCurveTest PASS");
    }
}
