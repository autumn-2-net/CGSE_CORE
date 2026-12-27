// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;

/** Exactly one matrix comparison per approved warm start. */
public final class ExactWarmGrantTest {
    public static void main(String[] args) {
        for (int n : new int[]{512, 940, 1024}) shortGrant(n);
        compatibility();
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

    private static void shortGrant(int n) {
        var b = new PlanningBudget(0, 8192, () -> false);
        try (var prior = ancestor(n, b);
             var child = new ExactRevisedProgram(n, matrix(n, TWO), prior.objective, b, prior)) {
            while (!child.step()) {}
            if (child.result() != ExactLinearProgram.Result.UNKNOWN || child.certificate() != null || child.point() != null)
                throw new AssertionError("short allowance");
        }
        if (b.reservedBytes() != 0 || b.searchWork() > 2048) throw new AssertionError("work " + b.searchWork());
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
                    if (!direct.hot()) throw new AssertionError("direct");
                    expected = budget.threadTicks() - start;
                    while (!direct.step()) {}
                    if (direct.result() != verdict) throw new AssertionError("direct result");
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
