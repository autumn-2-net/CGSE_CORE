// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** Project actual parent bases, then check original equations and Boolean witnesses. */
public final class CountPackingWarmRootTest {
    private static int checks, positives, scaled, exteriorOnes;

    public static void main(String[] args) throws Exception {
        var worker = Executors.newSingleThreadExecutor();
        try {
            for (int trial = 0; trial < 96; trial++) run(trial, worker);
        } finally { worker.shutdownNow(); }
        check(positives == 96 && scaled > 30 && exteriorOnes > 30, "Projected basis coverage disappeared");
        System.out.println("Packing warm root: " + checks + " equation/scope checks, " + positives + " original witnesses");
    }

    private static void run(int trial, ExecutorService worker) throws Exception {
        var random = new Random(716203L + trial);
        int width = 13 + trial % 5, m = 1 + trial % 4;
        long[][] a = new long[m][width]; long[] b = new long[m], profit = new long[width];
        for (int j = 0; j < width; j++) profit[j] = 1 + random.nextInt(50);
        for (int r = 0; r < m; r++) for (int j = 0; j < width; j++) {
            a[r][j] = 1 + random.nextInt(50); b[r] += a[r][j];
        }
        for (int r = 0; r < m; r++) b[r] /= 2;
        var stop = new AtomicBoolean();
        var budget = new PlanningBudget(0, 40_000_000, 64L << 20, stop::get, System::nanoTime);
        var parent = new CountPackingCore.Relaxation(a, b, profit, budget);
        while (!parent.done) check(parent.step(), "Parent relaxation declined");
        double[] point = parent.point;
        int[] basis = parent.basis;
        var selected = new ArrayList<Integer>();
        for (int column : basis) if (column < width) selected.add(column);
        while (selected.size() < 8) {
            int column = random.nextInt(width);
            if (!selected.contains(column)) selected.add(column);
        }
        Collections.shuffle(selected, random);
        int[] free = selected.stream().mapToInt(x -> x).toArray();
        int n = free.length; boolean[] seed = new boolean[width], included = new boolean[width];
        for (int column : free) included[column] = true;
        for (int j = 0; j < width; j++) { seed[j] = point[j] >= 0.5; if (!included[j] && seed[j]) exteriorOnes++; }
        long[][] rows = new long[m + 1][n]; long[] bounds = new long[m + 1];
        for (int r = 0; r < m; r++) {
            bounds[r] = b[r];
            for (int j = 0; j < width; j++) if (!included[j] && seed[j]) bounds[r] -= a[r][j];
            for (int j = 0; j < n; j++) rows[r][j] = a[r][free[j]];
        }
        for (int j = 0; j < n; j++) rows[m][j] = -profit[free[j]];
        long best = 0;
        for (long mask = 0; mask < 1L << n; mask++) if (fits(rows, bounds, mask, m)) {
            long value = 0;
            for (int j = 0; j < n; j++) if ((mask & (1L << j)) != 0) value -= rows[m][j];
            best = Math.max(best, value);
        }
        bounds[m] = -best;
        var root = root(rows, bounds, budget, parent, free, seed);
        if (trial % 4 == 0) for (int j = 0; j < width; j++) if (!included[j]) {
            // Preserve the parent equations while departing slightly from an
            // exterior bound. The projection must substitute the actual seed.
            double delta = seed[j] ? -0.001 : 0.001;
            point[j] += delta;
            for (int r = 0; r < m; r++) point[basis[r]] -= root.tableau()[r][j] * delta;
            break;
        }
        long parentHash = hash(parent);
        var projection = CountPackingLpProjection.create(rows, bounds, budget);
        check(projection != null, "Projected face declined");
        long importTicks;
        try (var search = new CountPackingLpSearch(projection)) {
            long cold = hash(projection.frame(0));
            long work = budget.searchTicks(), service = budget.serviceTicks();
            // Equal values do not authorize another request/projection's basis.
            check(!search.warm(new CountPackingLpProjection.Root(rows.clone(), bounds, budget,
                    root.tableau(), root.point(), root.cost(), root.basis(), root.scales(),
                    root.objectiveScale(), free, seed)), "Accepted another row scope");
            check(!search.warm(new CountPackingLpProjection.Root(rows, bounds.clone(), budget,
                    root.tableau(), root.point(), root.cost(), root.basis(), root.scales(),
                    root.objectiveScale(), free, seed)), "Accepted another exterior scope");
            if (m > 1) {
                int last = basis[m - 1];
                basis[m - 1] = basis[0];
                check(!search.warm(root), "Admitted a duplicate basic column");
                basis[m - 1] = last;
                check(budget.searchTicks() == work && budget.serviceTicks() > service, "Late duplicate spent order work");
            }
            if (trial == 0) {
                check(!search.warm(new CountPackingLpProjection.Root(rows, bounds,
                        new PlanningBudget(0, 40_000_000, 64L << 20, () -> false, System::nanoTime),
                        root.tableau(), root.point(), root.cost(), root.basis(), root.scales(),
                        root.objectiveScale(), free, seed)), "Borrowed another request");
                int[] duplicate = free.clone(); duplicate[1] = duplicate[0];
                check(!search.warm(root(rows, bounds, budget, parent, duplicate, seed)), "Admitted duplicate columns");
                int saved = basis[0]; basis[0] = width + m;
                check(!search.warm(root), "Admitted an invalid basis");
                basis[0] = saved;
                for (int column : basis) if (column < width) {
                    int[] missing = free.clone();
                    int replacement = 0; while (included[replacement]) replacement++;
                    for (int j = 0; j < missing.length; j++) if (missing[j] == column) missing[j] = replacement;
                    check(!search.warm(root(rows, bounds, budget, parent, missing, seed)), "Dropped a basic column without factorization");
                    break;
                }
                check(budget.searchTicks() == work && budget.serviceTicks() > service && budget.cacheAccessWork() > 0,
                        "Incompatible packing basis spent order work");
                // Rejection after scratch mutation must leave the cold root intact.
                double[] costs = root.cost(); double value = costs[free[n - 1]];
                costs[free[n - 1]] = Double.NaN;
                check(!search.warm(root), "Admitted non-finite copied data");
                costs[free[n - 1]] = value;
                check(hash(projection.frame(0)) == cold, "Refusal partially replaced the cold root");
                long held = (64L << 20) - budget.reservedBytes();
                budget.reserve(held);
                work = budget.searchTicks();
                check(!search.warm(root), "Ignored optional projection memory limit");
                check(work == budget.searchTicks(), "Memory refusal spent order work");
                budget.release(held);
                stop.set(true);
                try { search.warm(root); throw new AssertionError("Warm root swallowed cancellation"); }
                catch (CancellationException expected) {}
                stop.set(false);
                check(hash(projection.frame(0)) == cold, "Cancellation replaced the root");
            }
            work = budget.searchTicks();
            check(worker.submit(() -> search.warm(root)).get(), "Eligible parent basis was not retained");
            importTicks = budget.searchTicks() - work;
            check(importTicks > 0, "Numerical projection was counted as a cache transfer");
            check(!search.warm(root), "Repeated handoff overwrote a live frontier");
            equations(projection, rows, bounds, root.scales());
            while (!worker.submit(search::step).get()) {}
            check(search.feasible() && fits(rows, bounds, search.assignment(), rows.length), "Warm search lost a small original witness");
            positives++;
            long mask = search.assignment();
            for (int r = 0; r < m; r++) {
                long used = 0;
                for (int j = 0; j < width; j++) if (!included[j] && seed[j]) used += a[r][j];
                for (int j = 0; j < n; j++) if ((mask & (1L << j)) != 0) used += a[r][free[j]];
                check(used <= b[r], "Restored mask violates an original capacity");
            }
        }
        // A partially pivoted root is live even though the relaxation
        // has not yet produced a branching point.
        try (var cold = CountPackingLpSearch.create(rows, bounds, budget)) {
            boolean finished = cold.step();
            check(!cold.warm(root), "A late import discarded a paid primal step");
            while (!finished) finished = cold.step();
            check(cold.feasible() && fits(rows, bounds, cold.assignment(), rows.length),
                    "Original cold path lost its witness after a late import");
        }
        check(hash(parent) == parentHash, "Warm projection mutated its parent");
        check(budget.reservedBytes() == 0, "Projected root leaked");
        if (trial == 0) {
            interrupted(root, importTicks);
            capacityOrder(root);
        }
    }

