// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;

/** Independently expand required lots on trees, then replay every unfolded row. */
public final class CountStockFoldingTest {
    private static PlanningBudget budget(long bytes) {
        return new PlanningBudget(0, 1_000_000, 1_000_000, 8192, bytes, () -> false, System::nanoTime, true);
    }

    private static BalancedFlow.Material<String> row(String key, int... coefficients) {
        var r = new BalancedFlow.Material<>(key);
        for (int i = 0; i < coefficients.length; i += 2) r.term(coefficients[i], valueOf(coefficients[i + 1]));
        return r;
    }

    private static void tree(Random rng, int n) {
        var b = budget(16L << 20);
        int amount = rng.nextInt(20) + 1;
        var need = new BigInteger[n];
        need[n - 1] = valueOf(amount);
        var rows = new ArrayList<BalancedFlow.Material<String>>();
        rows.add(row("target", n - 1, 1));
        var raw = row("raw");
        raw.raw = true;
        var bill = ZERO;
        for (int j = n - 1; j >= 0; j--) {
            if (j < n - 1) {
                int to = j + 1 + rng.nextInt(n - 1 - j);
                int output = rng.nextInt(11) + 1;
                int multiplier = rng.nextInt(4) + 1;
                rows.add(row("m" + j, j, output, to, -output * multiplier));
                need[j] = need[to].multiply(valueOf(multiplier));
            }
            var perLot = valueOf(1 + rng.nextInt(7));
            raw.term(j, perLot.negate());
            bill = bill.add(need[j].multiply(perLot));
        }
        rows.add(raw);
        Collections.shuffle(rows.subList(1, rows.size()), rng);
        try (var fold = new CountStockFolding<>(rows, n, Map.of(), b);
             var lp = new CountDualTableau(n + 1, b)) {
            while (!fold.step()) {}
            if (fold.failed() || raw.support.size() != 1 || !raw.support.containsKey(n - 1))
                throw new AssertionError("incomplete tree");
            for (var r : rows) {
                if (r.projected) continue;
                lp.begin(r == rows.get(0) ? valueOf(-amount) : ZERO);
                r.support.forEach(lp::term);
                if (r == raw) lp.purchase(n);
                lp.end();
            }
            while (!lp.step()) {}
            if (!lp.attained() || !bill.equals(lp.count(n))) throw new AssertionError("purchase");
            for (int j = 0; j < n; j++) if (!need[j].equals(fold.count(lp, j)))
                throw new AssertionError("firing " + j);
            for (var r : rows) {
                var total = r == raw ? bill : r == rows.get(0) ? valueOf(-amount) : ZERO;
                for (var arc : r.terms.entrySet())
                    total = total.add(fold.count(lp, arc.getKey()).multiply(arc.getValue()));
                if (total.signum() != 0) throw new AssertionError("replay " + r.key);
            }
        }
        if (b.reservedBytes() != 0) throw new AssertionError("memory");
    }

    private static void protectedRows() {
        var end = row("end", 5, 1);
        var held = row("held", 0, 1, 5, -1);
        var split = row("split", 1, 1, 5, -1, 4, -1);
        var dual = row("dual", 2, 1, 5, -1);
        var coproduct = row("side", 2, 1, 4, -2);
        var fractional = row("left", 3, 3, 5, -5);
        var token = row(null, 4, 1, 5, -1);
        var rows = List.of(end, held, split, dual, coproduct, fractional, token);
        var b = budget(1 << 20);
        try (var fold = new CountStockFolding<>(rows, 6, Map.of("held", 1L), b)) {
            while (!fold.step()) {}
            if (fold.failed() || rows.stream().anyMatch(r -> r.projected || r.support != r.terms))
                throw new AssertionError("lost an independent constraint");
        }
        // The root of a closed chain cannot be eliminated.
        var ring = List.of(row("end", 0, 1), row("a", 1, 2, 2, -2), row("b", 2, 3, 1, -3));
        try (var fold = new CountStockFolding<>(ring, 3, Map.of(), b)) {
            while (!fold.step()) {}
            if (fold.failed() || ring.stream().filter(r -> r.projected).count() != 1)
                throw new AssertionError("closed chain");
        }
        if (b.reservedBytes() != 0) throw new AssertionError("memory");
    }

