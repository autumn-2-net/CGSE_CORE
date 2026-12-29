// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Original Boolean oracles, including arbitrary (not necessarily optimal) prices. */
public final class CountPackingLpSearchTest {
    public static void main(String[] args) throws Exception {
        var worker = Executors.newSingleThreadExecutor();
        int positives = 0, prunes = 0, implications = 0, reusedDepths = 0;
        try {
            for (int trial = 0; trial < 192; trial++) {
                var random = new Random(20261020L + trial);
                int n = 4 + trial % 8, m = 1 + trial % 5;
                long scale = trial % 7 == 0 ? 1L << 45 : 1;
                long[][] a = new long[m + 1][n]; long[] b = new long[m + 1];
                for (int j = 0; j < n; j++) a[m][j] = -(1 + random.nextInt(30)) * scale;
                for (int r = 0; r < m; r++) {
                    for (int j = 0; j < n; j++) { a[r][j] = (1 + random.nextInt(30)) * scale; b[r] += a[r][j]; }
                    b[r] /= 2;
                }
                long best = 0;
                for (long x = 0; x < 1L << n; x++) if (fits(a, b, x, m)) {
                    long value = 0;
                    for (int j = 0; j < n; j++) if ((x & (1L << j)) != 0) value -= a[m][j];
                    best = Math.max(best, value);
                }
                boolean expected = trial % 3 != 0;
                b[m] = -(best + (expected ? 0 : scale));
                Long direct = solve(a, b, null);
                if (direct != null) {
                    check(expected && fits(a, b, direct, a.length), "Invalid restored Boolean witness");
                    positives++;
                }
                if (trial < 24) check(Objects.equals(direct, solve(a, b, worker)), "Worker handoff changed the LP tree");

                // A price vector only proposes an integer certificate. Check
                // box rejection and every simultaneous fixing against original
                // assignments, without trusting LP optimality or its point.
                var budget = budget(40_000_000, 64L << 20, () -> false);
                try (var model = CountPackingLpProjection.create(a, b, budget)) {
                    check(model != null, "Small exact domain declined");
                    var cost = new double[n + m];
                    for (int box = 0; box < 8; box++) {
                        long fixed = random.nextInt(1 << n), ones = random.nextInt(1 << n) & fixed;
                        for (int r = 0; r < m; r++) {
                            double price = box == 0 ? Double.NaN : box == 1 ? Double.POSITIVE_INFINITY : random.nextInt(9) / 2.0;
                            cost[n + r] = -price * model.scales[r] / model.objectiveScale;
                        }
                        var result = model.tighten(cost, fixed, ones);
                        boolean admitted = result != null;
                        long nextFixed = admitted ? result.fixed() : fixed;
                        long nextOnes = admitted ? result.ones() : ones;
                        check((nextFixed & fixed) == fixed && (nextOnes & fixed) == ones,
                                "Certificate changed an inherited box");
                        check((nextOnes & ~nextFixed) == 0, "Certificate fixed a value outside its box");
                        implications += Long.bitCount(nextFixed & ~fixed);
                        if (!admitted) prunes++;
                        for (long x = 0; x < 1L << n; x++) if ((x & fixed) == ones && fits(a, b, x, a.length))
                            check(admitted && (x & nextFixed) == nextOnes,
                                    "Integer pricing removed an original witness");
                    }
                }
                check(budget.reservedBytes() == 0, "Exact certificate scratch leaked");
            }
            check(positives == 128 && prunes >= 100, "Positive or exact-bound coverage disappeared");
            check(implications >= 20, "Reduced-cost fixing was silently disabled");
            reusedDepths = reuseBuffers();
            boundFlips();
            cycling();
            memory();
            pricedBoundaries();
            interruptedFixing();
            boundaries(worker);
            scope();
            lifecycle();
        } finally { worker.shutdownNow(); }
        System.out.println("Packing LP: 192 exhaustive domains, " + positives + " exact witnesses, " + prunes +
                " checked box prunes, " + implications + " checked fixings, " + reusedDepths +
                " sibling depth visits; scope, budgets and handoffs passed");
    }

