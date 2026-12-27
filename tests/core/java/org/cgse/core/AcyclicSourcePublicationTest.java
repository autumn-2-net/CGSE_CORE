// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;

/** A missing-source label is optional. The verified bill and hard stops are not. */
public final class AcyclicSourcePublicationTest {
    private enum Cut { NONE, FAULT, MEMORY, WORK, FATAL, CANCEL }

    private final Cut cut;
    private final Throwable signal;
    private final PlanningBudget budget = new PlanningBudget(0, 2_000_000, 2_000_000, 8192,
            64L << 20, () -> false, System::nanoTime, true);
    private final Key raw = new Key();
    private int lookups;

    private AcyclicSourcePublicationTest(Cut cut) {
        this.cut = cut;
        signal = switch (cut) {
            case FATAL -> new AssertionError("source index");
            case CANCEL -> new CancellationException("source index");
            default -> null;
        };
    }

    private final class Key {
        @Override public int hashCode() {
            // Isolate publication from all the earlier uses of the same material in search and replay.
            if (this == raw && StackWalker.getInstance().walk(stack -> stack.anyMatch(frame ->
                    frame.getClassName().equals(GraphPlanningWork.class.getName())
                            && frame.getMethodName().equals("domainMissingSources")))) {
                lookups++;
                switch (cut) {
                    case FAULT -> throw new IllegalStateException("source index");
                    case MEMORY -> budget.reserve(budget.availableBytes() + 1);
                    case WORK -> budget.charge(budget.remainingWork() + 1);
                    case FATAL, CANCEL -> throw new CompletionException(signal);
                }
            }
            return super.hashCode();
        }
    }

    private void run() {
        var target = new Key();
        var recipe = new GraphRecipe<>("make", "make", List.of(new GraphRecipe.Slot<>(raw, 1)), Map.of(target, 1L));
        var work = new GraphPlanningWork<>(new GraphCompiler<>(List.of(recipe)), target, 1, Map.of(), Set.of(),
                Map.of(), false, true, budget, GraphMode.ACYCLIC);
        try {
            try {
                while (!work.step()) { }
            } catch (RuntimeException | Error failure) {
                if (lookups == 0 || failure != signal) throw failure;
                return;
            }
            if (signal != null || lookups == 0) throw new AssertionError("missing signal or hook " + cut);
            var plan = work.result();
            var expected = cut == Cut.NONE ? GraphPlan.MissingSource.TERMINAL_UNDER_CURRENT_COVERAGE
                    : GraphPlan.MissingSource.UNASSESSED;
            if (!plan.conditionalPreview() || !plan.missingExact().equals(Map.of(raw, BigInteger.ONE))
                    || plan.missingBoundary(raw).source() != expected || plan.seedOptimality() != null
                    || work.originalProofComplete() || !work.step() || work.result() != plan
                    || work.limited(new PlanningBudget.Exhausted()) != plan)
                throw new AssertionError("wrong bill, source or proof " + cut);
            PlanVerifier.verify(plan.fundedForVerification());
        } finally {
            work.close();
            if (budget.reservedBytes() != 0) throw new AssertionError("leak " + cut);
        }
    }

    public static void main(String[] args) {
        for (var cut : Cut.values()) new AcyclicSourcePublicationTest(cut).run();
    }
}