    private static CapturedCatalog.Entry<String> convert(String name, String from, long cost,
                                                          String to, long yield) {
        var item = new CapturedRecipe.Amount<>(from, cost);
        var input = new CapturedRecipe.Input<>(1, List.of(new CapturedRecipe.Candidate<>(item, null, false)));
        var output = new CapturedRecipe.Amount<>(to, yield);
        return new CapturedCatalog.Entry<>(name, name,
                new CapturedRecipe<>(List.of(input), List.of(output), false, false));
    }

    private static void order(List<CapturedCatalog.Entry<String>> rules, Map<String, Long> stock,
                              int goal, long missing) {
        var b = new PlanningBudget(0, 8_000, 8_000, 8192, 32L << 20, () -> false, System::nanoTime, true);
        try (var work = new CapturedCatalog<>(rules).begin("T", goal, stock, false, true, b)
                .graphMode(GraphMode.FULL).conditionalPreviews(true)) {
            while (!work.step()) {}
            var plan = work.result().plan();
            var bill = missing == 0 ? Map.of() : Map.of("R", valueOf(missing));
            if (plan.feasible() != (missing == 0) || !bill.equals(plan.missingExact()))
                throw new AssertionError(goal + " " + stock + " " + plan.result() + " " + plan.missingExact());
            var funded = missing == 0 ? plan : plan.fundedForVerification();
            PlanVerifier.verify(funded);
            PlanVerifier.verifyRuntimeInventory(funded);
            var initial = PlanVerifier.initialExact(plan.steps(), plan.recipes(), "T", goal, plan.seeds());
            var needed = new HashMap<String, BigInteger>();
            initial.forEach((key, count) -> {
                var gap = count.subtract(valueOf(stock.getOrDefault(key, 0L)));
                if (gap.signum() > 0) needed.put(key, gap);
            });
            if (!needed.equals(bill)) throw new AssertionError(needed);
        }
        if (b.reservedBytes() != 0) throw new AssertionError("retained opening row");
    }

    private static void opening() {
        // A cycle consumes 3 lots of 3 A before 10 A return. Starting
        // with 7 A, exactly two R unlock an arbitrary number of rounds.
        for (long u : new long[]{1, 97, 400_000_000_000_000_000L}) {
            var rules = new ArrayList<>(List.of(convert("finish", "A", 4 * u, "T", 2),
                    convert("guard", "A", 3 * u, "B", 2 * u),
                    convert("grow", "B", 6 * u, "A", 10 * u),
                    convert("feed", "R", u, "A", u)));
            for (int orientation = 0; orientation < 2; orientation++) {
                for (int paid = 0; paid <= 2; paid++)
                    order(rules, Map.of("A", 7 * u, "R", paid * u), 15, (2 - paid) * u);
                // Two direct batches are cheaper than starting the cycle.
                order(rules, Map.of("A", 7 * u), 3, u);
                Collections.reverse(rules);
            }
        }
        // Two distinct thresholds. Six A can pay the first root only.
        // That gain unlocks the second. The second alone cannot bootstrap.
        var routes = List.of(convert("finish", "A", 4, "T", 2), convert("feed", "R", 2, "A", 3),
                convert("in1", "A", 5, "B", 2), convert("out1", "B", 2, "A", 8),
                convert("in2", "A", 7, "C", 1), convert("out2", "C", 1, "A", 8));
        order(routes, Map.of("A", 3L, "R", 1L), 7, 1);
        order(routes, Map.of("A", 3L, "R", 2L), 7, 0);
        var bypass = new ArrayList<>(routes);
        bypass.add(convert("direct", "R", 1, "T", 3));
        order(bypass, Map.of("R", 1L), 3, 0);
        order(bypass, Map.of("R", 1L, "A", 4L), 5, 0);
        // Pre-existing intermediate B allows a start without buying A.
        order(routes, Map.of("B", 2L), 7, 0);
    }

    public static void main(String[] args) {
        opening();
        var rng = new Random(91275011);
        for (int i = 0; i < 256; i++) tree(rng, 2 + rng.nextInt(65));
        tree(rng, 1024);
        protectedRows();
        System.out.println("CountStockFoldingTest PASS");
    }
}
