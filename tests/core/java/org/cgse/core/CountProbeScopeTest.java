// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/** A split certificate must cover one coordinate, without adding implicit signed-domain constraints. */
public final class CountProbeScopeTest {
    private static final BigInteger Z = BigInteger.ZERO, O = BigInteger.ONE, N = O.negate();

    public static void main(String[] args) {
        for (var mode : args.length == 0 ? new String[]{"signed", "crossed", "cost", "history", "base", "workspace"} : args)
            check(mode);
        if (args.length == 0) isolatedColumns();
    }

    private static void isolatedColumns() {
        // 2*x = 1 after substitution. The adjacent demand has the
        // all-zero assignment. Only the two linked columns matter.
        int n = 173, x = n - 2, y = n - 1;
        var lower = new BigInteger[n];
        var upper = new BigInteger[n];
        Arrays.fill(lower, Z);
        Arrays.fill(upper, O);
        for (boolean feasible : new boolean[]{false, true}) {
            var rows = new java.util.ArrayList<ExactLinearProgram.Constraint>();
            for (int i = 0; i < x; i++) rows.add(new ExactLinearProgram.Constraint(Map.of(i, O), O));
            rows.add(new ExactLinearProgram.Constraint(Map.of(x, N, y, O), Z));
            rows.add(new ExactLinearProgram.Constraint(Map.of(x, O, y, N), Z));
            rows.add(new ExactLinearProgram.Constraint(Map.of(x, N, y, N), feasible ? Z : N));
            rows.add(new ExactLinearProgram.Constraint(Map.of(x, O, y, O), O));
            var b = new PlanningBudget(0, 24_000, 8L << 20, () -> false, System::nanoTime);
            var journal = new CountProof.Journal(2L << 20);
            b.proofJournal(journal);
            try (var probe = new CountProbing(rows, lower, upper, b)) {
                CountFrontierChecks.finish(b, 1, probe::step);
                if (probe.infeasible() == feasible) throw new AssertionError("probe scope " + b.diagnostics());
                if (!feasible && journal.entries().isEmpty()) throw new AssertionError("no rejected halves");
                for (var proof : journal.entries())
                    if (CountProof.verify(proof, 100_000) != CountProof.Verdict.VERIFIED)
                        throw new AssertionError("unproved half");
                if (feasible) for (var cut : probe.cuts())
                    if (cut.upper().signum() < 0) throw new AssertionError("lost zero point");
            }
            if (b.reservedBytes() != 0) throw new AssertionError("probe leak");
        }
    }

    private static void check(String mode) {
        boolean signed = mode.equals("signed");
        boolean base = mode.equals("base") || mode.equals("workspace");
        int n = signed ? 2 : base ? 3 : 4;
        var lower = new BigInteger[n];
        var upper = new BigInteger[n];
        var point = new ExactRational[n];
        Arrays.fill(lower, signed ? N : Z);
        Arrays.fill(upper, signed ? Z : O);
        Arrays.fill(point, new ExactRational(signed ? N : O, BigInteger.TWO));
        List<ExactLinearProgram.Constraint> rows;
        if (signed) {
            // (-1,0) is feasible. A nonnegative-only probe would forbid both halves.
            rows = List.of(new ExactLinearProgram.Constraint(Map.of(0, O, 1, O), N));
        } else if (base) {
            // LP point is valid, but a sum of even integers cannot equal three.
            rows = List.of(new ExactLinearProgram.Constraint(Map.of(0, BigInteger.TWO, 1, BigInteger.TWO,
                            2, BigInteger.TWO), BigInteger.valueOf(3)),
                    new ExactLinearProgram.Constraint(Map.of(0, BigInteger.TWO.negate(), 1, BigInteger.TWO.negate(),
                            2, BigInteger.TWO.negate()), BigInteger.valueOf(-3)));
        } else {
            // x+z>=1, z<=x, y+w<=1, y<=w. x=0 fails, then y=1 fails.
            // Those are different splits. (x,y,z,w)=(1,0,0,0) works.
            rows = List.of(new ExactLinearProgram.Constraint(Map.of(0, N, 2, N), N),
                    new ExactLinearProgram.Constraint(Map.of(2, O, 0, N), Z),
                    new ExactLinearProgram.Constraint(Map.of(1, O, 3, O), O),
                    new ExactLinearProgram.Constraint(Map.of(1, O, 3, N), Z));
        }
        int witnesses = 0;
        for (int mask = 0; mask < (1 << n); mask++) {
            boolean ok = true;
            for (var row : rows) {
                var sum = Z;
                for (var term : row.terms().entrySet()) {
                    int i = term.getKey();
                    sum = sum.add(term.getValue().multiply((mask & (1 << i)) == 0 ? lower[i] : upper[i]));
                }
                if (sum.compareTo(row.upper()) > 0) ok = false;
            }
            if (ok) witnesses++;
        }
        if ((witnesses == 0) != base) throw new AssertionError("broken oracle");
        var b = new PlanningBudget(0, 4_000_000, 1_000_000, 0, 64L << 20, () -> false, System::nanoTime, true);
        try (var history = new CountBranchHistory(n, b);
             var probe = new CountBranchProbe(rows, lower, upper, point, 0, b)) {
            if (mode.equals("history")) {
                for (int i = 0; i < n; i++) for (int side = 0; side < 2; side++) for (int k = 0; k < 3; k++)
                    history.observe(i, side, point[i], 1_000_000);
                probe.history(history, new int[]{0, 1, 2, 3});
            }
            if (mode.equals("cost")) probe.objective(new BigInteger[]{N, O, O, N});
            long held = mode.equals("workspace") ? b.availableBytes() : 0;
            if (held > 0) b.reserve(held);
            try {
                while (!probe.step()) {}
                if (probe.infeasible() != mode.equals("base"))
                    throw new AssertionError("invalid complementary proof " + mode + " " + b.diagnostics());
            } finally { b.release(held); }
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("leak");
        }
    }
}
