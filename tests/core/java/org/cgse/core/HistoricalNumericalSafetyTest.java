// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;

import static java.math.BigInteger.*;

/** Numeric proposals are checked against exact endpoint boxes or exhaustive binary assignments. */
public final class HistoricalNumericalSafetyTest {
    private static final BigInteger THREE = valueOf(3);

    private static PlanningBudget budget(long work, long memory) {
        return new PlanningBudget(0, work, memory, () -> false, () -> 0L);
    }

    private static void released(PlanningBudget budget) {
        if (budget.reservedBytes() != 0) throw new AssertionError("proposal leak");
    }

    private static boolean valid(List<ExactLinearProgram.Constraint> rows, int mask) {
        for (var row : rows) {
            var sum = ZERO;
            for (var e : row.terms().entrySet()) if ((mask & (1 << e.getKey())) != 0) sum = sum.add(e.getValue());
            if (sum.compareTo(row.upper()) > 0) return false;
        }
        return true;
    }

    // A nonnegative row sum is contradictory on [0,1] only if the RHS
    // is below the sum of every negative coefficient. All arithmetic
    // after choosing multipliers is independent of the numerical solver.
    private static boolean excludesBox(List<ExactLinearProgram.Constraint> rows, int n, double[] dual) {
        if (dual == null) return false;
        double max = 0;
        for (double d : dual) {
            if (!Double.isFinite(d)) return false;
            max = Math.max(max, d);
        }
        if (max == 0) return false;
        for (int bits : new int[]{16, 24, 32, 40}) {
            var coefficients = new BigInteger[n];
            Arrays.fill(coefficients, ZERO);
            var rhs = ZERO;
            for (int r = 0; r < rows.size(); r++) {
                var w = valueOf(Math.round(Math.max(0, dual[r]) / max * (1L << bits)));
                if (w.signum() == 0) continue;
                var row = rows.get(r);
                rhs = rhs.add(w.multiply(row.upper()));
                for (var e : row.terms().entrySet()) {
                    int i = e.getKey();
                    coefficients[i] = coefficients[i].add(w.multiply(e.getValue()));
                }
            }
            var lower = ZERO;
            for (var c : coefficients) lower = lower.add(c.min(ZERO));
            if (rhs.compareTo(lower) < 0) return true;
        }
        return false;
    }

    private static void binary() {
        var random = new Random(992881);
        int assignments = 0, certified = 0, declined = 0;
        for (int trial = 0; trial < 5000; trial++) {
            int n = 1 + random.nextInt(8), m = 1 + random.nextInt(20);
            var rows = new ArrayList<ExactLinearProgram.Constraint>();
            var scale = trial % 7 == 0 ? TEN.pow(35) : trial % 13 == 0 ? TEN.pow(300) : ONE;
            for (int r = 0; r < m; r++) {
                var terms = new TreeMap<Integer, BigInteger>();
                for (int i = 0; i < n; i++) {
                    int a = random.nextInt(21) - 10;
                    if (a != 0) terms.put(i, valueOf(a).multiply(scale));
                }
                rows.add(new ExactLinearProgram.Constraint(terms, valueOf(random.nextInt(81) - 40).multiply(scale)));
            }
            for (int i = 0; i < n; i++) rows.add(new ExactLinearProgram.Constraint(Map.of(i, ONE), ONE));
            boolean feasible = false;
            for (int mask = 0; mask < 1 << n; mask++) {
                assignments++;
                feasible |= valid(rows, mask);
            }
            var cost = new BigInteger[n];
            for (int i = 0; i < n; i++) cost[i] = valueOf(random.nextInt(101) - 50);
            var budget = budget(1_000_000, 8L << 20);
            var result = CountNumericRelaxation.solve(n, rows, cost, budget);
            if (result == null) declined++;
            else if (result.phaseOneInfeasible() && excludesBox(rows, n, result.dual())) {
                certified++;
                if (feasible) throw new AssertionError("false certificate " + trial);
            }
            released(budget);
        }
        if (certified == 0) throw new AssertionError("no replayed contradiction");
        System.out.println("binary models=5000 assignments=" + assignments + " certified=" + certified + " declined=" + declined);
    }

