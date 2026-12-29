// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static java.math.BigInteger.ONE;
import static java.math.BigInteger.ZERO;

/** A count witness stays with its physical consumer until terminal feedback. */
public final class CountViewTurnTest {
    public static void main(String[] args) {
        var budget = new PlanningBudget(0, 100_000, 16L << 20, () -> false, System::nanoTime);
        var owner = new AnytimeQueue(budget);
        owner.add("node");
        var rows = List.of(new ExactLinearProgram.Constraint(Map.of(0, ONE, 1, ONE), ONE),
                new ExactLinearProgram.Constraint(Map.of(0, ONE.negate(), 1, ONE.negate()), ONE.negate()));
        var lo = new BigInteger[]{ZERO, ZERO};
        var hi = new BigInteger[]{ONE, ONE};
        try (var models = CountModelViews.create(rows, lo, hi, budget);
             var portfolio = new CountViewSearch(models, budget)) {
            int visits = 0;
            while (portfolio.counts() == null) {
                if (!portfolio.resumable() || ++visits > 1000)
                    throw new AssertionError("No progress across view turns");
                try (var turn = owner.select().begin()) {
                    portfolio.resume();
                    while (!portfolio.step()) {}
                }
                if (portfolio.infeasible()) throw new AssertionError("Premature negative conclusion");
            }
            var point = portfolio.counts();
            var origin = portfolio.candidateOrigin();
            if (origin == null || !point[0].add(point[1]).equals(ONE) || point[0].min(point[1]).signum() < 0)
                throw new AssertionError("Incorrect original-domain witness");
            long cost = budget.searchWork();
            for (boolean scheduled : List.of(false, true)) {
                if (scheduled) portfolio.feedback(origin, CountViewSearch.CandidateOutcome.SCHEDULE_WITNESS, 2);
                portfolio.resume();
                if (!portfolio.step() || !Arrays.equals(point, portfolio.counts()) ||
                        portfolio.candidateOrigin() != origin || budget.searchWork() != cost)
                    throw new AssertionError("Unpriced witness was lost or billed again");
            }
            portfolio.feedback(origin, CountViewSearch.CandidateOutcome.VERIFIED, 3);
            if (portfolio.candidateOrigin() != null) throw new AssertionError("Receipt remained pending");
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Leaked portfolio");
    }
}
