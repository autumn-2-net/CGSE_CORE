// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;

/** Unbounded lower propagation, including roots, branch-local support and signed side terms. */
public final class CountFeedbackBoundTest {
    private static final BigInteger ONE = BigInteger.ONE;
    private static int checks;

    public static void main(String[] args) {
        var rng = new Random(0x4e020abcL);
        for (int n : new int[]{2, 3, 8, 19, 57}) {
            for (int bits : new int[]{17, 63, 129, 457}) {
                var a = ONE.shiftLeft(bits);
                for (int sign : new int[]{-1, 0, 1}) {
                    for (int k = 0; k < 4; k++) {
                        var required = a.multiply(BigInteger.valueOf(k + 1)).add(BigInteger.valueOf(9));
                        checkRing(n, a, sign, required, rng);
                    }
                }
            }
        }
        for (int i = 0; i < 400; i++) checkFeasible(rng);
        explainedCut();
        neutralGap();
        roundedLoops(rng);
        System.out.println("CountFeedbackBoundTest passed, checks=" + checks);
    }

    private static void checkRing(int n, BigInteger a, int sign, BigInteger required, Random rng) {
        // x0 <= x1 <= ... <= xN. Even at the best values of the two
        // side ports, a*x0 >= (a+sign)*xN + required.
        var rows = chain(n);
        rows.add(new ExactLinearProgram.Constraint(Map.of(n, ONE.negate()), BigInteger.valueOf(-2)));
        rows.add(new ExactLinearProgram.Constraint(Map.of(n + 1, ONE), BigInteger.valueOf(5)));
        rows.add(new ExactLinearProgram.Constraint(Map.of(
                0, a.negate(), n - 1, a.add(BigInteger.valueOf(sign)),
                n, BigInteger.valueOf(7), n + 1, BigInteger.valueOf(-3)), required.negate().subtract(ONE)));
        Collections.shuffle(rows, rng);
        var b = budget();
        try (var bounds = CountBounds.propagationOnly(n + 2, rows, b)) {
            while (!bounds.step()) {}
            check(bounds.blocked() == (sign >= 0), "Wrong feedback feasibility");
            if (sign < 0) {
                // Setting every count to required and the two ports to 2, 5 is a witness.
                var lo = bounds.lowerBounds();
                for (int i = 0; i < n; i++) check(lo[i].equals(required), "Did not reach the least fixed point");
            }
        }
        check(b.reservedBytes() == 0, "Retained propagation scratch space");
    }

    private static void checkFeasible(Random rng) {
        int n = rng.nextInt(6) + 3;
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        var witness = new BigInteger[n];
        Arrays.setAll(witness, i -> BigInteger.valueOf(50 + rng.nextInt(1_000_000)));
        for (int i = 0; i < n; i++) {
            int j = (i + 1) % n, k = (i + 2) % n;
            var a = BigInteger.valueOf(5 + rng.nextInt(20));
            var b = BigInteger.valueOf(1 + rng.nextInt(14));
            var c = BigInteger.valueOf(1 + rng.nextInt(8));
            var rhs = b.multiply(witness[j]).add(c.multiply(witness[k])).subtract(a.multiply(witness[i]));
            rows.add(new ExactLinearProgram.Constraint(Map.of(i, a.negate(), j, b, k, c), rhs));
            rows.add(new ExactLinearProgram.Constraint(Map.of(i, ONE.negate()),
                    witness[i].negate().add(BigInteger.valueOf(rng.nextInt(5)))));
        }
        Collections.shuffle(rows, rng);
        var budget = budget();
        try (var bounds = CountBounds.propagationOnly(n, rows, budget)) {
            while (!bounds.step()) {}
            check(!bounds.blocked(), "Rejected an independently planted assignment");
            var lower = bounds.lowerBounds();
            for (int i = 0; i < n; i++) check(lower[i].compareTo(witness[i]) <= 0, "Jump excluded planted assignment");
        }
        check(budget.reservedBytes() == 0, "Leaked feasibility probe");
    }

    private static void explainedCut() {
        int n = 32;
        var rows = chain(n);
        rows.add(new ExactLinearProgram.Constraint(Map.of(0, BigInteger.valueOf(-3), n - 1, BigInteger.valueOf(4)), ONE));
        // The zero assignment works for the root. Raising x0 past one makes
        // the entire cycle infeasible. The unrelated assumption need not enter the conflict.
        var budget = budget();
        try (var root = new CountBounds(n + 1, rows, budget, n)) {
            while (!root.step()) {}
            check(!root.blocked(), "Rejected root");
            try (var seed = root.snapshot()) {
                check(seed != null, "Missing seed");
                var branch = new ArrayList<>(rows);
                branch.add(new ExactLinearProgram.Constraint(Map.of(n, ONE.negate()), ONE.negate()));
                branch.add(new ExactLinearProgram.Constraint(Map.of(0, ONE.negate()), BigInteger.valueOf(-2)));
                try (var child = new CountBounds(n + 1, branch, budget, n, seed)) {
                    while (!child.step()) {}
                    var cause = child.conflictingAssumptions();
                    check(child.blocked() && cause != null && cause.cardinality() == 1 && cause.get(1),
                            "Lost or polluted branch reason");
                }
                try (var sibling = new CountBounds(n + 1, branch.subList(0, n + 1), budget, n, seed)) {
                    while (!sibling.step()) {}
                    check(!sibling.blocked(), "Conflict escaped to sibling");
                }
            }
        }
        check(budget.reservedBytes() == 0, "Retained seed");
    }