    private static int[] propose(List<ExactLinearProgram.Constraint> rows, BigInteger[] cost, PlanningBudget budget) {
        try (var session = new CountNumericRelaxation.Projection(budget, false)) {
            CountNumericRelaxation.Result hint;
            do { hint = session.solveDense(rows, cost); } while (session.pending());
            if (hint == null || hint.phaseOneInfeasible()) return null;
            var basis = session.basis();
            if (basis == null) return null;
            var seen = new BitSet();
            if (basis.length != rows.size()) throw new AssertionError("wrong basis dimension");
            for (int id : basis) {
                if (id < 0 || id >= cost.length + rows.size() || seen.get(id)) throw new AssertionError("invalid column");
                seen.set(id);
            }
            return basis;
        } finally { released(budget); }
    }

    private static void endpoints() {
        var random = new Random(518741);
        int proposed = 0, accepted = 0, optimal = 0;
        for (int sample = 0; sample < 1200; sample++) {
            int n = 2 + random.nextInt(13);
            var cost = new BigInteger[n];
            var thirds = new BigInteger[n];
            var rows = new ArrayList<ExactLinearProgram.Constraint>();
            for (int i = 0; i < n; i++) {
                var low = valueOf(random.nextInt(5));
                var highThird = low.multiply(THREE).add(valueOf(1 + random.nextInt(15)));
                int sign = random.nextBoolean() ? 1 : -1;
                cost[i] = valueOf(sign * (1 + random.nextInt(5))).shiftLeft(sample % 3 == 0 ? 100 : 0);
                thirds[i] = sign > 0 ? highThird : low.multiply(THREE);
                var scale = ONE.shiftLeft(49 + random.nextInt(700));
                rows.add(new ExactLinearProgram.Constraint(Map.of(i, scale.multiply(THREE)), scale.multiply(highThird)));
                rows.add(new ExactLinearProgram.Constraint(Map.of(i, scale.negate()), scale.multiply(low).negate()));
            }
            // Every additional row contains the same maximizing endpoint.
            // All costs are nonzero, so this optimum is unique.
            for (int k = 0; k < n; k++) {
                var scale = THREE.shiftLeft(49 + random.nextInt(700));
                var terms = new LinkedHashMap<Integer, BigInteger>();
                var rhs = ZERO;
                for (int i = 0; i < n; i++) if (random.nextBoolean()) {
                    int coefficient = random.nextInt(11) - 5;
                    if (coefficient == 0) continue;
                    var value = valueOf(coefficient).multiply(scale);
                    terms.put(i, value);
                    rhs = rhs.add(thirds[i].multiply(value.divide(THREE)));
                }
                rows.add(new ExactLinearProgram.Constraint(terms, rhs.add(scale.multiply(valueOf(random.nextInt(3))))));
            }
            Collections.shuffle(rows, random);
            var budget = budget(20_000_000, 64L << 20);
            var basis = propose(rows, cost, budget);
            if (basis == null) continue;
            proposed++;
            try (var exact = new ExactRevisedProgram(n, rows, cost, budget)) {
                if (!exact.reconstruct(basis)) continue;
                while (!exact.step()) {}
                if (exact.proposalRejected()) continue;
                accepted++;
                if (exact.result() == ExactLinearProgram.Result.UNKNOWN) continue;
                if (exact.result() != ExactLinearProgram.Result.OPTIMAL) throw new AssertionError("lost endpoint " + sample);
                var point = exact.point();
                for (int i = 0; i < n; i++) {
                    if (!point[i].numerator().multiply(THREE).equals(point[i].denominator().multiply(thirds[i]))) {
                        throw new AssertionError("incorrect extremum " + sample + "/" + i);
                    }
                }
                for (var row : rows) {
                    var value = ZERO;
                    for (var e : row.terms().entrySet()) value = value.add(e.getValue().multiply(thirds[e.getKey()]));
                    if (value.compareTo(THREE.multiply(row.upper())) > 0) throw new AssertionError("violated source row");
                }
                optimal++;
            } finally { released(budget); }
        }
        if (optimal == 0) throw new AssertionError("no reconstructed optimum");
        System.out.println("endpoints=1200 proposed=" + proposed + " accepted=" + accepted + " optimal=" + optimal);
    }