    private static Long solve(long[][] a, long[] b, ExecutorService worker) throws Exception {
        var budget = budget(40_000_000, 64L << 20, () -> false);
        Long result;
        try (var search = CountPackingLpSearch.create(a, b, budget)) {
            check(search != null, "Expected admission");
            for (int turn = 0; ; turn++) {
                check(turn < 100000, "Unbounded numerical candidate search");
                if (worker == null ? search.step() : worker.submit(search::step).get()) break;
            }
            result = search.feasible() ? search.assignment() : null;
        }
        check(budget.reservedBytes() == 0, "Candidate search leaked");
        return result;
    }

    private static int reuseBuffers() throws Exception {
        // Every item costs two and the residual capacity is always odd.
        // Rounding the one fractional column up is infeasible, so traversal
        // must visit both children and restore sibling ownership.
        int n = 6;
        long[][] a = new long[2][n]; long[] b = {7, -3};
        Arrays.fill(a[0], 2);
        Arrays.fill(a[1], -1);
        var budget = budget(40_000_000, 64L << 20, () -> false);
        int reused = 0;
        try (var model = CountPackingLpProjection.create(a, b, budget)) {
            for (int path : new int[] {0, 21, 42, 63}) {
                for (int depth = 0; depth < n; depth++) {
                    long bit = 1L << depth;
                    var parent = model.frame(depth);
                    long inherited = parent.fixed, ones = parent.ones;
                    boolean second = (path & bit) != 0;
                    var first = model.child(depth, depth, !second);
                    check(first.fixed == (inherited | bit) && first.ones == (second ? ones : ones | bit),
                            "Bad first child");
                    // No spare workspace for another basis. The sibling must
                    // still be reachable with its own box and basic slacks.
                    long spare = budget.availableBytes();
                    budget.reserve(spare);
                    try {
                        var next = model.child(depth, depth, second);
                        check(next != null, "A retained depth requested a new buffer");
                        check(next.fixed == (inherited | bit) && next.ones == (second ? ones | bit : ones),
                                "Stale sibling in fixed box");
                        check(parent.fixed == inherited && parent.ones == ones, "Sibling mutated ancestor");
                        for (int j = 0; j < n; j++)
                            check(next.point[j] == ((next.ones >>> j) & 1), "Stale nonbasic bound");
                        check(next.point[n] == 3.5 - Long.bitCount(next.ones), "Stale basic slack");
                    } finally { budget.release(spare); }
                    reused++;
                }
            }
        }
        check(budget.reservedBytes() == 0, "Depth buffers leaked");
        var result = solve(a, b, null);
        check(result != null && fits(a, b, result, a.length), "Sibling search lost a point");
        return reused;
    }

    private static void boundFlips() {
        // Upper statuses distinguish all these tableaux with the same basis.
        var budget = budget(40_000_000, 64L << 20, () -> false);
        for (int n : new int[]{64, 65, 129}) {
            long[] ones = new long[n]; Arrays.fill(ones, 1);
            var lp = new CountPackingCore.Relaxation(new long[][]{ones}, new long[]{n}, ones, budget);
            while (!lp.done) check(lp.step(), "Nonbasic bound flip treated as a cycle");
            for (int j = 0; j < n; j++) check(lp.point[j] == 1, "Upper status was truncated");
        }
    }

    private static void cycling() {
        // Beale's degenerate six-pivot orbit at x=0. Least-index pivots
        // resolve the tie, reaching the bounded optimum (1,0,1,0).
        var budget = budget(120_000, 64L << 20, () -> false);
        var table = new CountPackingTableau(4, 3, budget);
        double[][] a = {{0.5, -5.5, -2.5, 9}, {0.5, -1.5, -0.5, 1}, {1, 0, 0, 0}};
        for (int i = 0; i < a.length; i++) {
            System.arraycopy(a[i], 0, table.tableau[i], 0, 4);
            table.tableau[i][4 + i] = 1;
            table.basis[i] = 4 + i;
            table.basic[4 + i] = true;
        }
        table.point[6] = 1;
        System.arraycopy(new double[]{10, -57, -9, -24}, 0, table.cost, 0, 4);
        int status;
        do status = table.primal(); while (status == 0);
        check(status == 1, "Cycling candidate did not recover");
        check(Arrays.equals(Arrays.copyOf(table.point, 4), new double[]{1, 0, 1, 0}),
                "Cycle recovery failed original coordinates");
    }