    private static void capacityOrder(CountPackingLpProjection.Root source) throws Exception {
        // Dropping an empty projected capacity and adding a positive aggregate
        // can leave the same row count with a different numerical relaxation.
        // Shape and request identity alone do not establish the row mapping.
        int n = source.free().length;
        long[][] rows = {new long[n], source.rows()[1].clone(), source.rows()[0].clone()};
        rows[2][0] += 100;
        long[] bounds = {0, source.bounds()[1], source.bounds()[0]};
        var budget = new PlanningBudget(0, 40_000_000, 64L << 20, () -> false, System::nanoTime);
        var proposal = new CountPackingLpProjection.Root(rows, bounds, budget,
                source.tableau(), source.point(), source.cost(), source.basis(), source.scales(),
                source.objectiveScale(), source.free(), source.seed());
        var projection = CountPackingLpProjection.create(rows, bounds, budget);
        check(projection != null, "Capacity-order fixture declined");
        try (var search = new CountPackingLpSearch(projection)) {
            long cold = hash(projection.frame(0));
            long work = budget.searchTicks(), service = budget.serviceTicks();
            check(!search.warm(proposal), "Same row count admitted a different capacity mapping");
            check(budget.searchTicks() == work && budget.serviceTicks() > service && budget.cacheAccessWork() > 0,
                    "Changed capacities displaced the cold solve");
            check(hash(projection.frame(0)) == cold, "Row mismatch changed cold root");
        }
        check(budget.reservedBytes() == 0, "Row mismatch leaked");
    }

