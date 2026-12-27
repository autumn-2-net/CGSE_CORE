// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;

/** No stock for the first source. Banning the second source contradicts the target locally. */
public final class CountPropagationReceiptTest {
    private static final BigInteger ONE = BigInteger.ONE;
    private static final ExactLinearProgram.Constraint EMPTY =
            new ExactLinearProgram.Constraint(Map.of(0, ONE), BigInteger.ZERO);
    private static final ExactLinearProgram.Constraint NEED =
            new ExactLinearProgram.Constraint(Map.of(0, ONE.negate(), 1, ONE.negate()), ONE.negate());
    private static final ExactLinearProgram.Constraint BAN =
            new ExactLinearProgram.Constraint(Map.of(1, ONE), BigInteger.ZERO);

    private static long run(boolean learned, long limit, boolean partial) {
        var budget = new PlanningBudget(0, limit, () -> false);
        try (var propagation = new CountBounds(2, List.of(EMPTY, NEED, BAN), budget, 2)) {
            if (learned) propagation.learn(List.of(new CountConflict(List.of(BAN))));
            try {
                while (!propagation.step()) {}
            } catch (PlanningBudget.Exhausted e) {
                if (!partial) throw new AssertionError("a shorter explanation is optional", e);
            }
            var reason = propagation.conflictingAssumptions();
            if (propagation.blocked() == partial ||
                    !partial && (reason == null || reason.cardinality() != 1 || !reason.get(0)))
                throw new AssertionError("incorrect scope " + reason + " work " + budget.searchWork());
            return budget.searchWork();
        } finally {
            if (budget.reservedBytes() != 0) throw new AssertionError("free bounds");
        }
    }

    public static void main(String[] args) {
        for (var mode : args.length == 0 ? new String[]{"row", "clause", "rowpartial", "clausepartial"} : args) {
            boolean learned = mode.startsWith("clause");
            // Exclude the pass which minimizes support. The clause has one term, the target has two.
            long paid = run(learned, 10_000, false) - (learned ? 1 : 2);
            if (!mode.endsWith("partial")) run(learned, paid, false);
            run(learned, paid - 1, true);
        }
    }
}
