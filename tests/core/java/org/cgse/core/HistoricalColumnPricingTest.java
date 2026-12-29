// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;

import static java.math.BigInteger.*;
import static org.cgse.core.CountSparseCongruenceTest.determinant;
import org.cgse.core.ExactLinearProgram.Constraint;

/** Enumerate the vertices of the original bounded boxes by integer
 * determinants. Prices and feasibility use all columns, even the last one. */
public final class HistoricalColumnPricingTest {
    private record Value(BigInteger numerator, BigInteger denominator) {
        int compare(Value other) {
            return numerator.multiply(other.denominator).compareTo(other.numerator.multiply(denominator));
        }
    }

    private static Value score(List<Constraint> rows, BigInteger[] objective, BigInteger[] x, BigInteger scale) {
        for (var value : x) if (value.signum() < 0) return null;
        for (var row : rows) {
            var sum = ZERO;
            for (var e : row.terms().entrySet()) sum = sum.add(e.getValue().multiply(x[e.getKey()]));
            if (sum.compareTo(scale.multiply(row.upper())) > 0) return null;
        }
        var value = ZERO;
        for (int i = 0; i < x.length; i++) value = value.add(objective[i].multiply(x[i]));
        return new Value(value, scale);
    }

    private static Value vertices(List<Constraint> rows, BigInteger[] objective) {
        int n = objective.length;
        Value best = null;
        for (int mask = 0; mask < 1 << rows.size(); mask++) {
            if (Integer.bitCount(mask) != n) continue;
            var a = new BigInteger[n][n];
            var rhs = new BigInteger[n];
            for (int bits = mask, i = 0; bits != 0; bits &= bits - 1, i++) {
                var row = rows.get(Integer.numberOfTrailingZeros(bits));
                for (int j = 0; j < n; j++) a[i][j] = row.terms().getOrDefault(j, ZERO);
                rhs[i] = row.upper();
            }
            var d = determinant(a);
            if (d.signum() == 0) continue;
            var x = new BigInteger[n];
            for (int j = 0; j < n; j++) {
                var other = new BigInteger[n][];
                for (int i = 0; i < n; i++) {
                    other[i] = a[i].clone();
                    other[i][j] = rhs[i];
                }
                var q = determinant(other);
                x[j] = d.signum() > 0 ? q : q.negate();
            }
            var current = score(rows, objective, x, d.abs());
            if (current != null && (best == null || current.compare(best) > 0)) best = current;
        }
        return best;
    }

    private static PlanningBudget budget(int cancelAt) {
        int[] calls = {0};
        return new PlanningBudget(0, 20_000_000, 256L << 20,
                () -> cancelAt != 0 && ++calls[0] >= cancelAt, System::nanoTime);
    }

    private static void prices(boolean revised) {
        int samples = revised ? 2000 : 1500;
        var rng = new Random(revised ? 984730 : 917810);
        int optima = 0;
        for (int sample = 0; sample < samples; sample++) {
            int n = 1 + rng.nextInt(3);
            var rows = new ArrayList<Constraint>();
            var cost = new BigInteger[n];
            for (int i = 0; i < n; i++) {
                rows.add(new Constraint(Map.of(i, ONE), valueOf(1 + rng.nextInt(revised ? 8 : 7))));
                rows.add(new Constraint(Map.of(i, ONE.negate()), ZERO));
                cost[i] = valueOf(rng.nextInt(9) - 4);
            }
            for (int r = 0; r < 1 + rng.nextInt(5); r++) {
                var terms = new LinkedHashMap<Integer, BigInteger>();
                for (int i = 0; i < n; i++) {
                    var value = valueOf(revised ? rng.nextInt(13) - 6 : rng.nextInt(11) - 5);
                    if (value.signum() != 0) terms.put(i, value);
                }
                rows.add(new Constraint(terms, valueOf(revised ? rng.nextInt(16) - 6 : rng.nextInt(14) - 5)));
            }
            var expected = vertices(rows, cost);
            var b = budget(0);
            var journal = new CountProof.Journal(8L << 20);
            b.proofJournal(journal);
            ExactLinearProgram.Result result;
            ExactRational[] point;
            if (revised) try (var lp = new ExactRevisedProgram(n, rows, cost, b)) {
                while (!lp.step()) {}
                result = lp.result();
                point = lp.point();
            } else {
                long entries = rows.stream().mapToLong(row -> row.terms().size()).sum();
                try (var lp = new ExactColumnProgram(rows, cost, entries, b)) {
                    while (!lp.step()) {}
                    result = lp.result();
                    point = lp.point();
                }
            }
            if (expected == null) {
                if (result != ExactLinearProgram.Result.INFEASIBLE) throw new AssertionError("short " + sample);
            } else {
                if (result != ExactLinearProgram.Result.OPTIMAL) throw new AssertionError("optimum " + sample);
                var scale = ONE;
                for (var value : point) scale = scale.multiply(value.denominator());
                var x = new BigInteger[n];
                for (int i = 0; i < n; i++)
                    x[i] = point[i].numerator().multiply(scale.divide(point[i].denominator()));
                var actual = score(rows, cost, x, scale);
                if (actual == null || actual.compare(expected) != 0) throw new AssertionError("price " + sample);
                optima++;
            }
            for (var proof : journal.entries())
                if (CountProof.verify(proof, 2_000_000) != CountProof.Verdict.VERIFIED)
                    throw new AssertionError("invalid certificate");
            if (b.reservedBytes() != 0) throw new AssertionError("pricing storage");
        }
        System.out.println("models=" + samples + " optima=" + optima + " infeasible=" + (samples - optima));
    }

