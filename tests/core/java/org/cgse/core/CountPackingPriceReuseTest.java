// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/** Independent box certificates; sharing products must never share implications. */
public final class CountPackingPriceReuseTest {
    private static int checks;

    public static void main(String[] args) throws Exception {
        retention();
        for (int trial = 0; trial < 72; trial++) certificates(trial);
        for (boolean wide : new boolean[] {false, true}) {
            for (boolean cancel : new boolean[] {false, true}) interrupted(wide, cancel);
        }
        System.out.println("Packing price reuse: " + checks + " exact box/lifecycle checks");
    }

    private static void retention() {
        long[][] rows = {{2, 1}, {-1, -1}};
        long[] bounds = {2, -1};
        for (boolean save : new boolean[] {false, true}) {
            var b = new PlanningBudget(0, 512, 512, save ? 64 : 0, 1L << 20, () -> false, System::nanoTime);
            try (var model = CountPackingLpProjection.create(rows, bounds, b)) {
                check(model != null, "Small price model declined");
                var cost = prices(model, new long[] {65536});
                var first = model.tighten(cost, 0, 0);
                long paid = b.threadTicks(), preparation = b.cachePreparationWork(), service = b.serviceTicks();
                var repeated = model.tighten(cost, 0, 0);
                check(first != null && first.equals(repeated), "Wrong retained product");
                check(model.priceReuses == (save ? 1 : 0) && model.priceBuilds == (save ? 1 : 2),
                        "Price products ignored preparation allowance");
                check(b.threadTicks() > paid && b.cacheAccessWork() > 0 &&
                        b.serviceTicks() - service > b.threadTicks() - paid &&
                        (preparation > 0) == save && b.cachePreparationWork() == preparation,
                        "Price reuse mixed matching, preparation and box deductions");
            }
            check(b.reservedBytes() == 0, "Price retention leaked");
        }
    }

    private static void certificates(int trial) throws Exception {
        var random = new Random(912387L + trial);
        int n = 5 + trial % 5, m = 2 + trial % 3;
        long scale = trial % 3 == 0 ? 1L << 45 : 1;
        long[][] rows = new long[m + 1][n]; long[] bounds = new long[m + 1];
        for (int j = 0; j < n; j++) { rows[m][j] = -(1 + random.nextInt(16)) * scale; bounds[m] += rows[m][j] / 2; }
        for (int r = 0; r < m; r++) for (int j = 0; j < n; j++) {
            rows[r][j] = (1 + random.nextInt(16)) * scale; bounds[r] += rows[r][j] / 2;
        }
        var budget = budget(() -> false);
        var worker = Executors.newSingleThreadExecutor();
        try (var model = CountPackingLpProjection.create(rows, bounds, budget)) {
            check(model != null, "Certificate fixture declined");
            long[] weights = new long[m];
            for (int round = 0; round < 4; round++) {
                // The last price changes while every preceding coordinate
                // stays equal. Returning to an earlier vector must also rebuild.
                weights[m - 1] = round == 3 ? 0 : round * 65536L;
                double[] cost = prices(model, weights);
                long builds = model.priceBuilds, reused = model.priceReuses;
                for (int box = 0; box < 32; box++) {
                    long fixed = random.nextInt(1 << n), ones = random.nextInt(1 << n) & fixed;
                    var result = box % 7 == 0 ?
                            worker.submit(() -> model.tighten(cost, fixed, ones)).get() :
                            model.tighten(cost, fixed, ones);
                    boolean actual = result != null;
                    long nextFixed = actual ? result.fixed() : fixed;
                    long nextOnes = actual ? result.ones() : ones;
                    var rhs = BigInteger.ZERO;
                    for (int r = 0; r < m; r++)
                        rhs = rhs.add(BigInteger.valueOf(weights[r]).multiply(BigInteger.valueOf(bounds[r])));
                    var reduced = new BigInteger[n];
                    for (int j = 0; j < n; j++) {
                        reduced[j] = BigInteger.valueOf(-rows[m][j]).multiply(BigInteger.valueOf(65536));
                        for (int r = 0; r < m; r++)
                            reduced[j] = reduced[j].subtract(BigInteger.valueOf(weights[r]).multiply(BigInteger.valueOf(rows[r][j])));
                    }
                    // Exhaust the current Boolean box to derive its certificate
                    // maximum independently of the cached positive-part formula.
                    BigInteger maximum = null;
                    for (long mask = 0; mask < 1L << n; mask++) if ((mask & fixed) == ones) {
                        var value = rhs;
                        for (int j = 0; j < n; j++) if ((mask & (1L << j)) != 0) value = value.add(reduced[j]);
                        if (maximum == null || value.compareTo(maximum) > 0) maximum = value;
                    }
                    var gap = maximum.add(BigInteger.valueOf(bounds[m]).multiply(BigInteger.valueOf(65536)));
                    check(actual == (gap.signum() >= 0), "Reused another box's bound");
                    long expectedFixed = fixed, expectedOnes = ones;
                    if (actual) for (int j = 0; j < n; j++) if ((fixed & (1L << j)) == 0) {
                        if (reduced[j].compareTo(gap) > 0) { expectedFixed |= 1L << j; expectedOnes |= 1L << j; }
                        else if (reduced[j].compareTo(gap.negate()) < 0) expectedFixed |= 1L << j;
                    }
                    check(nextFixed == expectedFixed && nextOnes == expectedOnes, "Reused stale fixed literals");
                    check(model.priceBuilds == builds + 1, "Incomplete key or repeated certificate construction");
                    check(model.priceReuses == reused + box, "Identical prices were not reused");
                    for (long mask = 0; mask < 1L << n; mask++) if ((mask & fixed) == ones && fits(rows, bounds, mask))
                        check(actual && (mask & nextFixed) == nextOnes, "Certificate removed a feasible original assignment");
                }
            }
            check((model.wideBounds > 0) == (scale > 1), "Wrong cached arithmetic width");
            // Non-finite proposed prices normalize to zero, including after a
            // fully built nonzero certificate. No former weight may survive.
            var zeros = new double[n + m];
            var baseline = model.tighten(zeros, 0, 0);
            for (double value : new double[] {Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY}) {
                weights[m - 1] = 65536;
                double[] cost = prices(model, weights);
                model.tighten(cost, 0, 0);
                cost[n + m - 1] = value;
                var filtered = model.tighten(cost, 0, 0);
                long paid = model.priceBuilds;
                check(Objects.equals(filtered, baseline) && Objects.equals(model.tighten(zeros, 0, 0), baseline)
                        && model.priceBuilds == paid, "Nonfinite hint retained nonzero products");
            }
        } finally { worker.shutdownNow(); }
        check(budget.reservedBytes() == 0, "Certificate cache leaked");
    }

