// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.*;

/** A no-cut numerical witness must reach execution feedback, without becoming a proof or duplicate solver. */
public final class IntegerLpProposalTest {
    private static final List<ExactLinearProgram.Constraint> ROWS = List.of(
            new ExactLinearProgram.Constraint(Map.of(0, BigInteger.TWO, 1, BigInteger.valueOf(3)), BigInteger.valueOf(12)),
            new ExactLinearProgram.Constraint(Map.of(0, BigInteger.TWO.negate(), 1, BigInteger.valueOf(-3)), BigInteger.valueOf(-6)));
    public static void main(String[] args) throws Exception {
        var budget = budget();
        try (var probe = new CountIntegerLpLearning(); var result = probe.solve(ROWS, values(0, 0), values(10, 10), -1, budget)) {
            check(result != null && result.integerPoint != null && result.cut == null, "Missing point-only proposal");
            for (var row : ROWS) check(holds(row, result.integerPoint), "Proposal violates an original row");
        }
        check(budget.reservedBytes() == 0, "Probe leaked");
        for (var outcome : new CountViewSearch.CandidateOutcome[] {CountViewSearch.CandidateOutcome.REJECTED,
                CountViewSearch.CandidateOutcome.SCHEDULE_DEAD, CountViewSearch.CandidateOutcome.UNRESOLVED,
                CountViewSearch.CandidateOutcome.VERIFIED}) {
            budget = budget();
            try (var models = CountModelViews.create(ROWS, values(0, 0), values(10, 10), budget);
                 var search = new CountViewSearch(models, budget)) {
                models.compileLight();
                while (!search.step()) {}
                check(search.counts() != null && !search.infeasible(), "Checked proposal did not reach count selection");
                var origin = search.candidateOrigin();
                check(origin != null, "Missing candidate receipt");
                for (var row : ROWS) check(holds(row, search.counts()), "Proposal violates a full row");
                search.feedback(origin, CountViewSearch.CandidateOutcome.SCHEDULE_WITNESS, 10);
                var point = search.counts().clone();
                search.resume();
                check(origin.equals(search.candidateOrigin()) && Arrays.equals(point, search.counts()),
                        "An unacknowledged point changed");
                search.feedback(origin, outcome, 200);
                check(search.retained(), "A candidate-only result closed the original exact engines");
                search.resume();
                check(search.counts() == null && search.candidateOrigin() == null, "Stale proposal");
                while (!search.step()) {}
                var next = search.candidateOrigin();
                check(search.counts() != null && next != null && next.id() > origin.id(),
                        "A consumed candidate was replayed or exact search was lost");
                search.feedback(origin, outcome, 200);
                check(next.equals(search.candidateOrigin()), "Stale feedback consumed a new point");
                for (var row : ROWS) check(holds(row, search.counts()), "Invalid restored point");
            }
            check(budget.reservedBytes() == 0, "Candidate lifecycle leaked");
        }

        // The LP support excludes an unbounded column. Completing it with the
        // lower endpoint is merely a proposal: ALL omitted rows must still hold.
        var sparse = new ArrayList<>(ROWS);
        sparse.add(new ExactLinearProgram.Constraint(Map.of(2, BigInteger.ONE.negate()), BigInteger.ONE.negate()));
        for (long lower : new long[] {0, 1}) {
            budget = budget();
            try (var models = CountModelViews.create(sparse, values(0, 0, lower), new BigInteger[] {BigInteger.TEN, BigInteger.TEN, null}, budget);
                 var search = new CountViewSearch(models, budget)) {
                models.compileLight();
                while (!search.step()) {}
                if (lower == 1) check(search.counts() != null && search.counts()[2].equals(BigInteger.ONE),
                        "Boundary completion lost its exact value");
                if (search.counts() != null) {
                    check(search.counts()[2].signum() > 0, "Unfunded completion for omitted coordinate");
                    for (var row : sparse) check(holds(row, search.counts()), "Sparse proposal escaped full validation");
                }
                check(!search.infeasible(), "A local LP outcome became a full-model negative");
            }
            check(budget.reservedBytes() == 0, "Sparse candidate leak");
        }

        budget = budget();
        try (var models = CountModelViews.create(ROWS, values(0, 0), values(10, 10), budget);
             var search = new CountViewSearch(models, budget)) {
            models.compileLight();
            search.mode(CountPortfolioPolicy.Mode.PROOF);
            while (!search.step()) {}
            if (search.counts() != null) for (var row : ROWS) check(holds(row, search.counts()), "Invalid proof-mode point");
            check(!search.infeasible(), "An unused numerical scout proved infeasibility");
        }
        check(budget.reservedBytes() == 0, "Proof-mode scout leaked");

        for (int stop = 1; stop <= 240; stop++) {
            int limit = stop;
            var checks = new AtomicInteger();
            var armed = new AtomicBoolean();
            var cancelled = new PlanningBudget(0, 1_000_000, 128L << 20,
                    () -> armed.get() && checks.incrementAndGet() >= limit, System::nanoTime);
            try (var models = CountModelViews.create(ROWS, values(0, 0), values(10, 10), cancelled);
                 var search = new CountViewSearch(models, cancelled)) {
                models.compileLight();
                armed.set(true);
                try { while (!search.step()) {} } catch (CancellationException ignored) {}
            }
            check(cancelled.reservedBytes() == 0, "Interrupted scout/proposal leaked");
        }
        System.out.println("Integer LP proposals: no-cut witnesses, downstream rejection/resume, omitted rows, proof mode and 240 cancellations passed");
    }

    private static boolean holds(ExactLinearProgram.Constraint row, BigInteger[] point) {
        var total = BigInteger.ZERO;
        for (var term : row.terms().entrySet()) total = total.add(term.getValue().multiply(point[term.getKey()]));
        return total.compareTo(row.upper()) <= 0;
    }
    private static BigInteger[] values(long... values) { return Arrays.stream(values).mapToObj(BigInteger::valueOf).toArray(BigInteger[]::new); }
    private static PlanningBudget budget() { return new PlanningBudget(0, 1_000_000, 128L << 20, () -> false, System::nanoTime); }
    private static void check(boolean value, String message) { if (!value) throw new AssertionError(message); }
}
