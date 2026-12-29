// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;

/** A successful alignment cannot authorize another matrix or ancestor. */
public final class ExactWarmScopeTest {
    public static void main(String[] args) {
        var budget = new PlanningBudget(0, 100_000, () -> false);
        int[] basis = {0, 1};
        BigInteger[] objective = {ONE, ONE};
        var old = List.of(new ExactLinearProgram.Constraint(Map.of(0, ONE), ONE),
                new ExactLinearProgram.Constraint(Map.of(1, ONE), ONE));
        var sibling = new ArrayList<>(old);
        sibling.set(0, new ExactLinearProgram.Constraint(Map.of(0, ONE), TWO));
        try (var parent = new ExactLinearProgram.Basis(2, old, objective, basis, budget, 0)) {
            var match = ExactRevisedProgram.match(parent, sibling, budget);
            if (match == null) throw new AssertionError("not aligned");
            sibling.set(1, new ExactLinearProgram.Constraint(Map.of(1, TWO), ONE));
            try (var other = new ExactLinearProgram.Basis(2, List.copyOf(sibling), objective, basis, budget, 0);
                 var differentRows = new ExactRevisedProgram(2, sibling, objective, budget, parent, match);
                 var differentParent = new ExactRevisedProgram(2, match.rows, objective, budget, other, match);
                 var accepted = new ExactRevisedProgram(2, match.rows, objective, budget, parent, match)) {
                while (!differentRows.step()) {}
                while (!differentParent.step()) {}
                if (differentRows.result() != ExactLinearProgram.Result.OPTIMAL ||
                        differentParent.result() != ExactLinearProgram.Result.OPTIMAL ||
                        !differentRows.point()[1].multiply(ExactRational.of(TWO)).equals(ExactRational.ONE) ||
                        !differentParent.point()[1].equals(ExactRational.ONE)) throw new AssertionError("stale sibling row");
                if (differentRows.hot() || differentParent.hot()) throw new AssertionError("reused stale match");
                while (!accepted.step()) {}
                if (!accepted.hot() || accepted.result() != ExactLinearProgram.Result.OPTIMAL ||
                        !Arrays.equals(accepted.point(), new ExactRational[]{ExactRational.of(TWO), ExactRational.ONE}))
                    throw new AssertionError("stale RHS");
            }
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("release");
    }
}