    private static void interrupted(boolean wide, boolean cancel) throws Exception {
        int n = 32, m = 4; long scale = wide ? 1L << 45 : 1;
        long[][] rows = new long[m + 1][n]; long[] bounds = new long[m + 1];
        for (int r = 0; r <= m; r++) { Arrays.fill(rows[r], r == m ? -scale : scale); bounds[r] = (r == m ? -1 : 1) * n * scale / 2; }
        var calls = new AtomicInteger(Integer.MIN_VALUE);
        var budget = budget(() -> calls.incrementAndGet() > 8);
        try (var model = CountPackingLpProjection.create(rows, bounds, budget)) {
            long[] weights = {0, 0, 0, 0};
            var root = model.frame(0);
            var cold = root.point.clone();
            var first = model.tighten(prices(model, weights), 0, 0);
            check(first != null && model.priceBuilds == 1, "Missing first certificate");
            weights[m - 1] = 65536;
            var cost = prices(model, weights);
            if (cancel) calls.set(0);
            else budget.charge(budget.remainingWork() - 8);
            try {
                model.tighten(cost, 0, 0);
                throw new AssertionError("Certificate rebuild ignored interruption");
            } catch (CancellationException error) { check(cancel, "Unexpected cancellation"); }
            catch (PlanningBudget.Exhausted error) { check(!cancel, "Unexpected budget failure"); }
            check(model.priceBuilds == 1 && model.priceReuses == 0, "Published incomplete certificate");
            check(root.fixed == 0 && Arrays.equals(cold, root.point), "Interrupted price mutated the basis");
            if (cancel) {
                calls.set(Integer.MIN_VALUE);
                var second = model.tighten(cost, 0, 0);
                check(second != null && model.priceBuilds == 2 && model.priceReuses == 0,
                        "Resumed with an incomplete price product");
            }
        }
        check(budget.reservedBytes() == 0, "Interrupted certificate leaked");
    }

    private static double[] prices(CountPackingLpProjection model, long[] weights) {
        double[] cost = new double[model.total];
        for (int r = 0; r < weights.length; r++)
            cost[model.n + r] = -(weights[r] / 65536.0) * model.scales[r] / model.objectiveScale;
        return cost;
    }
    private static boolean fits(long[][] rows, long[] bounds, long mask) {
        for (int r = 0; r < rows.length; r++) {
            var sum = BigInteger.ZERO;
            for (int j = 0; j < rows[r].length; j++) if ((mask & (1L << j)) != 0) sum = sum.add(BigInteger.valueOf(rows[r][j]));
            if (sum.compareTo(BigInteger.valueOf(bounds[r])) > 0) return false;
        }
        return true;
    }
    private static PlanningBudget budget(java.util.function.BooleanSupplier cancelled) {
        return new PlanningBudget(0, 40_000_000, 64L << 20, cancelled, System::nanoTime);
    }
    private static void check(boolean value, String message) { checks++; if (!value) throw new AssertionError(message); }
}