    private static void memory() {
        long[][] a = new long[2][64]; long[] b = {64, -64};
        Arrays.fill(a[0], 1); Arrays.fill(a[1], -1);
        var small = budget(40_000_000, 16L << 10, () -> false);
        try (var search = CountPackingLpSearch.create(a, b, small)) {
            check(search != null, "Unused future branches blocked an integral root");
            while (!search.step()) {}
            check(search.feasible() && search.assignment() == -1L, "Low-memory root lost a column");
        }
        check(small.reservedBytes() == 0, "Shallow search leaked");

        long[][] branch = {{2, 2, 2}, {-1, -1, -1}};
        long[] target = {3, -1};
        var large = budget(40_000_000, 64L << 20, () -> false);
        long rootBytes;
        try (var search = CountPackingLpSearch.create(branch, target, large)) {
            rootBytes = large.reservedBytes();
            while (!search.step()) {}
            check(search.feasible() && fits(branch, target, search.assignment(), 2), "Complete tree lost a point");
            check(large.reservedBytes() > rootBytes, "Child basis was not charged");
        }
        check(large.reservedBytes() == 0, "Child workspace leaked");
        var shallow = budget(40_000_000, rootBytes, () -> false);
        try (var lp = new CountPackingNeighborhood(branch, target, 0, shallow, CountPackingNeighborhood.Mode.RELAXATION)) {
            check(shallow.reservedBytes() == rootBytes, "Root declined");
            while (!lp.step()) {}
            check(!lp.feasible() && !lp.provedInfeasible(), "Missing child workspace became a conclusion");
        }
        check(shallow.reservedBytes() == 0, "Child memory denial leaked");
    }

    private static void boundaries(ExecutorService worker) throws Exception {
        for (int n : new int[] {1, 31, 32, 63, 64}) {
            long[][] a = new long[2][n]; long[] b = {n, -n};
            Arrays.fill(a[0], 1); Arrays.fill(a[1], -1);
            long expected = n == 64 ? -1L : (1L << n) - 1;
            check(Objects.equals(solve(a, b, worker), expected), "Signed bit mask truncated at " + n);
        }
        var budget = budget(40_000_000, 64L << 20, () -> false);
        for (long value : new long[] {Long.MIN_VALUE, Long.MAX_VALUE, 1L << 60, -(1L << 60)}) {
            check(CountPackingLpSearch.create(new long[][] {{value}, {-1}}, new long[] {0, -1}, budget) == null,
                    "Overflowing exact activity admitted");
        }
        check(CountPackingLpSearch.create(new long[][] {{1}, {-1}}, new long[] {Long.MIN_VALUE, -1}, budget) == null,
                "Overflowing bound admitted");
        check(CountPackingLpSearch.create(new long[2][65], new long[2], budget) == null, "Oversized mask admitted");
        check(CountPackingLpSearch.create(new long[][] {{1}, {1, 2}}, new long[2], budget) == null, "Unequal widths admitted");
        check(CountPackingLpSearch.create(new long[][] {{1}}, new long[] {1}, budget) == null, "Missing demand admitted");
        long[][] many = new long[40][1];
        long[] manyBounds = new long[many.length];
        for (int i = 0; i < many.length; i++)
            many[i][0] = manyBounds[i] = i == 0 ? -1 : i;
        check(Objects.equals(solve(many, manyBounds, worker), 1L), "Capacity rows were confused with bit columns");
        manyBounds[39]--;
        check(solve(many, manyBounds, worker) == null, "Last resource disappeared in a wide tableau");
        long rounded = 1L << 53;
        check(solve(new long[][] {{rounded + 1}, {-rounded}}, new long[] {rounded + 1, -(rounded + 1)}, null) == null,
                "Rounded doubles published an infeasible exact demand");
        check(budget.reservedBytes() == 0, "Admission refusal leaked");
    }

