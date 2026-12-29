// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;
import static java.math.BigInteger.*;

/** Compare an LP with tightening the same coordinate under the request's budget. */
public final class CountObbtBillingTest {
    private static ExactLinearProgram.Constraint row(BigInteger coefficient, BigInteger upper) {
        return new ExactLinearProgram.Constraint(Map.of(0, coefficient), upper);
    }

    private record Control(int steps, long work) {}

    private static Control control(ExactLinearProgram.Constraint input, boolean integral) {
        var budget = new PlanningBudget(0, 100_000, () -> false);
        // One scan each of the lower bound, source row, free axis and objective.
        budget.wordOperations(0, 4);
        var rows = List.of(input, row(ONE.negate(), ZERO), row(ONE, TWO));
        int steps = 0;
        try (var lp = new ExactLinearProgram(1, rows, new BigInteger[]{ONE.negate()}, budget)) {
            do { steps++; } while (!lp.step());
            if (lp.result() != ExactLinearProgram.Result.OPTIMAL || lp.point()[0].integral() != integral ||
                    lp.optimumDual() == null || !lp.point()[0].ceil().equals(ONE))
                throw new AssertionError("invalid LP fixture");
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("leaked LP workspace");
        return new Control(steps, budget.searchWork());
    }

    private static void run(boolean integral, int delta, ExecutorService worker) throws Exception {
        // x in [0,2], minimum 1/2 (or 1 in the integral control).
        var input = row(TWO.negate(), (integral ? TWO : ONE).negate());
        var lp = control(input, integral);
        // One dispatch per LP step, 3 multipliers, 3 terms and 1 column.
        // Checked replay visits 4 axioms, 1 active term, 1 variable and 1 rounded column.
        long paid = lp.work() + lp.steps() + (integral ? 0 : 7 + 7);
        long otherWork = worker == null ? 0 : 191L * lp.steps();
        var budget = new PlanningBudget(0, paid + otherWork + delta, 16L << 20, () -> false, System::nanoTime);
        var journal = new CountProof.Journal(1L << 20);
        budget.proofJournal(journal);
        try (var test = new CountObbt(List.of(input), new BigInteger[]{ZERO}, new BigInteger[]{TWO}, null, budget)) {
            try {
                for (int i = 0; i < lp.steps(); i++) {
                    if (worker != null) budget.charge(191);
                    boolean done = worker != null && i % 2 == 0 ? worker.submit(test::step).get() : test.step();
                    if (done && i + 1 < lp.steps()) throw new AssertionError("premature end");
                }
            } catch (ExecutionException wrapper) {
                if (!(wrapper.getCause() instanceof PlanningBudget.Exhausted stop) ||
                        delta >= 0 || stop.limit() != PlanningBudget.Limit.SEARCH_LIMIT) throw wrapper;
            } catch (PlanningBudget.Exhausted stop) {
                if (delta >= 0 || stop.limit() != PlanningBudget.Limit.SEARCH_LIMIT) throw stop;
            }
            if (test.infeasible() || (delta >= 0 && budget.searchWork() != paid + otherWork))
                throw new AssertionError("wrong charge or verdict");
            boolean cut = !integral && delta >= 0;
            if (test.cuts().size() != (cut ? 1 : 0) || journal.rounding().size() != test.cuts().size())
                throw new AssertionError("unverified bound");
            if (cut) {
                var proof = journal.rounding().get(0);
                if (!test.cuts().get(0).equals(row(ONE.negate(), ONE.negate())) ||
                        CountProof.verify(proof, 6) != CountProof.Verdict.INCOMPLETE ||
                        CountProof.verify(proof, 7) != CountProof.Verdict.VERIFIED)
                    throw new AssertionError("invalid certificate");
            }
            if (integral && delta >= 0 ? !Arrays.equals(test.counts(), new BigInteger[]{ONE}) : test.counts() != null)
                throw new AssertionError("wrong witness");
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("bound search leaked");
    }

    public static void main(String[] args) throws Exception {
        var worker = Executors.newSingleThreadExecutor();
        try {
            for (int delta : new int[]{-8, -7, -1, 0, 100}) {
                run(false, delta, null);
                run(false, delta, worker);
            }
            for (int delta : new int[]{-1, 0, 100}) run(true, delta, worker);
        } finally {
            worker.shutdownNow();
        }
    }
}