    private static void interrupted(CountPackingLpProjection.Root source, long importTicks) throws Exception {
        long required = (importTicks + PlanningBudget.WORK_SCALE - 1) / PlanningBudget.WORK_SCALE;
        for (long available : new long[] {required, required - 1, -1}) {
            boolean cancel = available < 0;
            var calls = new AtomicInteger(Integer.MIN_VALUE);
            var budget = new PlanningBudget(0, 40_000_000, 64L << 20, () -> calls.incrementAndGet() > 25, System::nanoTime);
            var proposal = new CountPackingLpProjection.Root(source.rows(), source.bounds(), budget,
                    source.tableau(), source.point(), source.cost(), source.basis(), source.scales(),
                    source.objectiveScale(), source.free(), source.seed());
            var projection = CountPackingLpProjection.create(source.rows(), source.bounds(), budget);
            try (var search = new CountPackingLpSearch(projection)) {
                long cold = hash(projection.frame(0));
                if (cancel) calls.set(0); else budget.charge(budget.remainingWork() - available);
                if (available == required) {
                    check(search.warm(proposal), "Exact import budget lost a valid basis");
                } else {
                    try {
                        search.warm(proposal);
                        throw new AssertionError("Projection ignored interruption");
                    } catch (CancellationException expected) { check(cancel, "Wrong cancellation"); }
                    catch (PlanningBudget.Exhausted expected) { check(!cancel, "Wrong work limit"); }
                    check(hash(projection.frame(0)) == cold, "Interrupted copy published a partial root");
                    check(!search.feasible(), "Interrupted copy published a witness");
                }
            }
            check(budget.reservedBytes() == 0, "Interrupted warm root leaked");
        }
    }

    private static void equations(CountPackingLpProjection projection, long[][] rows, long[] bounds,
                                  double[] sourceScales) {
        var frame = projection.frame(0);
        int n = rows[0].length, m = rows.length - 1;
        var scales = projection.scales;
        var point = frame.point;
        var table = frame.tableau;
        var basis = frame.basis; var cost = frame.cost;
        double objective = projection.objectiveScale;
        for (int r = 0; r < m; r++) {
            if (scales[r] != sourceScales[r]) scaled++;
            double value = point[n + r];
            for (int j = 0; j < n; j++) value += rows[r][j] * point[j] / scales[r];
            close(value, bounds[r] / scales[r], "Wrong projected exterior/slack scale");
            for (int j = 0; j < n + m; j++) {
                value = 0;
                for (int k = 0; k < m; k++)
                    value += coefficient(rows, scales, r, basis[k]) * table[k][j];
                close(value, coefficient(rows, scales, r, j), "Projected basis lost original equations");
            }
        }
        for (int j = 0; j < n + m; j++) {
            double expected = j < n ? -rows[m][j] / objective : 0;
            for (int k = 0; k < m; k++) if (basis[k] < n)
                expected -= (-rows[m][basis[k]] / objective) * table[k][j];
            close(cost[j], expected, "Projected reduced cost lost objective scale");
        }
    }
    private static double coefficient(long[][] rows, double[] scales, int r, int j) {
        int n = rows[0].length;
        return j < n ? rows[r][j] / scales[r] : j == n + r ? 1 : 0;
    }
    private static CountPackingLpProjection.Root root(long[][] rows, long[] bounds, PlanningBudget budget,
                                                  CountPackingCore.Relaxation parent, int[] free, boolean[] seed) {
        return new CountPackingLpProjection.Root(rows, bounds, budget, parent.tableau, parent.point,
                parent.cost, parent.basis, parent.scales, parent.objectiveScale, free, seed);
    }
    private static boolean fits(long[][] rows, long[] bounds, long mask, int count) {
        for (int r = 0; r < count; r++) {
            BigInteger sum = BigInteger.ZERO;
            for (int j = 0; j < rows[r].length; j++) if ((mask & (1L << j)) != 0) sum = sum.add(BigInteger.valueOf(rows[r][j]));
            if (sum.compareTo(BigInteger.valueOf(bounds[r])) > 0) return false;
        }
        return true;
    }
    private static long hash(CountPackingTableau value) {
        return Arrays.deepHashCode(value.tableau) * 31L +
                Arrays.hashCode(value.point) * 17L +
                Arrays.hashCode(value.cost) * 7L + Arrays.hashCode(value.basis) + 37L * Arrays.hashCode(value.basic);
    }
    private static void close(double actual, double expected, String message) {
        check(Math.abs(actual - expected) <= 1e-7 * Math.max(1, Math.abs(expected)), message);
    }
    private static void check(boolean value, String message) { checks++; if (!value) throw new AssertionError(message); }
}
