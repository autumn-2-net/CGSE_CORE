// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Last original-row receipt, including a deadline immediately after the last term. */
public final class CountDemandPublicationTest {
    private static final BigInteger ONE = BigInteger.ONE, TWO = BigInteger.TWO;
    private static final BigInteger[] CENTER = {ONE, TWO};

    private static void check(boolean valid, String reason) {
        if (!valid) throw new AssertionError(reason);
    }

    private static List<ExactLinearProgram.Constraint> rows(boolean reverse) {
        var rows = new ArrayList<>(List.of(
                new ExactLinearProgram.Constraint(Map.of(0, ONE.negate(), 1, ONE.negate()), BigInteger.valueOf(-3)),
                new ExactLinearProgram.Constraint(Map.of(0, ONE), ONE),
                new ExactLinearProgram.Constraint(Map.of(1, ONE), TWO)));
        if (reverse) Collections.reverse(rows);
        return rows;
    }

    private static long trial(boolean residual, boolean reverse, long allowance, long timeout, boolean expected) {
        var owner = new PlanningBudget[1];
        var budget = new PlanningBudget(1, 1_000_000, 16L << 20, () -> false, () ->
                owner[0] != null && owner[0].nodes() >= timeout ? 1_000_000L : 0L);
        owner[0] = budget;
        var rows = rows(reverse);
        BigInteger[] point = null;
        long preceding = 0;
        try {
            if (residual) {
                try (var search = new CountDemandResidual(rows, CENTER, budget, allowance)) {
                    while (!search.step()) preceding = budget.nodes();
                    point = search.result();
                }
            } else {
                try (var search = new CountDemandProjection(2, rows, budget, allowance).repairFrom(CENTER)) {
                    while (!search.step()) preceding = budget.nodes();
                    point = search.result();
                    check(search.work() <= allowance, "Local allowance exceeded");
                }
            }
        } catch (PlanningBudget.Exhausted exhausted) {
            if (exhausted.limit() != PlanningBudget.Limit.TIMEOUT || expected) throw exhausted;
        }
        check(budget.reservedBytes() == 0, "Leaked projection memory");
        check(expected ? Arrays.equals(CENTER, point) : point == null, "Unexpected point at " + budget.nodes());
        check(!expected || preceding < budget.nodes(), "Only a zero-cost poll published the verified point");
        return budget.nodes();
    }

    private static void wide(boolean reverse) {
        var budget = new PlanningBudget(0, 500_000, 16L << 20, () -> false, System::nanoTime);
        var huge = ONE.shiftLeft(1023);
        var rows = new ArrayList<>(List.of(
                new ExactLinearProgram.Constraint(Map.of(0, ONE.negate()), huge.negate()),
                new ExactLinearProgram.Constraint(Map.of(0, huge, 1, ONE.negate()), BigInteger.ZERO)));
        if (reverse) Collections.reverse(rows);
        try (var projection = new CountDemandProjection(2, rows, budget, 500_000)) {
            while (!projection.step()) {}
            check(projection.result() == null, "A 2047-bit bound escaped the projection precision guard");
        }
        check(budget.reservedBytes() == 0, "Leaked precision-decline workspace");
    }

    public static void main(String[] args) {
        for (boolean reverse : List.of(false, true)) {
            wide(reverse);
            for (boolean residual : List.of(false, true)) {
                long work = trial(residual, reverse, 500_000, Long.MAX_VALUE, true);
                trial(residual, reverse, 500_000, work, true);
                trial(residual, reverse, 500_000, work - 1, false);
                if (!residual) {
                    check(trial(false, reverse, work, Long.MAX_VALUE, true) == work, "Unstable exact payment");
                    trial(false, reverse, work - 1, Long.MAX_VALUE, false);
                }
            }
        }
        System.out.println("CountDemandPublicationTest PASS");
    }
}
