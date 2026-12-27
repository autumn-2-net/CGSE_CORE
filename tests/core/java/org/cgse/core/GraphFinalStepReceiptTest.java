// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.*;
import java.util.function.LongSupplier;

/** Drive an actual final tick twice before and after reading the public result. */
public final class GraphFinalStepReceiptTest {
    private static final class Clock implements LongSupplier {
        boolean armed, fired;
        public long getAsLong() {
            if (armed) { fired = true; throw new ArithmeticException("expired terminal clock"); }
            return 0;
        }
    }

    private static final class Trial implements PlanningScheduler.Work<GraphPlan<String>> {
        final Clock clock = new Clock();
        final PlanningBudget budget;
        final GraphPlanningWork<String> search;
        final String mode;
        final boolean acyclic;

        Trial(String test) {
            boolean next = test.endsWith("Next");
            mode = next ? test.substring(0, test.length() - 4) : test;
            acyclic = mode.startsWith("dag");
            budget = new PlanningBudget(1000L, 100000, 100000, 8192, 16L << 20, () -> false, clock, next);
            var make = new GraphRecipe<>("make", "make", List.of(new GraphRecipe.Slot<>("raw", 2L)), Map.of("T", 1L));
            search = new GraphPlanningWork<>(new GraphCompiler<>(List.of(make)), "T", 4L,
                    Map.of("raw", 8L), Set.of(), Map.of(), false, true, budget,
                    acyclic ? GraphMode.ACYCLIC : GraphMode.FULL);
        }

        @Override public boolean advance(PlanningScheduler.Slice slice) {
            while (!search.step()) {}
            var first = mode.endsWith("Read") ? search.result() : null;
            long before = budget.nodes();
            if (mode.contains("Close")) search.close();
            if (mode.contains("cancel")) budget.cancel();
            boolean finished;
            clock.armed = !mode.equals("control");
            try {
                if (mode.contains("Stop")) {
                    search.limited(new PlanningBudget.Exhausted(PlanningBudget.Limit.MEMORY_LIMIT));
                    finished = true;
                } else if (mode.contains("Slice")) {
                    finished = search.advance(slice);
                } else {
                    finished = search.step();
                }
            } finally { clock.armed = false; }
            if (mode.contains("cancel")) throw new AssertionError("late cancellation lost");
            var result = search.result();
            if (!finished || !result.feasible() || result.amount() != 4L ||
                    !result.patternTimes().equals(Map.of("make",4L)) || acyclic &&
                    result.result() != GraphPlan.Result.FEASIBLE_NOT_PROVEN_OPTIMAL)
                throw new AssertionError("terminal rerun lost result " + result.result());
            PlanVerifier.verify(result);
            if (clock.fired || budget.nodes() != before || search.domainStop() != null)
                throw new AssertionError("terminal rerun charged or relabelled " + search.domainStop());
            if (first != null && result != first) throw new AssertionError("replaced published plan");
            return true;
        }

        @Override public GraphPlan<String> result() { return search.result(); }
        @Override public void close() { search.close(); }
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 0) args = new String[]{"control", "step", "stepNext", "dagStep", "dagStepNext",
                "afterStop", "dagStop", "Slice", "SliceRead", "SliceCloseRead", "SliceReadNext",
                "dagSliceRead", "cancel", "cancelSlice"};
        for (String test : args) {
            var trial = new Trial(test);
            try (var scheduler = new PlanningScheduler(1, 2, 1_000_000, 1_000_000_000)) {
                try {
                    var plan = scheduler.submit(trial, trial.budget).get(10, TimeUnit.SECONDS);
                    if (!plan.feasible()) throw new AssertionError(plan.result());
                } catch (CancellationException cancel) {
                    if (!test.contains("cancel")) throw cancel;
                } catch (ExecutionException exception) {
                    if (!test.contains("cancel") || !(exception.getCause() instanceof CancellationException)) throw exception;
                }
            }
            if (trial.budget.reservedBytes() != 0) throw new AssertionError("memory leaked");
        }
    }
}
