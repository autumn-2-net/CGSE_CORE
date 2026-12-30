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

    private static long run(boolean learned, long limit) {
        var budget = new PlanningBudget(0, limit, () -> false);
        try (var propagation = new CountBounds(2, List.of(EMPTY, NEED, BAN), budget, 2)) {
            try {
                if (learned) propagation.learn(List.of(new CountConflict(List.of(BAN))));
                while (!propagation.step()) {}
            } catch (PlanningBudget.Exhausted e) {
                if (e.limit() != PlanningBudget.Limit.SEARCH_LIMIT || propagation.blocked() ||
                        propagation.conflictingAssumptions() != null)
                    throw new AssertionError("inconsistent interrupted proof " + limit, e);
                return -1;
            }
            var reason = propagation.conflictingAssumptions();
            if (!propagation.blocked() || reason == null || !reason.get(0) || reason.cardinality() != 1)
                throw new AssertionError("contradiction lost its local premise " + reason);
            return budget.searchWork();
        } catch (PlanningBudget.Exhausted assembling) {
            if (assembling.limit() != PlanningBudget.Limit.SEARCH_LIMIT) throw assembling;
            return -1;
        } finally {
            if (budget.reservedBytes() != 0) throw new AssertionError("free bounds");
        }
    }

    public static void main(String... args) {
        for (boolean learned : List.of(false, true)) {
            long cost = run(learned, 10_000);
            boolean proved = false, stopped = false;
            // Include construction, proof discovery, and optional minimization.
            // A cut during minimization retains the full local assumption.
            for (long cut = 1; cut <= cost; cut++) {
                long work = run(learned, cut);
                if (work < 0) {
                    if (proved) throw new AssertionError("previously proved branch lost at " + cut);
                    stopped = true;
                } else proved = true;
            }
            if (!proved || !stopped) throw new AssertionError("scope boundary not exercised");
        }
    }
}