    private static void boundaries() {
        var negative = ONE.negate();
        var contradiction = List.of(new ExactLinearProgram.Constraint(Map.of(0, negative, 1, negative), THREE.negate()),
                new ExactLinearProgram.Constraint(Map.of(0, ONE), ONE),
                new ExactLinearProgram.Constraint(Map.of(1, ONE), ONE));
        var costs = new BigInteger[]{negative, negative};
        for (long work : new long[]{1, 4, 16, 64, 256, 1024, 4096, 20000}) {
            for (long memory : new long[]{1, 8192, 16384, 1048576}) {
                var budget = budget(work, memory);
                try { CountNumericRelaxation.solve(2, contradiction, costs, budget); }
                catch (PlanningBudget.Exhausted stop) {
                    if (stop.limit() != PlanningBudget.Limit.SEARCH_LIMIT) throw stop;
                } finally { released(budget); }
            }
        }
        for (int at = 1; at < 300; at++) {
            int stop = at;
            var polls = new AtomicInteger();
            var budget = new PlanningBudget(0, 1_000_000, 8L << 20, () -> polls.incrementAndGet() >= stop, () -> 0L);
            try {
                CountNumericRelaxation.solve(2, contradiction, costs, budget);
                if (polls.get() >= stop) throw new AssertionError("cancellation lost");
            } catch (CancellationException expected) {
                if (polls.get() < stop) throw expected;
            } finally { released(budget); }
        }

        var scale = ONE.shiftLeft(100);
        int n = 64;
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        var cost = new BigInteger[n];
        Arrays.fill(cost, scale);
        for (int i = 0; i < n; i++) {
            rows.add(new ExactLinearProgram.Constraint(Map.of(i, scale), scale.multiply(TEN)));
            rows.add(new ExactLinearProgram.Constraint(Map.of(i, scale.negate()), scale.negate()));
        }
        for (int after : new int[]{1, 2, 10, 30, 100, 300, 1000, 3000}) {
            var polls = new AtomicInteger();
            var budget = new PlanningBudget(0, 20_000_000, 64L << 20, () -> polls.incrementAndGet() >= after, () -> 0L);
            try {
                propose(rows, cost, budget);
                if (polls.get() >= after) throw new AssertionError("proposal ignored cancellation");
            } catch (CancellationException expected) {
                if (polls.get() < after) throw expected;
            }
        }
        for (long cap : new long[]{32768, 32769, 65536, 100000, 1000000}) {
            try { propose(rows, cost, budget(cap, 64L << 20)); }
            catch (PlanningBudget.Exhausted stop) {
                if (stop.limit() != PlanningBudget.Limit.SEARCH_LIMIT) throw stop;
            }
        }
        for (long bytes : new long[]{1, 1024, 8192, 65536, 100000, 1L << 20}) {
            propose(rows, cost, budget(1_000_000, bytes));
        }
        var reference = propose(rows, cost, budget(1_000_000, 1L << 20));
        if (reference == null) throw new AssertionError("expected finite basis");
        for (int units : new int[]{1, 2, 15, 16, 17, 100, 1000}) {
            var budget = budget(1_000_000, 1L << 20);
            try (var owner = new CountNumericRelaxation.Projection(budget, false)) {
                CountFrontierChecks.finish(budget, units, () -> {
                    owner.solveDense(rows, cost);
                    return !owner.pending();
                });
                if (!Arrays.equals(reference, owner.basis())) throw new AssertionError("handoff changed basis");
            } finally { released(budget); }
        }

        // Rounding can hide the contradiction 1 + 2^-100 <= x <= 1.
        var conflict = List.of(new ExactLinearProgram.Constraint(Map.of(0, scale), scale),
                new ExactLinearProgram.Constraint(Map.of(0, scale.negate()), scale.negate().subtract(ONE)),
                new ExactLinearProgram.Constraint(Map.of(1, ONE), ONE));
        var objective = new BigInteger[]{ONE, ZERO};
        var budget = budget(1_000_000, 1L << 20);
        var rounded = propose(conflict, objective, budget);
        // If the numerical kernel itself declines, replay the same rounded endpoint
        // x = 1 with both remaining slacks basic. Its second slack equals -1.
        if (rounded == null) rounded = new int[]{0, 3, 4};
        try (var exact = new ExactRevisedProgram(2, conflict, objective, budget)) {
            if (exact.reconstruct(rounded)) {
                while (!exact.step()) {}
                if (exact.result() == ExactLinearProgram.Result.OPTIMAL || exact.point() != null) {
                    throw new AssertionError("rounded basis trusted as exact");
                }
            }
        } finally { released(budget); }
    }

    public static void main(String[] args) {
        binary();
        endpoints();
        boundaries();
    }
}
