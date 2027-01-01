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

    // All routes transfer one unit of w per T, but secondary inputs
    // compete across stages. The first stage has fewer choices than the
    // last. It can be allocated first only when there is no surplus.
    private static void transfer() {
        var rules = new ArrayList<>(List.of(
                rule("seven", "A", 7, "wx", 7, 2),
                rule("eleven", "A", 11, "wy", 11, 3),
                rule("four", "T", 4, "Ax", 4, 1),
                rule("six", "T", 6, "Ay", 6, 2),
                rule("ten", "T", 10, "Ax", 10, 3),
                rule("fourteen", "T", 14, "Az", 14, 2)));
        for (int i = 0; i < rules.size(); i++) {
            Collections.rotate(rules, 1);
            // 40 = 7 + 3*11 = 2*14 + 2*6. Excess auxiliaries can be retained.
            var stock = Map.of("w", 39L, "x", 16L, "y", 16L, "z", 4L);
            solve(rules, 40, stock, 1, true);
            solve(rules, 40, Map.of("w", 33L, "A", 7L, "x", 16L, "y", 16L, "z", 4L), 0, false);
            // Odd demand cannot fit the tight face. The wider search
            // must still find 6*7 = 7*6 and leave one unused T.
            solve(rules, 41, Map.of("w", 41L, "x", 16L, "y", 16L, "z", 4L), 1, true);
        }
    }

    // A constructive bound independent of the planner. Every stage must
    // carry 1173 units. Feasible mixes are 309+173+691, 547+3*173+107,
    // and 2*419+269+2*33. Their aggregate x/y/z usage is 26/40/56.
    private static void competingStages() {
        var rules = new ArrayList<>(List.of(
                rule("a1", "A", 198, "wx", 198, 1), rule("a2", "A", 200, "wz", 200, 17),
                rule("a3", "A", 691, "wz", 691, 12), rule("a4", "A", 309, "wz", 309, 3),
                rule("a5", "A", 495, "wy", 495, 16), rule("a6", "A", 444, "wy", 444, 5),
                rule("a7", "A", 173, "wx", 173, 10),
                rule("b1", "B", 107, "Az", 107, 14), rule("b2", "B", 173, "Ay", 173, 4),
                rule("b3", "B", 335, "Ay", 335, 5), rule("b4", "B", 554, "Ay", 554, 17),
                rule("b5", "B", 547, "Az", 547, 1),
                rule("c1", "T", 56, "Bx", 56, 11), rule("c2", "T", 201, "Bx", 201, 12),
                rule("c3", "T", 450, "Bz", 450, 4), rule("c4", "T", 269, "Bx", 269, 16),
                rule("c5", "T", 419, "By", 419, 14), rule("c6", "T", 33, "Bz", 33, 13)));
        for (int i = 0; i < 3; i++) {
            Collections.rotate(rules, 1);
            for (int gap = 0; gap <= 1; gap++)
                solve(rules, 1173, Map.of("w", 1173L - gap, "x", 31L, "y", 47L, "z", 64L), gap, true);
        }
    }

    // Exhaust the useful integer counts on two stages, with and without
    // a direct source bypassing the intermediate. A bypass invalidates
    // stage reordering even though the raw-material bound is still tight
    // on some orders. Keep inventory, column order and worker grant varied.
    private static void transferOracle() {
        var rng = new Random(781601);
        for (int trial = 0; trial < 600; trial++) {
            int n = 1 + rng.nextInt(15), carried = rng.nextInt(4);
            int stock = n - rng.nextInt(n + 1), x = rng.nextInt(8), y = rng.nextInt(8);
            int direct = trial % 2;
            int best = Integer.MAX_VALUE;
            for (int i = 0; i <= n / 3 + 1; i++) for (int j = 0; j <= n / 5 + 1; j++) {
                if (3 * i + 5 * j < n) continue;
                int need = 3 * i + (1 - direct) * 5 * j - carried;
                for (int u = 0; u <= Math.max(0, need + 3) / 4; u++) {
                    // For fixed i,j,u no larger v can improve any deficit.
                    int v = Math.max(0, need - 4 * u + 5) / 6;
                    best = Math.min(best, transferBill(i, j, u, v, direct, stock, x, y));
                }
            }

            int[][] data = {{0, 0, 3, 5}, {4, 6, -3, -5 * (1 - direct)}, {-4, -6, 0, -5 * direct},
                    {-1, 0, -2, 0}, {0, -1, 0, -1}};
            var column = Arrays.asList(0, 1, 2, 3);
            Collections.shuffle(column, rng);
            var rows = new ArrayList<BalancedFlow.Material<Integer>>();
            for (int key = 0; key < data.length; key++) {
                var m = new BalancedFlow.Material<>(key);
                m.index = key;
                m.raw = key >= 2;
                for (int j = 0; j < 4; j++) if (data[key][j] != 0)
                    m.term(column.get(j), BigInteger.valueOf(data[key][j]));
                rows.add(m);
            }
            var budget = new PlanningBudget(0, 200_000, 32L << 20, () -> false, System::nanoTime);
            var held = Map.of(1, (long) carried, 2, (long) stock, 3, (long) x, 4, (long) y);
            try (var search = new CountTerminalBalance<>(rows, held, BigInteger.valueOf(n), 4, true, budget)) {
                CountFrontierChecks.finish(budget, trial % 4 < 2 ? 1 : 31, search::step);
                var point = search.counts();
                check(point != null, trial);
                int u = point[column.get(0)].intValueExact(), v = point[column.get(1)].intValueExact();
                int i = point[column.get(2)].intValueExact(), j = point[column.get(3)].intValueExact();
                check(u >= 0 && v >= 0 && i >= 0 && j >= 0, trial);
                check(4 * u + 6 * v + carried >= 3 * i + (1 - direct) * 5 * j && 3 * i + 5 * j >= n, trial);
                check(transferBill(i, j, u, v, direct, stock, x, y) == best, trial);
                check(search.priceBound().equals(BigInteger.valueOf(best)), trial);
            }
            check(budget.reservedBytes() == 0, trial);
        }
    }

    private static int transferBill(int i, int j, int u, int v, int direct, int stock, int x, int y) {
        return Math.max(0, 4 * u + 6 * v + 5 * j * direct - stock)
                + Math.max(0, u + 2 * i - x) + Math.max(0, v + j - y);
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
        transfer();
        competingStages();
        transferOracle();
        cancellation();
        System.out.println("Joint raw payments and rounded lot projections passed");
    }
}
