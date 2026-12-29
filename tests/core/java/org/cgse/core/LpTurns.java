// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.List;
import java.util.function.Supplier;

/** Exercise the shortest real scheduler turn, including the request's outer turn. */
final class LpTurns {
    static <T> T visit(PlanningBudget budget, Supplier<T> action) {
        var queue = new AnytimeQueue(budget);
        queue.add(action);
        try (var turn = queue.select().begin()) { return action.get(); }
    }

    static ExactBasisCheck.Result replay(List<ExactLinearProgram.Constraint> rows, BigInteger[] costs,
                                         CountNumericRelaxation.Result hint, PlanningBudget budget) {
        try (var check = ExactBasisCheck.replaying(rows, costs, hint, budget)) {
            return check == null ? ExactBasisCheck.UNKNOWN : check.advance();
        }
    }
}
