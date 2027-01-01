// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.cgse.core.CapturedRecipe.*;

/** Joint terminal purchases, unequal output lots and partly used raw units. */
public final class NextTerminalBalanceTest {
    private static CapturedCatalog.Entry<String> rule(String id, String out, long size, long... demand) {
        return rule(id, out, size, out.equals("T") ? "AB" : "wxyz", demand);
    }

    private static CapturedCatalog.Entry<String> rule(String id, String out, long size, String keys, long... demand) {
        var inputs = new ArrayList<Input<String>>();
        for (int i = 0; i < demand.length; i++) if (demand[i] != 0) {
            var amount = new Amount<>(keys.substring(i, i + 1), demand[i]);
            inputs.add(new Input<>(1, List.of(new Candidate<>(amount, null, false))));
        }
        return new CapturedCatalog.Entry<>(id, id, new CapturedRecipe<>(inputs,
                List.of(new Amount<>(out, size)), false, false));
    }

    private static void check(boolean ok, Object why) {
        if (!ok) throw new AssertionError(why);
    }

    private static long solve(List<CapturedCatalog.Entry<String>> rules, long count, Map<String, Long> stock,
                              long expected, boolean preview) {
        return solve(rules, count, stock, expected, preview, false);
    }

    private static long solve(List<CapturedCatalog.Entry<String>> rules, long count, Map<String, Long> stock,
                              long expected, boolean preview, boolean oneKeyTrade) {
        var b = new PlanningBudget(0, 240_000, 200_000, 8192, 16L << 20, () -> false, System::nanoTime);
        try (var work = new CapturedCatalog<>(rules).begin("T", count, stock, false, true, b)
                .graphMode(GraphMode.FULL).conditionalPreviews(preview)) {
            while (!work.step()) {}
            var plan = work.result().plan();
            check(plan.status().executable() == (expected == 0), b.diagnostics());
            var bill = plan.missingExact();
            check(bill.keySet().stream().allMatch(Set.of("w", "x", "y", "z")::contains), bill);
            check(bill.values().stream().reduce(BigInteger.ZERO, BigInteger::add).equals(BigInteger.valueOf(expected)),
                    List.of(stock, expected, bill, b.diagnostics()));
            var paid = new GraphPlan<>("T", count, false, plan.steps(), plan.recipes(), plan.initialExact(),
                    plan.seeds(), Map.of(), PlanningStatus.funded(), 0, 0);
            paid.initialExact().forEach((key, n) -> check(n.compareTo(BigInteger.valueOf(stock.getOrDefault(key, 0L))
                    .add(bill.getOrDefault(key, BigInteger.ZERO))) <= 0, key));
            PlanVerifier.verifyRuntimeInventory(paid);
            boolean trade = false;
            for (var option : plan.alternatives()) {
                var cost = option.missingExact();
                var total = cost.values().stream().reduce(BigInteger.ZERO, BigInteger::add);
                check(total.compareTo(BigInteger.valueOf(expected)) >= 0, cost);
                check(option.amount() == count && "T".equals(option.target()), option);
                option.initialExact().forEach((k, units) -> check(units.compareTo(
                        BigInteger.valueOf(stock.getOrDefault(k, 0L)).add(cost.getOrDefault(k, BigInteger.ZERO))) <= 0, k));
                PlanVerifier.verifyRuntimeInventory(option.fundedForVerification());
                if (cost.size() == 1 && total.compareTo(BigInteger.valueOf(expected)) > 0) trade = true;
            }
            // A dearer one-key option is a real trade, but must not displace
            // an attained minimum of the joint physical bill in this model.
            if (oneKeyTrade) check(bill.size() == 2 && trade, plan.alternatives());
            return b.searchWork();
        } finally {
            check(b.reservedBytes() == 0, b.reservedBytes());
        }
    }

    private static List<CapturedCatalog.Entry<String>> menu(long[] unit) {
        long w = unit[0], x = unit[1], y = unit[2], z = unit[3];
        return new ArrayList<>(List.of(rule("a", "A", 1, 3 * w, 3 * x, 2 * y, 0),
                rule("b", "A", 1, 6 * w, 2 * x, 0, 0), rule("c", "B", 1, 0, x, 2 * y, 5 * z),
                rule("d", "B", 1, w, x, 3 * y, 3 * z), rule("end", "T", 1, 1, 1)));
    }

    // Each producer costs eight full lots. The stored partial lots of
    // x/y need at least four units apiece. No other purchase can cover
    // the one or two missing lots more cheaply than restoring w/z.
    private static void packs(long[] unit) {
        long n = 900_000_019, a = n / 3, c = n / 5;
        var rules = menu(unit);
        for (int i = 0; i < rules.size(); i++) {
            Collections.rotate(rules, 1);
            for (int gaps = 0; gaps <= 2; gaps++) {
                var stock = Map.of("w", (7 * n - 3 * a - c)*unit[0] - (gaps > 0 ? 1 : 0),
                        "x", (3 * n + a)*unit[1] + unit[1] - 4,
                        "y", (2 * a + 3 * n - c)*unit[2] + unit[2] - 4,
                        "z", (3 * n + 2 * c)*unit[3] - (gaps > 1 ? 2 : 0));
                long spent = solve(rules, n, stock, gaps == 2 ? 3 : gaps, true);
                check(spent < 60_000, spent);
                if (gaps == 0) solve(rules, n, stock, 0, false);
            }
        }
    }

