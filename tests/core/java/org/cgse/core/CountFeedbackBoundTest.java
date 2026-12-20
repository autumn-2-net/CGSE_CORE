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