    private static void sparse() {
        int n = 400;
        var rows = new ArrayList<Constraint>();
        var goal = new LinkedHashMap<Integer, BigInteger>();
        var costs = new BigInteger[n];
        Arrays.fill(costs, ONE.negate());
        for (int i = 0; i < n; i++) {
            rows.add(new Constraint(Map.of(i, ONE), ONE));
            rows.add(new Constraint(Map.of(i, TWO), TWO));
            goal.put(i, ONE.negate());
        }
        rows.add(new Constraint(goal, ONE.negate()));
        var b = budget(0);
        try (var lp = new ExactLinearProgram(n, rows, costs, b)) {
            while (!lp.step()) {}
            if (lp.result() != ExactLinearProgram.Result.OPTIMAL ||
                    !Arrays.stream(lp.point()).reduce(ExactRational.ZERO, ExactRational::add).equals(ExactRational.ONE))
                throw new AssertionError("sparse optimum");
        }
        if (b.reservedBytes() != 0) throw new AssertionError("sparse parent storage");
        var small = List.of(new Constraint(Map.of(0, ONE.negate(), 1, ONE.negate()), TWO.negate()),
                new Constraint(Map.of(0, ONE, 1, TWO), valueOf(3)));
        for (int i = 1; i < 384; i++) {
            var interrupted = budget(i);
            try (var lp = new ExactRevisedProgram(2, small, new BigInteger[]{ONE, ONE}, interrupted)) {
                while (!lp.step()) {}
            } catch (CancellationException expected) {
                // Both a completed result and a cancelled pass release all rows.
            }
            if (interrupted.reservedBytes() != 0) throw new AssertionError("sparse cancellation " + i);
        }
    }

    public static void main(String[] args) {
        prices(false);
        prices(true);
        sparse();
        int n = 1100;
        var cost = new BigInteger[n];
        Arrays.fill(cost, ZERO);
        cost[n - 1] = ONE.negate();
        var rows = List.of(new Constraint(Map.of(n - 1, ONE.negate()), valueOf(-7)),
                new Constraint(Map.of(n - 1, ONE), TEN));
        var b = budget(0);
        try (var lp = new ExactLinearProgram(n, rows, cost, b)) {
            while (!lp.step()) {}
            if (lp.result() != ExactLinearProgram.Result.OPTIMAL || !lp.point()[n - 1].equals(ExactRational.of(valueOf(7))))
                throw new AssertionError("last column omitted");
        }
        if (b.reservedBytes() != 0) throw new AssertionError("parent storage");
        for (int i = 1; i < 512; i++) {
            var interrupted = budget(i);
            try (var lp = new ExactColumnProgram(rows, cost, 2, interrupted)) {
                while (!lp.step()) {}
            } catch (CancellationException expected) {
                // The same workspace must be released at every caller stop.
            }
            if (interrupted.reservedBytes() != 0) throw new AssertionError("cancelled at " + i);
        }
    }
}