    // w is always consumed in pairs. The other three consumption
    // strides are single lots. One column rescaling can equalize the
    // input values, subject to checking every sibling offer.
    private static void pairedUnits() {
        long n = 73_000_021, a = n / 4, c = n / 6;
        var rules = new ArrayList<>(List.of(rule("a", "A", 1, 4 * 64, 2 * 9, 2 * 12, 0),
                rule("b", "A", 1, 6 * 64, 2 * 9, 0, 0), rule("c", "B", 1, 0, 9, 2 * 12, 5 * 5),
                rule("d", "B", 1, 2 * 64, 0, 3 * 12, 3 * 5), rule("end", "T", 1, 1, 1)));
        for (int i = 0; i < 5; ++i) {
            Collections.rotate(rules, 1);
            var stock = Map.of("w", (8 * n - 2 * a - 2 * c)*64 - 1, "x", (2 * n + c)*9 + 3,
                    "y", (2 * a + 3 * n - c)*12 + 4, "z", (3 * n + 2 * c)*5 - 2);
            solve(rules, n, stock, 3, true, true);
        }
    }

    private static void enumerate() {
        // Exhaust all nondominated counts. For fixed first producers
        // only the least possible counts of their partners are needed.
        var rules = new ArrayList<>(List.of(rule("a", "A", 2, 1, 7, 2),
                rule("b", "A", 3, 9, 3, 0), rule("c", "B", 2, 2, 2, 9),
                rule("d", "B", 4, 4, 9, 2), rule("end", "T", 1, 1, 1)));
        var rng = new Random(4931);
        for (int trial = 0; trial < 120; trial++) {
            Collections.shuffle(rules, rng);
            int n = 12 + rng.nextInt(18);
            int w = n + rng.nextInt(n * 3), x = n + rng.nextInt(n * 4), y = rng.nextInt(n * 5);
            int best = Integer.MAX_VALUE;
            for (int a = 0; a <= (n + 1) / 2; a++) for (int c = 0; c <= (n + 1) / 2; c++) {
                int b = (n - 2 * a + 2) / 3, d = (n - 2 * c + 3) / 4;
                best = Math.min(best, Math.max(0, a + 9 * b + 2 * c + 4 * d - w) +
                        Math.max(0, 7 * a + 3 * b + 2 * c + 9 * d - x) + Math.max(0, 2 * a + 9 * c + 2 * d - y));
            }
            solve(rules, n, Map.of("w", (long) w, "x", (long) x, "y", (long) y), best, true);
        }
    }

    // T and its intermediate share B. T also has a direct
    // raw debit. Discovery order alone puts both keys too early.
    private static void shared() {
        long n = 931_003, a = n / 3, c = n / 5;
        var stock = Map.of("w", (8 * n - 3 * a - c) * 12 - 1, "x", (3 * n + a) * 12 + 8,
                "y", (2 * a + 3 * n - c) * 12 + 7, "z", (3 * n + 2 * c) * 12 - 2, "B", n);
        var rules = menu(new long[]{12, 12, 12, 12});
        rules.remove(rules.size() - 1);
        rules.add(rule("middle", "M", 1, "AB", 1, 1));
        rules.add(rule("final", "T", 1, "wBM", 12, 1, 1));
        for (int i = 0; i < rules.size(); i++) {
            Collections.rotate(rules, 1);
            solve(rules, n, stock, 3, true);
        }
    }

    private static void cancellation() {
        var cancel = new AtomicBoolean();
        var rules = menu(new long[]{12, 11, 23, 7});
        var b = new PlanningBudget(0, 240_000, 200_000, 8192, 16L << 20, cancel::get, System::nanoTime);
        try (var work = new CapturedCatalog<>(rules).begin("T", 500, Map.of("w", 16365L), false, true, b)) {
            while (b.searchWork() < 250 && !work.step()) {}
            cancel.set(true);
            while (!work.step()) {}
            throw new AssertionError("cancelled witness escaped");
        } catch (CancellationException expected) {
            check(b.reservedBytes() == 0, b.reservedBytes());
        }
    }

    private static void singleRaw(BigInteger target, long output, long price) {
        var product = new BalancedFlow.Material<String>("product");
        var raw = new BalancedFlow.Material<String>("raw");
        product.index = 0;
        raw.index = 1;
        raw.raw = true;
        for (int i = 0; i < 2; i++) {
            product.term(i, BigInteger.valueOf(output));
            raw.term(i, BigInteger.valueOf(-price));
        }
        var rates = new CountTerminalPrices(2, 2, null);
        check(rates.price(raw, BigInteger.ZERO) && rates.price(product, target), "unpriced");
        var budget = new PlanningBudget(0, 4096, 1L << 20, () -> false, System::nanoTime);
        var lots = new CountTerminalLots<>(List.of(product, raw), target, 2, rates, rates, budget);
        CountFrontierChecks.finish(budget, 1, lots::step);
        var expected = target.subtract(BigInteger.ONE).divide(BigInteger.valueOf(output)).add(BigInteger.ONE);
        check(!lots.skipped() && lots.counts() != null, "missing finite lot split");
        check(expected.equals(lots.counts()[0].add(lots.counts()[1])), "wrong batch count");
        check(expected.multiply(BigInteger.valueOf(price)).equals(lots.cost()), "wrong raw bill");
    }

    public static void main(String[] args) {
        // The first price window is empty. Squaring the single raw count
        // used to restart the identical window forever.
        singleRaw(BigInteger.valueOf(4), 3, 12);
        // Huge nominal split domain, first allocation is optimal.
        singleRaw(BigInteger.ONE.shiftLeft(80), 1, 1);
        packs(new long[]{144, 1000, 12, 5});
        packs(new long[]{12, 12, 12, 12});
        pairedUnits();
        enumerate();
        shared();
        cancellation();
        System.out.println("Joint raw payments and rounded lot projections passed");
    }
}
