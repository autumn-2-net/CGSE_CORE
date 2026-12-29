// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;

/** A sibling can loosen the previous bounds. Only basis indices survive. */
public final class ExactRevisedRhsTest {
    private static final BigInteger[] COST = { valueOf(3), valueOf(3) };

    private static List<ExactLinearProgram.Constraint> rows(int low, int high) {
        return List.of(new ExactLinearProgram.Constraint(Map.of(0, ONE), valueOf(high)),
                new ExactLinearProgram.Constraint(Map.of(0, ONE.negate()), valueOf(-low)),
                new ExactLinearProgram.Constraint(Map.of(1, ONE), valueOf(9)),
                new ExactLinearProgram.Constraint(Map.of(0, TWO, 1, ONE), valueOf(12)),
                new ExactLinearProgram.Constraint(Map.of(0, ONE, 1, TWO), valueOf(12)));
    }

    private static void check(boolean valid, String message) {
        if (!valid) throw new AssertionError(message);
    }

    private static void sibling(ExactLinearProgram.Basis prior, PlanningBudget budget,
                                int low, int high, int x, int y) {
        var current = rows(low, high);
        try (var lp = new ExactLinearProgram(2, current, COST, budget, prior, true)) {
            while (!lp.step()) {}
            check(lp.hot(), "Missed revised basis");
            if (high < low) {
                check(lp.result() == ExactLinearProgram.Result.INFEASIBLE, "Empty sibling");
                var proof = CountProof.certificate("sibling", 2, current, List.of(), lp.certificate(), true);
                check(CountProof.verify(proof, 10000) == CountProof.Verdict.VERIFIED, "Stale infeasibility proof");
                return;
            }
            check(lp.result() == ExactLinearProgram.Result.OPTIMAL, "Sibling status");
            check(lp.point()[0].equals(ExactRational.of(valueOf(x))) &&
                    lp.point()[1].equals(ExactRational.of(valueOf(y))), "Stale sibling solution");
            try (var saved = lp.takeBasis()) {
                check(saved != null && saved.constraints.equals(current), "Inherited an obsolete bound");
            }
        }
    }

    public static void main(String[] args) {
        var budget = new PlanningBudget(0, 1_000_000, 8L << 20, () -> false, System::nanoTime);
        budget.start();
        var original = rows(1, 2);
        ExactLinearProgram.Basis prior;
        try (var root = new ExactRevisedProgram(2, original, COST, budget)) {
            while (!root.step()) {}
            prior = root.snapshot();
        }
        check(prior != null, "No basis");
        try (prior) {
            sibling(prior, budget, 5, 8, 5, 2);
            sibling(prior, budget, 1, 0, 0, 0);
            sibling(prior, budget, 1, 8, 4, 4);
            sibling(prior, budget, 1, 2, 2, 5);
            var reordered = new ArrayList<>(original);
            Collections.swap(reordered, 0, 1);
            var changed = new ArrayList<>(original);
            changed.set(3, new ExactLinearProgram.Constraint(Map.of(0, ONE, 1, TWO), valueOf(12)));
            for (var altered : List.of(reordered, changed))
                try (var lp = new ExactRevisedProgram(2, altered, COST, budget, prior)) {
                    while (!lp.step()) {}
                    check(!lp.hot() && lp.result() == ExactLinearProgram.Result.OPTIMAL, "Reused positions on a different matrix");
                }
            try (var lp = new ExactRevisedProgram(2, original, new BigInteger[]{ ONE, TWO }, budget, prior)) {
                while (!lp.step()) {}
                check(!lp.hot() && lp.result() == ExactLinearProgram.Result.OPTIMAL, "Inherited stale prices");
            }
        }
        check(budget.reservedBytes() == 0, "Leaked basis storage");
        System.out.println("ExactRevisedRhsTest PASS");
    }
}
