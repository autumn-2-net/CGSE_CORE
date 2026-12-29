// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;
import static org.cgse.core.HistoricalCountAssertions.*;

/** Original TransferOracle distribution. Recompute gains from original
 * endpoint activities instead of calling the solver's own scoring routine. */
public final class HistoricalTransferTest {
    private static int assignments, feasible, witnesses, cuts, certificates, closed, gains;

    private static BigInteger activity(ExactLinearProgram.Constraint row, BigInteger[] point) {
        BigInteger sum = row.upper().negate();
        for (var term : row.terms().entrySet())
            sum = sum.add(term.getValue().multiply(point[term.getKey()]));
        return sum;
    }

    private static Object field(Object owner, String name) throws ReflectiveOperationException {
        var field = owner.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(owner);
    }

    private static void scores(CountJump jump, List<ExactLinearProgram.Constraint> rows)
            throws ReflectiveOperationException {
        if ((int) field(jump, "initialized") != rows.size()) return;
        var dirty = (BitSet) field(jump, "dirty");
        var moves = (BigInteger[]) field(jump, "jumps");
        var scores = (double[]) field(jump, "scores");
        var weights = (double[]) field(jump, "weights");
        var values = (BigInteger[]) field(jump, "values");
        var index = field(jump, "frontier");
        int deferred = index == null ? -1 : (int) field(index, "deferred");
        for (int i = 0; i < moves.length; ++i) {
            if (dirty.get(i) || moves[i] == null) continue;
            var candidate = values.clone();
            candidate[i] = moves[i];
            double expected = 0;
            for (int r = 0; r < rows.size(); ++r) {
                if (r == deferred) continue;
                var row = rows.get(r);
                BigInteger scale = ONE;
                for (var weight : row.terms().values()) scale = scale.max(weight.abs());
                var delta = activity(row, candidate).max(ZERO).subtract(activity(row, values).max(ZERO));
                expected += weights[r] * delta.doubleValue() / scale.doubleValue();
            }
            if (!Double.isFinite(scores[i]) || Math.abs(scores[i] - expected) > 1e-8 * Math.max(1, Math.abs(expected)))
                throw new AssertionError("Stale score " + scores[i] + " vs " + expected);
            gains++;
        }
    }

    private static void sample(Random random, int sample) throws Exception {
        int n = 2 + random.nextInt(5);
        var low = new BigInteger[n];
        var high = new BigInteger[n];
        var plant = new BigInteger[n];
        int[] widths = new int[n];
        int total = 1;
        BigInteger offset = sample % 7 == 0 ? ONE.shiftLeft(90) : ZERO;
        BigInteger scale = sample % 9 == 0 ? ONE.shiftLeft(160) : ONE;
        for (int i = 0; i < n; i++) {
            low[i] = offset.add(valueOf(random.nextInt(3)));
            widths[i] = 1 + random.nextInt(3);
            high[i] = low[i].add(valueOf(widths[i] - 1));
            plant[i] = low[i].add(valueOf(random.nextInt(widths[i])));
            total *= widths[i];
        }
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        for (int r = 0; r < 2 + random.nextInt(8); r++) {
            var terms = new LinkedHashMap<Integer, BigInteger>();
            BigInteger rhs = valueOf(random.nextInt(5) - sample % 2).multiply(scale);
            for (int i = 0; i < n; i++) {
                var c = valueOf(random.nextInt(11) - 5).multiply(scale);
                if (c.signum() != 0) terms.put(i, c);
                rhs = rhs.add(c.multiply(plant[i]));
            }
            rows.add(new ExactLinearProgram.Constraint(terms, rhs));
        }

        var valid = new ArrayList<BigInteger[]>();
        for (int code = 0; code < total; code++) {
            int z = code;
            var point = low.clone();
            for (int i = 0; i < n; i++) {
                point[i] = point[i].add(valueOf(z % widths[i]));
                z /= widths[i];
            }
            assignments++;
            if (rows.stream().noneMatch(row -> activity(row, point).signum() > 0)) valid.add(point);
        }
        feasible += valid.size();
        var budget = new PlanningBudget(0, 20_000_000, 256L << 20, () -> false, System::nanoTime);
        var journal = new CountProof.Journal(16L << 20);
        budget.proofJournal(journal);
        try (var probe = new CountProbing(rows, low, high, budget)) {
            while (!probe.step()) {}
            for (var point : valid) verify(probe.cuts(), low, high, point);
            if (probe.infeasible() && !valid.isEmpty()) throw new AssertionError("false proof at " + sample);
            if (probe.infeasible()) closed++;
            cuts += probe.cuts().size();
            for (var proof : journal.entries()) {
                if (replay(rows, low, high, proof, 1_000_000) != CountProof.Verdict.VERIFIED)
                    throw new AssertionError("invalid bound certificate at " + sample);
                certificates++;
            }
        }
        try (var jump = new CountJump(rows, low, high, budget, null)) {
            int steps = 0;
            while (!jump.step()) if (++steps % 10 == 0) scores(jump, rows);
            if (jump.counts() != null) {
                if (valid.isEmpty()) throw new AssertionError("witness in empty model " + sample);
                verify(rows, low, high, jump.counts());
                witnesses++;
            }
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("leak at " + sample);
    }

    private static ExactLinearProgram.Constraint row(int rhs, int... coefficients) {
        var terms = new LinkedHashMap<Integer, BigInteger>();
        for (int i = 0; i < coefficients.length; ++i)
            if (coefficients[i] != 0) terms.put(i, valueOf(coefficients[i]));
        return new ExactLinearProgram.Constraint(terms, valueOf(rhs));
    }

    private static void bounds() {
        var rows = List.of(row(-1, -1, 1, -1), row(-1, -1, -1, 1), row(1, 0, 1, 1), row(-1, 0, -1, -1));
        var low = new BigInteger[]{ZERO, ZERO, ZERO};
        var high = new BigInteger[]{ONE, ONE, ONE};
        var budget = new PlanningBudget(0, 20_000_000, 256L << 20, () -> false, System::nanoTime);
        try (var probe = new CountProbing(rows, low, high, budget)) {
            while (!probe.step()) {}
            if (probe.cuts().isEmpty()) throw new AssertionError("missing failed-bound exclusion");
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("failed bound leak");
        for (int limit = 1; limit < 256; limit++) {
            for (boolean jump : new boolean[]{false, true}) {
                var b = new PlanningBudget(0, limit, 256L << 20, () -> false, System::nanoTime);
                try {
                    if (jump) {
                        try (var search = new CountJump(rows, low, high, b, null)) {
                            while (!search.step()) {}
                            if (search.counts() != null) verify(rows, low, high, search.counts());
                        }
                    } else {
                        try (var probe = new CountProbing(rows, low, high, b)) {
                            while (!probe.step()) {}
                        }
                    }
                } catch (PlanningBudget.Exhausted e) {
                    if (e.limit() != PlanningBudget.Limit.SEARCH_LIMIT) throw e;
                }
                if (b.reservedBytes() != 0) throw new AssertionError("cutoff leak at " + limit);
            }
        }
    }

    public static void main(String[] args) throws Exception {
        var random = new Random(928171);
        for (int sample = 0; sample < 2000; sample++) sample(random, sample);
        bounds();
        if (gains == 0 || certificates == 0 || closed == 0 || witnesses == 0)
            throw new AssertionError("missing diagnostic coverage");
        System.out.printf("2000 models %d assignments %d feasible %d witnesses %d gains %d cuts %d certificates %d closed%n",
                assignments, feasible, witnesses, gains, cuts, certificates, closed);
    }
}