    // Every solution is x = 37 + 100019*t, y = 6 + 100003*t.
    // Both local bounds are essential for the conflict between neighbours.
    private static void neutralGap() {
        var a = BigInteger.valueOf(100_003);
        var b = BigInteger.valueOf(100_019);
        var rhs = a.multiply(BigInteger.valueOf(37)).subtract(b.multiply(BigInteger.valueOf(6)));
        for (int mask = 1; mask <= 3; mask++) {
            var rows = new ArrayList<ExactLinearProgram.Constraint>();
            rows.add(new ExactLinearProgram.Constraint(Map.of(0, a, 1, b.negate()), rhs));
            rows.add(new ExactLinearProgram.Constraint(Map.of(0, a.negate(), 1, b), rhs.negate()));
            if ((mask & 1) != 0) rows.add(new ExactLinearProgram.Constraint(Map.of(0, ONE.negate()), BigInteger.valueOf(-38)));
            if ((mask & 2) != 0) rows.add(new ExactLinearProgram.Constraint(Map.of(0, ONE), BigInteger.valueOf(100_055)));
            var budget = budget();
            try (var bounds = new CountBounds(2, rows, budget, 2)) {
                while (!bounds.step()) {}
                check(bounds.blocked() == (mask == 3), "Wrong zero-slack interval");
                if (bounds.blocked()) {
                    check(java.util.BitSet.valueOf(new long[]{3}).equals(bounds.conflictingAssumptions()),
                            "A branch bound disappeared from the integer jump");
                } else {
                    var x = BigInteger.valueOf(mask == 1 ? 100_056 : 37);
                    check(bounds.lowerBounds()[0].compareTo(x) <= 0 &&
                            (bounds.upperBounds()[0] == null || x.compareTo(bounds.upperBounds()[0]) <= 0),
                            "The adjacent integer solution was excluded");
                }
            }
            check(budget.reservedBytes() == 0, "Neutral chain memory");
        }
    }

    // A rounded prefix can be tight while earlier edges still have slack.
    // Test all small integer points against the original, unrounded rows.
    private static void roundedLoops(Random rng) {
        for (int trial = 0; trial < 256; trial++) {
            int[] w = new int[3], point = new int[3], rhs = new int[3];
            var rows = new ArrayList<ExactLinearProgram.Constraint>();
            for (int i = 0; i < 3; i++) {
                w[i] = 1 + rng.nextInt(17);
                point[i] = rng.nextInt(6);
                rows.add(new ExactLinearProgram.Constraint(Map.of(i, ONE), BigInteger.valueOf(5)));
            }
            for (int i = 0; i < 3; i++) {
                int j = (i + 1) % 3;
                rhs[i] = w[j] * point[j] - w[i] * point[i] + (trial % 3 == 0 ? 0 : rng.nextInt(4));
                rows.add(new ExactLinearProgram.Constraint(Map.of(i, BigInteger.valueOf(-w[i]),
                        j, BigInteger.valueOf(w[j])), BigInteger.valueOf(rhs[i])));
            }
            Collections.shuffle(rows, rng);
            var budget = budget();
            try (var bounds = CountBounds.propagationOnly(3, rows, budget)) {
                while (!bounds.step()) {}
                check(!bounds.blocked(), "Planted neutral loop rejected");
                var lo = bounds.lowerBounds();
                var hi = bounds.upperBounds();
                for (int key = 0; key < 216; key++) {
                    int[] x = {key % 6, key / 6 % 6, key / 36};
                    boolean feasible = true;
                    for (int i = 0; i < 3; i++) {
                        int j = (i + 1) % 3;
                        feasible &= w[j] * x[j] - w[i] * x[i] <= rhs[i];
                    }
                    if (feasible) for (int i = 0; i < 3; i++)
                        check(lo[i].intValueExact() <= x[i] && hi[i].intValueExact() >= x[i], "Rounded loop lost solution");
                }
            }
            check(budget.reservedBytes() == 0, "Rounded loop memory");
        }
    }

    private static List<ExactLinearProgram.Constraint> chain(int n) {
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        for (int i = 1; i < n; i++)
            rows.add(new ExactLinearProgram.Constraint(Map.of(i - 1, ONE, i, ONE.negate()), BigInteger.ZERO));
        return rows;
    }

    private static PlanningBudget budget() {
        return new PlanningBudget(0, 24_000, 8L << 20, () -> false, System::nanoTime);
    }

    private static void check(boolean value, String why) {
        checks++;
        if (!value) throw new AssertionError(why);
    }
}
