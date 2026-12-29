// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.ONE;
import static java.math.BigInteger.ZERO;

/** Satisfying the last row must reach exact verification before a new search trajectory starts. */
public final class CountJumpHandoffTest {
    public static void main(String[] args) {
        for (int grant = 13; grant <= 15; grant++) {
            solve(1, 1, ZERO, grant, false);
            solve(1, 1, ONE.shiftLeft(82).negate(), grant, false);
        }
        // Meeting the last mandatory demand crosses the same handoff in the retained arm.
        long whole = solve(128, 2272, ZERO, 42000, true);
        long sliced = solve(128, 2272, ZERO, 113, true);
        if (whole != sliced) throw new AssertionError("Extra work after resumption");
        plateau(false);
        plateau(true);
        System.out.println("Jump handoff: signed, one-shot and sliced, verified work=" + whole);
    }

    private static void plateau(boolean impossible) {
        // Either single flip pays as much as it improves. The two flips
        // together satisfy the demand while preserving the equality.
        var shift = ONE.shiftLeft(93).negate();
        var low = new BigInteger[]{shift, shift};
        var high = new BigInteger[]{shift.add(ONE), shift.add(ONE)};
        var rows = List.of(new ExactLinearProgram.Constraint(Map.of(0, ONE, 1, ONE.negate()), ZERO),
                new ExactLinearProgram.Constraint(Map.of(1, ONE, 0, ONE.negate()), ZERO),
                new ExactLinearProgram.Constraint(Map.of(0, ONE.negate(), 1, ONE.negate()),
                        high[0].add(high[1]).negate().subtract(impossible ? ONE : ZERO)));
        var budget = new PlanningBudget(0, 2048, 1L << 20, () -> false, System::nanoTime);
        try (var jump = new CountJump(rows, low, high, budget, null)) {
            while (!jump.step()) {}
            if (impossible ? jump.counts() != null : !Arrays.equals(high, jump.counts()))
                throw new AssertionError("Bad terminal point at shared-row plateau");
            if (jump.paused() != impossible) throw new AssertionError("Only a stationary walk can park");
            if (impossible) {
                long at = budget.searchWork();
                jump.resume();
                while (!jump.step()) {}
                if (!jump.paused() || jump.counts() != null || budget.searchWork() <= at)
                    throw new AssertionError("A parked walk must keep exploring when selected again");
            }
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Leaked plateau workspace");
    }

    private static long solve(int n, int m, BigInteger offset, long quantum, boolean retained) {
        var lower = new BigInteger[n];
        var upper = new BigInteger[n];
        Arrays.fill(lower, offset);
        Arrays.fill(upper, offset.add(ONE));
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        // Every column is independently required at its upper bound. Repeated
        // output rows represent distinct demands supplied by the same run.
        for (int row = 0; row < m; row++)
            rows.add(new ExactLinearProgram.Constraint(Map.of(row % n, ONE.negate()), upper[row % n].negate()));
        var budget = new PlanningBudget(0, 42_000, 32L << 20, () -> false, System::nanoTime);
        budget.start();
        try (var search = new CountJump(rows, lower, upper, budget, quantum)) {
            if (retained) search.retained();
            for (;;) {
                if (!search.step()) continue;
                if (!search.paused()) break;
                search.resume(quantum);
            }
            if (!Arrays.equals(search.counts(), upper)) throw new AssertionError("Lost completed assignment");
            long used = budget.searchWork();
            if (!search.step() || budget.searchWork() != used) throw new AssertionError("Repeated verification");
            return used;
        } finally {
            if (budget.reservedBytes() != 0) throw new AssertionError("Leaked jump memory");
        }
    }
}
