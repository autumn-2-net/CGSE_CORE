// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;

import static java.math.BigInteger.*;
import static org.cgse.core.ExactLinearProgram.Constraint;
import static org.cgse.core.ExactLinearProgram.Result.*;

/** Numerical interpolation and reoptimization must certify the CURRENT LP. */
public final class CountSparseProofTest {
    private static void check(boolean ok, String msg) {
        if (!ok) throw new AssertionError(msg);
    }
    private static PlanningBudget budget(long cache) {
        return new PlanningBudget(0, 8_000_000, 8_000_000, cache, 24L << 20, () -> false, System::nanoTime);
    }

    public static void main(String[] args) throws Exception {
        rounding();
        for (long cache : new long[]{0, 8192}) descendants(cache);
        System.out.println("CountSparseProofTest PASS");
    }

    private static void rounding() {
        var b = budget(8192);
        var k = ONE.shiftLeft(53);
        var objective = new BigInteger[]{ZERO};
        // These adjacent right-hand sides coincide as doubles.
        var rows = List.of(new Constraint(Map.of(0, k), k),
                new Constraint(Map.of(0, k.negate()), k.add(ONE).negate()));
        var guessed = new CountNumericRelaxation.Result(new double[]{1}, new double[]{0, 0}, false, 0, 0);
        check(ExactBasisCheck.replay(rows, objective, guessed, b, 4000).status() == UNKNOWN, "Rounded false point");
        var ray = ExactBasisCheck.check(1, rows, objective, new int[]{0, 2}, 2, b, 4000);
        check(ray.status() == INFEASIBLE, "Missed separating ray");
        var proof = CountProof.certificate("adjacent", 1, rows, List.of(), ray.dual(), true);
        check(CountProof.verify(proof, 4096) == CountProof.Verdict.VERIFIED, "Ray does not replay");
        var relaxed = List.of(rows.get(0), new Constraint(rows.get(1).terms(), k.negate()));
        check(ExactBasisCheck.check(1, relaxed, objective, new int[]{0, 2}, 2, b, 4000).status() == UNKNOWN,
                "Inherited a separator on a feasible sibling");
        var stale = CountProof.certificate("relaxed", 1, relaxed, List.of(), ray.dual(), true);
        check(CountProof.verify(stale, 4096) != CountProof.Verdict.VERIFIED, "Replayed against wrong RHS");

        var scale = valueOf(1_000_000_000);
        var tiny = List.of(new Constraint(Map.of(0, scale), ONE));
        var cost = new BigInteger[]{ONE};
        var rounded = new CountNumericRelaxation.Result(new double[]{1e-9}, new double[]{1e-9}, false, 0, 0);
        var point = ExactBasisCheck.replay(tiny, cost, rounded, b, 4096);
        var exact = new ExactRational(ONE, scale);
        check(point.status() == UNKNOWN || point.status() == OPTIMAL && point.point()[0].equals(exact),
                "Tolerance used as a proof");
        long first = -1;
        for (long visit = 0; visit < 4096; visit++) {
            long mark = b.searchWork();
            point = ExactBasisCheck.check(1, tiny, cost, new int[]{0}, -1, b, visit);
            check(b.searchWork() - mark <= visit && b.reservedBytes() == 0, "Replay exceeded its grant");
            if (point.status() != UNKNOWN) {
                check(point.status() == OPTIMAL && point.point()[0].equals(exact), "Exact basis replay");
                first = visit;
                break;
            }
        }
        check(first > 0, "No exact solution within the bounded factorization");
    }

    private static List<Constraint> rows(int n, int demand, int extra) {
        var rows = new ArrayList<Constraint>();
        // min sum x, 2*x_i - x_(i-1) >= 1. All variables are forced
        // strictly positive at the optimum. Change one RHS or append a cut.
        rows.add(new Constraint(Map.of(0, TWO.negate()), valueOf(-demand)));
        for (int i = 1; i < n; i++)
            rows.add(new Constraint(Map.of(i, TWO.negate(), i - 1, ONE), ONE.negate()));
        if (extra != 0) rows.add(new Constraint(Map.of(0, ONE), valueOf(extra)));
        return List.copyOf(rows);
    }

    private static void descendants(long cache) throws Exception {
        int n = 24;
        var cost = new BigInteger[n];
        Arrays.fill(cost, ONE.negate());
        var b = budget(cache);
        CountSparseRelaxation.Snapshot ancestor;
        var pool = Executors.newSingleThreadExecutor();
        try {
            try (var root = ExactLinearProgram.probe(rows(n, 1, 0), cost, b, null)) {
                check(root != null, "Sparse trial rejected");
                while (!pool.submit(root::step).get() && !root.step()) {}
                check(root.result() == OPTIMAL && root.point()[0].equals(new ExactRational(ONE, TWO)), "Root point");
                check(root.takeBasis() == null, "Approximate tableau offered to exact cuts");
                ancestor = root.takeHint();
            }
            check((ancestor == null) == (cache == 0), "Unexpected snapshot availability");
            try (ancestor) {
                for (int demand : new int[]{3, 1, 7, 2}) {
                    var childRows = rows(n, demand, 2);
                    try (var child = ExactLinearProgram.probe(childRows, cost, b, ancestor)) {
                        check(child != null, "Child trial rejected");
                        while (!child.step() && !pool.submit(child::step).get()) {}
                        if (demand > 4) {
                            check(child.result() == INFEASIBLE, "Missed empty child");
                            var proof = CountProof.certificate("child", n, childRows, List.of(), child.certificate(), true);
                            check(CountProof.verify(proof, 4096) == CountProof.Verdict.VERIFIED, "Wrong child certificate");
                        } else {
                            check(child.result() == OPTIMAL, "Missed feasible sibling");
                            var expected = new ExactRational(valueOf(demand), TWO);
                            for (var actual : child.point()) {
                                check(actual.equals(expected), "Wrong restored coordinate");
                                expected = expected.add(ExactRational.ONE).divide(ExactRational.of(TWO));
                            }
                        }
                    }
                }
            }
        } finally {
            pool.shutdownNow();
        }
        check(b.reservedBytes() == 0, "Unreleased branch history");
    }
}
