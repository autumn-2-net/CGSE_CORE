// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Proof scopes under shared reasons, propagation restarts, optional denial and exhausted support minimization. */
public final class CountGuardReasonScopeTest {
    private static final BigInteger Z = BigInteger.ZERO, O = BigInteger.ONE, N = O.negate();
    private static final ExactLinearProgram.Constraint CAP = new ExactLinearProgram.Constraint(Map.of(0, O, 1, O), O);
    private static final ExactLinearProgram.Constraint X = new ExactLinearProgram.Constraint(Map.of(0, N), N);
    private static final ExactLinearProgram.Constraint Y = new ExactLinearProgram.Constraint(Map.of(1, N), N);

    public static void main(String[] args) {
        for (var mode : args.length == 0 ? new String[]{"guard", "learned", "seed", "expired", "workspace",
                "objective", "parent", "missing"} : args) check(mode);
    }

    private static void check(String mode) {
        // x+y<=1 implies not(x>=1 && y>=1). Each premise alone leaves a valid assignment.
        var b = new PlanningBudget(0, 1_000_000, 1_000_000, mode.equals("seed") ? 1_000_000 : 0,
                64L << 20, () -> false, System::nanoTime);
        var conflict = new CountConflict(List.of(X, Y));
        CountBounds.Seed seed = null;
        try {
            if (mode.equals("seed")) {
                try (var parent = new CountBounds(2, List.of(CAP, X), b, 1)) {
                    parent.learn(List.of(conflict));
                    while (!parent.step()) {}
                    if (parent.blocked() || !Z.equals(parent.upperBounds()[1])) throw new AssertionError("bad parent");
                    seed = parent.snapshot();
                    if (seed == null) throw new AssertionError("no seed");
                }
            }
            // In objective, x+y>=1 represents the order. x+y<=0 bans all incumbents,
            // and must remain a guard on the strict improvement subproblem.
            boolean cost = mode.equals("objective");
            boolean parent = mode.equals("parent");
            boolean missing = mode.equals("missing");
            var rows = cost ? List.of(new ExactLinearProgram.Constraint(Map.of(0, N, 1, N), N),
                    new ExactLinearProgram.Constraint(Map.of(0, O, 1, O), Z)) : List.of(CAP, X, Y);
            long held = mode.equals("workspace") ? b.availableBytes() : 0;
            if (held > 0) b.reserve(held);
            try (var solve = new CountBounds(2, rows, b, missing ? -1 : parent ? 3 : 1, seed)) {
                if (mode.equals("learned")) solve.learn(List.of(conflict));
                if (mode.equals("expired")) {
                    // After both singleton rows, pay the two-term minimum and
                    // the visit, with no work left to minimize the guard.
                    if (solve.step() || solve.step()) throw new AssertionError("missing pre-conflict state");
                    b.charge(b.remainingWork() - 3);
                }
                while (!solve.step()) {}
                var reasons = solve.conflictingAssumptions();
                if (held > 0 || missing) {
                    if (solve.blocked() != missing || reasons != null) throw new AssertionError("invented reason");
                } else {
                    var expected = new BitSet();
                    if (!parent) expected.set(0, cost ? 1 : 2);
                    if (!solve.blocked() || !expected.equals(reasons)) throw new AssertionError("lost premise " + mode);
                }
            } finally { b.release(held); }
        } finally {
            if (seed != null) seed.close();
            if (b.reservedBytes() != 0) throw new AssertionError("leak");
        }
    }
}
