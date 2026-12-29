// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;

/** A successful alignment cannot authorize another matrix or ancestor. */
public final class ExactWarmScopeTest {
    public static void main(String[] args) {
        for (int n : new int[]{512, 940, 1024}) {
            long paid = solve(n, 200_000, true);
            solve(n, paid, true);
            solve(n, paid - 1, false);
        }
        compatibility();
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

    private static List<ExactLinearProgram.Constraint> matrix(int n, BigInteger upper) {
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        for (int j = 0; j < n; j++) rows.add(new ExactLinearProgram.Constraint(Map.of(j, ONE), j == 0 ? upper : ONE));
        return List.copyOf(rows);
    }

    private static ExactLinearProgram.Basis ancestor(int n, PlanningBudget budget) {
        int[] diagonal = new int[n];
        var objective = new BigInteger[n];
        Arrays.fill(objective, ONE);
        for (int i = 0; i < n; i++) diagonal[i] = i;
        return new ExactLinearProgram.Basis(n, matrix(n, ONE), objective, diagonal, budget, 0);
    }

    private static long solve(int n, long limit, boolean completes) {
        var b = new PlanningBudget(0, limit, () -> false);
        try (var prior = ancestor(n, b);
             var child = new ExactRevisedProgram(n, matrix(n, TWO), prior.objective, b, prior)) {
            try {
                if (CountFrontierChecks.finish(b, 1, child::step) == 0) throw new AssertionError("no handoff");
                if (!completes || !child.hot() || child.result() != ExactLinearProgram.Result.OPTIMAL)
                    throw new AssertionError("warm result");
                var point = child.point();
                for (int i = 0; i < n; i++)
                    if (!point[i].equals(ExactRational.of(i == 0 ? TWO : ONE))) throw new AssertionError("ancestor bound");
            } catch (PlanningBudget.Exhausted exhausted) {
                if (completes || child.certificate() != null || child.point() != null) throw new AssertionError("cutoff", exhausted);
            }
        }
        if (b.reservedBytes() != 0) throw new AssertionError("retained factor");
        return b.searchWork();
    }

    private static void compatibility() {
        int n = 256;
        var budget = new PlanningBudget(0, 200_000, () -> false);
        try (var prior = ancestor(n, budget)) {
            for (var bound : List.of(TWO, ZERO, ONE.negate())) {
                var rows = matrix(n, bound);
                var verdict = bound.signum() < 0 ? ExactLinearProgram.Result.INFEASIBLE : ExactLinearProgram.Result.OPTIMAL;
                long start = budget.threadTicks();
                long expected;
                try (var direct = new ExactRevisedProgram(n, rows, prior.objective, budget, prior)) {
                    expected = budget.threadTicks() - start;
                    while (!direct.step()) {}
                    if (!direct.hot() || direct.result() != verdict) throw new AssertionError("direct result");
                }
                start = budget.threadTicks();
                try (var lp = new ExactLinearProgram(n, rows, prior.objective, budget, prior, true)) {
                    long total = budget.threadTicks() - start;
                    if (total > expected) throw new AssertionError("charged extra ticks " + (total - expected));
                    while (!lp.step()) {}
                    if (!lp.hot() || lp.result() != verdict) throw new AssertionError("wrong result");
                    if (bound.signum() < 0) {
                        var proof = CountProof.certificate("warm", n, rows, List.of(), lp.certificate(), true);
                        if (CountProof.verify(proof, 10000) != CountProof.Verdict.VERIFIED) throw new AssertionError("negative");
                    } else {
                        var x = lp.point();
                        for (int j = 0; j < n; j++)
                            if (!x[j].equals(ExactRational.of(j == 0 ? bound : ONE))) throw new AssertionError("stale bound");
                    }
                }
            }
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("residual");
    }
}
