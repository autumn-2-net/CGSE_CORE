// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.ONE;
import static java.math.BigInteger.ZERO;

/** Feedback can propagate from a capacity as well as a demand. */
public final class CountSignedFeedbackTest {
    private static int checks;

    public static void main(String[] args) {
        var random = new Random(1123789L);
        for (int t = -8; t < 520; t++) {
            int n = random.nextInt(2, 23);
            var a = ONE.shiftLeft(random.nextInt(18, 219));
            var q = a.multiply(BigInteger.TEN).add(BigInteger.valueOf(random.nextInt(70)));
            int shape = Math.floorMod(t, 4), sign = random.nextInt(3) - 1;
            var rows = chain(n, q, a, sign, shape, false);
            Collections.shuffle(rows, random);
            checkPropagation(rows, n, q, sign, shape);
            checkProjection(rows, n, sign);
        }
        for (int shape = 0; shape < 4; shape++) for (int bits : new int[]{19, 69, 217}) {
            branches(random, shape, bits);
        }
        System.out.println("CountSignedFeedbackTest PASS checks=" + checks);
    }

    // Choose y[i] = x[i] or 2q - x[i]. All counts in [0, 2q].
    // y0 <= ... <= yLast and a*y0 >= (a+sign)*yLast + q (or q*t).
    // Summing proves infeasibility for sign >= 0 and t=1. Otherwise
    // setting all y to q*t attains every lower bound simultaneously.
    private static ArrayList<ExactLinearProgram.Constraint> chain(
            int n, BigInteger q, BigInteger a, int sign, int shape, boolean side) {
        var cap = q.shiftLeft(1);
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        for (int i = 0; i < n; i++) {
            int next = (i + 1) % n;
            boolean flip = flip(shape, i, n), other = flip(shape, next, n);
            rows.add(row(i, ONE, cap));
            var u = next == 0 ? a.add(BigInteger.valueOf(sign)) : ONE;
            var v = next == 0 ? a : ONE;
            var b = next == 0 && !side ? q.negate() : ZERO;
            if (flip) b = b.subtract(cap.multiply(u));
            if (other) b = b.add(cap.multiply(v));
            var terms = new LinkedHashMap<Integer, BigInteger>();
            terms.put(i, flip ? u.negate() : u);
            terms.put(next, other ? v : v.negate());
            if (side && next == 0) terms.put(n, q);
            rows.add(new ExactLinearProgram.Constraint(terms, b));
        }
        return rows;
    }

    private static void checkPropagation(List<ExactLinearProgram.Constraint> rows, int n,
                                         BigInteger q, int sign, int shape) {
        var budget = budget(20_000);
        try (var p = CountBounds.propagationOnly(n, rows, budget)) {
            while (!p.step()) {}
            check(p.blocked() == (sign >= 0), "Wrong capped feasibility");
            if (sign < 0) {
                var lo = p.lowerBounds();
                var hi = p.upperBounds();
                for (int i = 0; i < n; i++) {
                    check(lo[i].compareTo(q) <= 0 && hi[i].compareTo(q) >= 0, "Excluded the planted point");
                    check(q.equals(flip(shape, i, n) ? hi[i] : lo[i]), "Missing exact endpoint");
                }
            }
        }
        check(budget.reservedBytes() == 0, "Leaked bound state");
    }

    private static void checkProjection(List<ExactLinearProgram.Constraint> rows, int n, int sign) {
        var budget = budget(25_000);
        try (var p = new CountDemandProjection(n, rows, budget)) {
            while (!p.step()) {}
            var point = p.result();
            if (sign < 0) {
                check(point != null, "Missed the mixed endpoint point");
                for (var v : point) check(v != null && v.signum() >= 0, "Incomplete point");
                for (var r : rows) {
                    var sum = ZERO;
                    for (var e : r.terms().entrySet()) sum = sum.add(point[e.getKey()].multiply(e.getValue()));
                    check(sum.compareTo(r.upper()) <= 0, "Failed original constraint");
                }
            } else {
                // Projection has no typed negative result. Absence alone also
                // describes an unfinished proposal and cannot confirm the conflict.
                check(point == null && budget.diagnostics().contains("contradiction"), "Unconfirmed projection failure");
            }
        }
        check(budget.reservedBytes() == 0, "Leaked projection state");
    }

    private static void branches(Random random, int shape, int bits) {
        int n = 24;
        var q = ONE.shiftLeft(bits);
        var rows = chain(n, q, q, -1, shape, true);
        Collections.shuffle(rows, random);
        int globals = rows.size();
        var budget = budget(120_000);
        try (var root = new CountBounds(n + 2, rows, budget, globals)) {
            while (!root.step()) {}
            check(!root.blocked(), "Rejected t=0");
            try (var seed = root.snapshot()) {
                check(seed != null, "No parent snapshot");
                var demand = row(n, ONE.negate(), ONE.negate());
                var limit = flip(shape, 0, n) ? row(0, ONE.negate(), q.add(ONE).negate()) : row(0, ONE, q.subtract(ONE));
                for (int mask : new int[]{3, 1, 2}) {
                    var input = new ArrayList<>(rows);
                    input.add(row(n + 1, ONE, ONE));
                    if ((mask & 1) != 0) input.add(demand);
                    if ((mask & 2) != 0) input.add(limit);
                    try (var branch = new CountBounds(n + 2, input, budget, globals, seed)) {
                        while (!branch.step()) {}
                        check(branch.blocked() == (mask == 3), "Leaked branch-local bound");
                        if (branch.blocked()) {
                            var why = branch.conflictingAssumptions();
                            check(why != null && why.cardinality() == 2 && why.get(1) && why.get(2),
                                    "Conflict needs t >= 1 and y0 < q");
                        }
                    }
                }
            }
        }
        check(budget.reservedBytes() == 0, "Leaked branch");
    }

    private static ExactLinearProgram.Constraint row(int id, BigInteger coefficient, BigInteger rhs) {
        return new ExactLinearProgram.Constraint(Map.of(id, coefficient), rhs);
    }

    private static boolean flip(int shape, int i, int n) {
        return switch (shape) {
            case 0 -> false;
            case 1 -> true;
            case 2 -> i % 2 == 1;
            default -> i == n / 2;
        };
    }

    private static PlanningBudget budget(long work) {
        return new PlanningBudget(0, work, 128L << 10, () -> false, System::nanoTime);
    }

    private static void check(boolean ok, String message) {
        checks++;
        if (!ok) throw new AssertionError(message);
    }
}
