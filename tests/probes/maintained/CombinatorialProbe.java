// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
// Maintained from CombinatorialProbe-8239805b886c. The untouched source is in probes/java.

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import org.cgse.core.ExactLinearProgram.Constraint;

import static java.math.BigInteger.*;

/** Exhaustive model checks for two optional search frontiers and their resource boundaries. */
public final class CombinatorialProbe {
    private static int models;
    private static final int[] sat = new int[2], unsat = new int[2];

    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message + " model=" + models);
    }

    private static BigInteger[] fill(int n, int value) {
        var a = new BigInteger[n];
        Arrays.fill(a, valueOf(value));
        return a;
    }

    private record Model(List<Constraint> rows, BigInteger[] lo, BigInteger[] hi) {
        Model(List<Constraint> rows, int n) {
            this(rows, fill(n, 0), fill(n, 1));
        }

        boolean valid(BigInteger[] x) {
            if (x.length != lo.length) return false;
            for (int j = 0; j < x.length; j++)
                if (x[j].compareTo(lo[j]) < 0 || x[j].compareTo(hi[j]) > 0) return false;
            for (var row : rows) {
                var total = ZERO;
                for (var e : row.terms().entrySet()) total = total.add(e.getValue().multiply(x[e.getKey()]));
                if (total.compareTo(row.upper()) > 0) return false;
            }
            return true;
        }

        boolean enumerate() {
            check(lo.length < 31, "mask overflow");
            var x = lo.clone();
            for (int mask = 0; mask < (1 << x.length); mask++) {
                for (int i = 0; i < x.length; i++) x[i] = (mask & (1 << i)) == 0 ? lo[i] : hi[i];
                if (valid(x)) return true;
            }
            return false;
        }
    }

    private record Result(BigInteger[] point, boolean impossible) {}

    private static Result solve(boolean bins, Model model, PlanningBudget budget, AtomicBoolean cancel, int stop) {
        if (bins) {
            try (var s = new CountBinPackingSearch(model.rows, model.lo, model.hi, budget)) {
                run(s::step, cancel, stop);
                return new Result(s.counts(), s.infeasible());
            }
        }
        try (var s = new CountCardinalitySearch(model.rows, model.lo, model.hi, budget)) {
            run(s::step, cancel, stop);
            return new Result(s.counts(), s.infeasible());
        }
    }

    private static void run(BooleanSupplier step, AtomicBoolean cancel, int stop) {
        if (cancel != null) {
            for (int k = 0; k < stop; k++) if (step.getAsBoolean()) return;
            cancel.set(true);
        }
        while (!step.getAsBoolean()) {}
    }

    private static void verify(Model model, boolean feasible, Result result) {
        if (result.point != null) {
            check(feasible && !result.impossible, "false SAT");
            check(model.valid(result.point), "invalid witness");
        }
        if (result.impossible) check(!feasible, "false UNSAT");
    }

    private static void test(boolean bins, Model model, boolean feasible) {
        var b = new PlanningBudget(0, 20_000_000, 128L << 20, () -> false, () -> 0L);
        var result = solve(bins, model, b, null, 0);
        verify(model, feasible, result);
        check(b.reservedBytes() == 0, "search leak");
        int arm = bins ? 1 : 0;
        if (result.point != null) sat[arm]++;
        if (result.impossible) unsat[arm]++;
        models++;
    }

    private static List<Constraint> binRows(int[] w, int[] p, int[] capacities, int goal) {
        var rows = new ArrayList<Constraint>();
        int bins = capacities.length;
        for (int i = 0; i < w.length; i++) {
            var row = new TreeMap<Integer, BigInteger>();
            for (int j = 0; j < bins; j++) row.put(i * bins + j, ONE);
            rows.add(new Constraint(row, ONE));
        }
        for (int j = 0; j < bins; j++) {
            var row = new TreeMap<Integer, BigInteger>();
            for (int i = 0; i < w.length; i++) row.put(i * bins + j, valueOf(w[i]));
            rows.add(new Constraint(row, valueOf(capacities[j])));
        }
        var profit = new TreeMap<Integer, BigInteger>();
        for (int i = 0; i < w.length; i++)
            for (int j = 0; j < bins; j++) profit.put(i * bins + j, valueOf(-p[i]));
        rows.add(new Constraint(profit, valueOf(-goal)));
        return rows;
    }

    private static boolean pack(int[] w, int[] p, int[] cap, int goal, int i, int profit) {
        if (i == w.length) return profit >= goal;
        if (pack(w, p, cap, goal, i + 1, profit)) return true;
        for (int j = 0; j < cap.length; j++) if (cap[j] >= w[i]) {
            cap[j] -= w[i];
            boolean yes = pack(w, p, cap, goal, i + 1, profit + p[i]);
            cap[j] += w[i];
            if (yes) return true;
        }
        return false;
    }

    private static List<Constraint> shuffle(List<Constraint> rows, int n, Random random, boolean scale) {
        var ids = new ArrayList<Integer>();
        for (int i = 0; i < n; i++) ids.add(i);
        Collections.shuffle(ids, random);
        var out = new ArrayList<Constraint>();
        var factor = scale ? TEN.pow(35) : ONE;
        for (var row : rows) {
            var terms = new TreeMap<Integer, BigInteger>();
            for (var e : row.terms().entrySet()) terms.put(ids.get(e.getKey()), e.getValue().multiply(factor));
            out.add(new Constraint(terms, row.upper().multiply(factor)));
        }
        Collections.shuffle(out, random);
        return out;
    }

    private static void cardinalities(Random random) {
        for (int c = 0; c < 1200; c++) {
            int n = 2 + random.nextInt(10);
            var model = new Model(new ArrayList<>(), n);
            for (int r = 0; r < 2 + random.nextInt(24); r++) {
                var terms = new TreeMap<Integer, BigInteger>();
                for (int i = 0; i < n; i++)
                    if (random.nextInt(3) == 0) terms.put(i, valueOf(random.nextBoolean() ? 1 : -1));
                model.rows.add(new Constraint(terms, valueOf(random.nextInt(n + 3) - 2)));
            }
            if (c % 3 == 0) {
                var target = new TreeMap<Integer, BigInteger>();
                for (int i = 0; i < n; i++) target.put(i, ONE.negate());
                model.rows.add(new Constraint(target, valueOf(-random.nextInt(n + 1))));
            }
            if (c % 7 == 0) {
                var weighted = new TreeMap<Integer, BigInteger>();
                for (int i = 0; i < n; i++) weighted.put(i, valueOf(random.nextInt(11) - 5));
                model.rows.add(new Constraint(weighted, valueOf(random.nextInt(15) - 5)));
            }
            if (c % 5 == 0) for (int i = 0; i < n; i++) {
                int x = random.nextInt(7) - 3;
                model.lo[i] = valueOf(x);
                model.hi[i] = valueOf(x + random.nextInt(2));
            }
            test(false, model, model.enumerate());
        }
    }

    private static void packing(Random random) {
        for (int c = 0; c < 1000; c++) {
            int n = 2 + random.nextInt(6), bins = 2 + random.nextInt(3);
            int[] w = new int[n], p = new int[n], cap = new int[bins];
            int total = 0;
            for (int i = 0; i < n; i++) {
                w[i] = 1 + random.nextInt(10);
                p[i] = 1 + random.nextInt(15);
                total += p[i];
            }
            for (int i = 0; i < bins; i++) cap[i] = 1 + random.nextInt(25);
            int goal = 1 + random.nextInt(total + 3);
            boolean feasible = pack(w, p, cap, goal, 0, 0);
            var rows = shuffle(binRows(w, p, cap, goal), n * bins, random, c % 3 == 0);
            test(true, new Model(rows, n * bins), feasible);
        }
    }

    private static void mixed(Random random) {
        for (int c = 0; c < 400; c++) {
            int n = 2 + random.nextInt(3), bins = 2 + random.nextInt(2);
            int[] w = new int[n], p = new int[n], cap = new int[bins];
            for (int i = 0; i < n; i++) {
                w[i] = 1 + random.nextInt(5);
                p[i] = 1 + random.nextInt(7);
            }
            for (int i = 0; i < bins; i++) cap[i] = 2 + random.nextInt(10);
            var rows = binRows(w, p, cap, 1 + random.nextInt(25));
            var extra = new TreeMap<Integer, BigInteger>();
            for (int i = 0; i < n * bins; i++) extra.put(i, valueOf(random.nextInt(11) - 5));
            rows.add(new Constraint(extra, valueOf(random.nextInt(20) - 5)));
            if (c % 4 == 0) rows.remove(random.nextInt(n));
            var model = new Model(rows, n * bins);
            if (c % 7 == 0) model.hi[random.nextInt(n * bins)] = ZERO;
            boolean feasible = model.enumerate();
            test(true, model, feasible);
            test(false, model, feasible);
        }
        for (int n : new int[]{62, 63, 64}) {
            var goal = new TreeMap<Integer, BigInteger>();
            for (int i = 0; i < n; i++) goal.put(i, TEN.pow(70).negate());
            var model = new Model(List.of(new Constraint(goal, TEN.pow(70).multiply(valueOf(-n)))), n);
            check(model.valid(model.hi), "missing wide witness");
            test(false, model, true);
        }
    }

    private static void limits(boolean bins) {
        int[] w = {8, 5, 7, 6, 6, 8, 7, 7}, p = {2, 6, 5, 10, 7, 6, 3, 8}, cap = {16, 16, 16};
        var model = new Model(binRows(w, p, cap, 49), w.length * cap.length);
        boolean feasible = pack(w, p, cap, 49, 0, 0);
        int cancelled = 0, rejected = 0;
        for (int stop : new int[]{0, 1, 5, 20, 200})
            for (long bytes : new long[]{1024, 16384, 131072, 1L << 20, 32L << 20}) {
                var cancel = new AtomicBoolean();
                var b = new PlanningBudget(0, 20_000_000, bytes, cancel::get, () -> 0L);
                try {
                    verify(model, feasible, solve(bins, model, b, cancel, stop));
                } catch (CancellationException expected) {
                    check(cancel.get(), "spurious cancellation");
                    cancelled++;
                } catch (PlanningBudget.Exhausted expected) {
                    check(expected.limit() == PlanningBudget.Limit.MEMORY_LIMIT, "unexpected exhaustion");
                }
                check(b.reservedBytes() == 0 && b.peakBytes() <= bytes, "cancel/memory leak");
            }
        // The request ledger now owns these hard ceilings. A refused debit is
        // recorded separately from an accepted result and cannot finish a model.
        for (long limit : new long[]{1, 512, 1024, 1300, 4096}) {
            var b = new PlanningBudget(0, limit, 32L << 20, () -> false, () -> 0L);
            try {
                verify(model, feasible, solve(bins, model, b, null, 0));
                check(b.searchWork() <= limit && !b.workRejected(), "over-limit result");
            } catch (PlanningBudget.Exhausted expected) {
                check(expected.limit() == PlanningBudget.Limit.SEARCH_LIMIT && b.workRejected()
                        && b.remainingWork() == 0, "wrong ledger rejection");
                rejected++;
            }
            check(b.reservedBytes() == 0, "work limit leak");
        }
        check(cancelled > 0 && rejected > 0, "missing stop coverage");
        var b = new PlanningBudget(0, 20_000_000, 32L << 20, () -> false, () -> 0L);
        var rows = binRows(new int[]{3, 4}, new int[]{2, 3}, new int[]{4, 4}, 7);
        Thread.currentThread().interrupt();
        try {
            solve(bins, new Model(rows, 4), b, null, 0);
            throw new AssertionError("interrupt ignored");
        } catch (CancellationException expected) {
            check(b.reservedBytes() == 0, "constructor interrupt leak");
        } finally {
            Thread.interrupted();
        }
        System.out.printf("bins=%s cancellations=%d rejections=%d%n", bins, cancelled, rejected);
    }

    public static void main(String[] args) {
        var random = new Random(87987123);
        cardinalities(random);
        packing(random);
        mixed(random);
        check(models == 3003, "incomplete campaign");
        for (int arm = 0; arm < 2; arm++) {
            check(sat[arm] > 0 && unsat[arm] > 0, "no witness or contradiction for arm " + arm);
            limits(arm == 1);
        }
        int unresolved = models - sat[0] - sat[1] - unsat[0] - unsat[1];
        System.out.printf("Combinatorial models=%d sat=%s unsat=%s unresolved=%d%n",
                models, Arrays.toString(sat), Arrays.toString(unsat), unresolved);
    }
}
