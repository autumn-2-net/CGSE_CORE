// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** A saved execution count only describes live operations. Reuse still checks the encoded suffix. */
public final class ReplanDormantBindingTest {
    private static final Map<String, Long> STOCK = Map.of("A", 1L);
    private static final long WORK = 200_000;

    private static GraphRecipe<String> recipe(String id, String input, Map<String, Long> outputs) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(input, 1)), outputs);
    }

    private static void check(boolean ok, Object message) {
        if (!ok) throw new AssertionError(message);
    }

    private static GraphPlan<String> original(boolean nested) {
        var ab = recipe("ab", "A", Map.of("B", 1L));
        var ba = recipe("ba", "B", Map.of("A", 1L, "P", 1L));
        var idle = recipe("idle", "H", Map.of("P", 1L));
        var retired = recipe("retired", "R", Map.of("P", 1L));
        var active = new PlanStep.Sequence(List.of(new PlanStep.Batch("ab", 1), new PlanStep.Batch("ba", 1)));
        var idleCall = new PlanStep.Batch("idle", 1);
        PlanStep word = nested ? new PlanStep.Repeat(new PlanStep.Sequence(List.of(
                new PlanStep.Repeat(new PlanStep.Sequence(List.of(idleCall, active, idleCall)), 0), active)), 8) :
                new PlanStep.Sequence(List.of(new PlanStep.Batch("idle", 0), new PlanStep.Repeat(active, 8)));
        var plan = new GraphPlan<>("P", 8, true, word,
                Map.of("ab", ab, "ba", ba, "idle", idle, "retired", retired),
                STOCK, STOCK, Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        PlanVerifier.verifyRuntimeInventory(plan);
        return plan;
    }

    private static PlanningBudget budget(long compilation) {
        return new PlanningBudget(0, WORK, compilation, 0, 8L << 20, () -> false, () -> 0L);
    }

    private static boolean namesIdle(PlanStep step) {
        if (step instanceof PlanStep.Batch batch) return batch.recipe().equals("idle");
        if (step instanceof PlanStep.Repeat repeat) return namesIdle(repeat.body());
        return ((PlanStep.Sequence) step).children().stream().anyMatch(ReplanDormantBindingTest::namesIdle);
    }

    private static void interrupted() {
        var prior = original(true);
        var job = new GraphJobRuntime<>(prior, STOCK, Map.of(), Map.of(), GraphJobRuntime.Backend.JIT_GRAPH);
        var cp = job.beginReplan();
        // The captured front end uses this same proposal before it checks
        // the symbolic bindings against the fresh provider list.
        for (int cut = 1; ; cut++) {
            var b = budget(WORK);
            try (var suffix = new ReplanProposal<>(cp, null, STOCK, Set.of(), CatalystPolicy.MINIMAL, b)) {
                for (int turn = 0; turn < cut; turn++) if (suffix.step()) {
                    check(suffix.result() != null && suffix.result().recipes().size() == 3, "symbolic suffix");
                    PlanVerifier.verifyRuntimeInventory(suffix.result());
                    return;
                }
            } finally {
                check(b.reservedBytes() == 0, "held partial binding at " + cut);
            }
        }
    }

    private static long run(GraphJobRuntime.Backend backend, boolean nested, boolean renamed, long compilation) {
        var prior = original(nested);
        var job = new GraphJobRuntime<>(prior, STOCK, Map.of(), Map.of(), backend);
        if (compilation != WORK) job = new GraphJobRuntime<>(job.snapshot());
        var cp = job.beginReplan();
        // A restored ring may already omit the zero-run prefix.
        boolean idle = namesIdle(cp.previous().steps());
        check(idle || compilation != WORK, "missing dormant fixture");
        var current = recipe(renamed ? "idle2" : "idle", "H", Map.of("P", 1L));
        var live = List.of(prior.recipes().get("ab"), prior.recipes().get("ba"));
        var compiler = new GraphCompiler<>(List.of(live.get(0), live.get(1), current));
        var b = budget(compilation);
        b.enableMetrics();
        var request = new RequestPlanningWork<>(compiler, "P", 8, Map.of(), Set.of(), cp, true, false, "REPLAN",
                CatalystPolicy.MINIMAL, false, false, b, () -> false, ignored -> {});
        try {
            while (!request.advance(null)) {}
            var plan = request.result();
            var reuse = b.candidates().origins().get(PlanningBudget.CandidateOrigin.PLAN_REUSE);
            check(reuse != null && reuse.accepted() == 1, "discarded the valid suffix " + b.diagnostics());
            check(plan.recipes().size() == (idle ? 3 : 2) &&
                    plan.recipes().get(current.id()) == (idle ? current : null), "wrong template");
            check(plan.initial().equals(STOCK) && plan.seeds().equals(STOCK), "charged a dormant slot");
            check(plan.patternTimes().equals(Map.of("ab", 8L, "ba", 8L)), "wrong remaining counts");
            PlanVerifier.verifyRuntimeInventory(plan);
            check(job.replaceSuffix(cp.epoch(), plan, Map.of(), Map.of()), "uninstallable suffix");
            check(new GraphJobRuntime<>(job.snapshot()).pendingRuns().equals(plan.patternTimes()), "stale cursor");
        } finally {
            request.close();
            check(b.reservedBytes() == 0, "replan memory");
        }
        // A known binding outside the saved word need not be present. A named
        // binding that disappeared cannot be borrowed from the previous job.
        var unavailable = budget(WORK);
        try (var suffix = new ReplanProposal<>(cp, new GraphCompiler<>(live), STOCK, Set.of(),
                CatalystPolicy.MINIMAL, unavailable)) {
            while (!suffix.step()) {}
            check((suffix.result() == null) == idle, "wrong missing template handling");
        }
        check(unavailable.reservedBytes() == 0, "stale suffix memory");
        return b.compilationWork();
    }

    public static void main(String[] args) {
        interrupted();
        for (var backend : GraphJobRuntime.Backend.values()) for (boolean nested : List.of(false, true))
            for (boolean renamed : List.of(false, true)) {
                long measured = run(backend, nested, renamed, WORK);
                run(backend, nested, renamed, measured);
            }
    }
}