    private static void pricedBoundaries() throws Exception {
        // Strict inequality is essential: a loss equal to the available gap
        // still satisfies the requested target. Both singletons are feasible.
        price(new long[][] {{1, 1}, {-10, -6}}, new long[] {2, -6}, new double[] {0}, 0, 0, false);
        price(new long[][] {{1, 1}, {-10, -6}}, new long[] {2, -11}, new double[] {0}, 3, 3, false);
        price(new long[][] {{1, 5}, {-3, -1}}, new long[] {1, -3}, new double[] {1}, 3, 1, false);
        // The same certificate must survive overflow in multiplication, row
        // accumulation, and the gap. It must never saturate or round the target.
        long scale = 1L << 45;
        price(new long[][] {{scale, scale}, {-10 * scale, -6 * scale}},
                new long[] {2 * scale, -6 * scale}, new double[] {0}, 0, 0, true);
        price(new long[][] {{scale, 5 * scale}, {-3 * scale, -scale}},
                new long[] {scale, -3 * scale}, new double[] {1}, 3, 1, true);
        price(new long[][] {{1, 1}, {-1, -1}}, new long[] {1L << 59, -1},
                new double[] {1e12}, 0, 0, true);
        price(new long[][] {{1, 1}, {1, 1}, {-1, -1}}, new long[] {1L << 46, 1L << 46, -1},
                new double[] {1, 1}, 0, 0, true);
        price(new long[][] {{1, 1}, {-1, -1}}, new long[] {1L << 46, 1L << 46},
                new double[] {1}, 0, 0, true);
        // Overflow may occur in a capacity product even when profit, target
        // and bound products are tiny; wrapping 2^64 to zero loses this fixing.
        price(new long[][] {{1L << 48, 0}, {0, -1}}, new long[] {0, -1},
                new double[] {1}, 3, 2, true);
        // The absolute envelope of Long.MIN_VALUE cannot fit a positive long.
        // Widen it without abs()/negation overflow.
        long half = 1L << 46;
        price(new long[][] {{half, 0}, {half, 0}, {0, -1}}, new long[] {0, 0, -1},
                new double[] {1, 1}, 3, 2, true);
        // Arbitrary numerical prices are merely nonnegative integer proposals.
        for (double value : new double[] {-1, Double.NaN, Double.NEGATIVE_INFINITY, Double.POSITIVE_INFINITY})
            price(new long[][] {{1, 5}, {-3, -1}}, new long[] {1, -3}, new double[] {value}, 1, 1, false);
    }

    private static void price(long[][] a, long[] b, double[] prices, long expectedFixed,
                              long expectedOnes, boolean wide) throws Exception {
        var budget = budget(40_000_000, 64L << 20, () -> false);
        try (var model = CountPackingLpProjection.create(a, b, budget)) {
            check(model != null, "Priced boundary refused");
            int n = a[0].length;
            double[] cost = new double[model.total], scales = model.scales;
            for (int r = 0; r < prices.length; r++) cost[n + r] = -prices[r] * scales[r] / model.objectiveScale;
            var next = model.tighten(cost, 0, 0);
            check(next != null, "Valid priced box was rejected");
            var frame = model.frame(0);
            model.apply(frame, next);
            long fixed = frame.fixed, ones = frame.ones;
            check(fixed == expectedFixed && ones == expectedOnes, "Wrong exact reduced-cost implication");
            check((model.wideBounds > 0) == wide, "Overflow boundary used the wrong arithmetic");
            // Changing a nonbasic bound must preserve the original capacity
            // equations, even when its basic slack becomes temporarily negative.
            var point = frame.point;
            for (int r = 0; r < prices.length; r++) {
                double activity = point[n + r], expected = b[r] / scales[r];
                for (int j = 0; j < n; j++) activity += (a[r][j] / scales[r]) * point[j];
                check(Math.abs(activity - expected) <= 1e-9 * Math.max(1, Math.abs(expected)),
                        "Fixing a column broke its retained capacity equations");
            }
            for (long x = 0; x < 1L << n; x++) if (fits(a, b, x, a.length))
                check((x & fixed) == ones, "Priced boundary removed a feasible assignment");
        }
        check(budget.reservedBytes() == 0, "Priced scratch leaked");
    }

    private static void interruptedFixing() {
        // One positive profit forces every column. Stop while paying for
        // the second slack update and verify the current box stayed cold.
        long[][] rows = {{1, 1, 1}, {-1, -1, -1}};
        var b = budget(100_000, 64L << 20, () -> false);
        try (var model = CountPackingLpProjection.create(rows, new long[]{3, -3}, b)) {
            var frame = model.frame(0);
            var all = model.tighten(frame.cost, 0, 0);
            check(all != null && all.fixed() == 7 && all.ones() == 7, "Expected three exact implications");
            var before = frame.point.clone();
            b.charge(b.remainingWork() - 3);
            try {
                model.apply(frame, all);
                throw new AssertionError("The interrupted batch was applied");
            } catch (PlanningBudget.Exhausted expected) {
                check(frame.fixed == 0 && frame.ones == 0 && Arrays.equals(before, frame.point),
                        "Interrupted fixing partially changed a paid frame");
            }
        }
        check(b.reservedBytes() == 0, "Interrupted exact fixing leaked");
    }

    private static void scope() {
        // The pure packing relaxation chooses both variables. A further
        // mixed row rejects that point but has a valid original witness x=01.
        long[][] a = {{1, 1}, {-1, -1}, {1, -1}}; long[] b = {2, -1, -1};
        var budget = budget(40_000_000, 64L << 20, () -> false);
        try (var lp = new CountPackingNeighborhood(a, b, 0, budget, CountPackingNeighborhood.Mode.RELAXATION);
             var exact = new CountPackingNeighborhood(a, b, 0, budget, false)) {
            while (!lp.step()) {}
            check(!lp.feasible() && !lp.provedInfeasible(), "Incomplete LP proposal became a scoped proof");
            while (!exact.step()) {}
            check(exact.feasible() && exact.assignment() == 2, "Original feasible frontier was disabled");
        }
        check(budget.reservedBytes() == 0, "Scope test leaked");
    }

    private static void lifecycle() {
        long[][] a = {{1, 1}, {-1, -1}}; long[] b = {1, -1};
        var tiny = budget(40_000_000, 1, () -> false);
        try (var lp = new CountPackingNeighborhood(a, b, 0, tiny, CountPackingNeighborhood.Mode.RELAXATION)) {
            check(lp.step() && !lp.feasible() && !lp.provedInfeasible(), "Memory refusal became a proof");
        }
        check(tiny.reservedBytes() == 0, "Refused candidate memory leaked");
        // Fail after reservation, while constructing the root tableau.
        var shortWork = budget(5, 64L << 20, () -> false);
        try {
            CountPackingLpSearch.create(a, b, shortWork);
            throw new AssertionError("Root construction ignored work limit");
        } catch (PlanningBudget.Exhausted expected) {}
        check(shortWork.reservedBytes() == 0, "Interrupted root constructor leaked");
        for (boolean workLimit : new boolean[] {false, true}) {
            var stop = new AtomicBoolean();
            var budget = budget(40_000_000, 64L << 20, stop::get);
            try (var search = CountPackingLpSearch.create(a, b, budget)) {
                if (workLimit) budget.charge(budget.remainingWork()); else stop.set(true);
                try {
                    search.step();
                    throw new AssertionError("LP ignored interruption");
                } catch (PlanningBudget.Exhausted expected) { check(workLimit, "Unexpected work limit"); }
                catch (CancellationException expected) { check(!workLimit, "Unexpected cancellation"); }
                check(!search.feasible(), "Interrupted proposal published");
                search.close(); search.close();
            }
            check(budget.reservedBytes() == 0, "Interrupted search leaked");
        }
    }

    private static boolean fits(long[][] rows, long[] bounds, long mask, int count) {
        for (int r = 0; r < count; r++) {
            var sum = BigInteger.ZERO;
            for (int j = 0; j < rows[r].length; j++) if ((mask & (1L << j)) != 0)
                sum = sum.add(BigInteger.valueOf(rows[r][j]));
            if (sum.compareTo(BigInteger.valueOf(bounds[r])) > 0) return false;
        }
        return true;
    }
    private static PlanningBudget budget(long work, long bytes, java.util.function.BooleanSupplier stop) {
        return new PlanningBudget(0, work, bytes, stop, System::nanoTime);
    }
    private static void check(boolean value, String message) { if (!value) throw new AssertionError(message); }
}
