// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** A changed state freezes this suffix even if another physical receipt
 * prevents the host from starting its replacement. */
public final class JitStateRetirementTest implements GraphJobRuntime.Adapter<String> {
    private GraphJobRuntime<String> job;
    private final boolean inline;
    private final String actual;

    private JitStateRetirementTest(boolean inline, boolean changed) {
        this.inline = inline;
        actual = changed ? "worn" : "S";
    }

    private static void check(boolean ok, Object message) {
        if (!ok) throw new AssertionError(message);
    }

    private static GraphPlan<String> plan() {
        var recipes = new LinkedHashMap<String, GraphRecipe<String>>();
        var word = new ArrayList<PlanStep>();
        for (int i = 0; i < 17; i++) {
            String id = "r" + i;
            var outputs = i == 0 ? Map.of("m1", 1L, "S", 2L) :
                    i == 16 ? Map.of("m0", 1L, "P", 1L) : Map.of("m" + (i + 1), 1L);
            recipes.put(id, new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>("m" + i, 1)), outputs));
            word.add(new PlanStep.Batch(id, 1));
        }
        var loop = new PlanStep.Repeat(new PlanStep.Sequence(word), 128);
        return new GraphPlan<>("P", 128, true, loop, recipes, Map.of("m0", 3L), Map.of("m0", 3L), Map.of(),
                GraphPlan.Result.FEASIBLE, 0, 0);
    }

    public long capacity(GraphRecipe<String> recipe, long runs) { return 1; }

    public List<OutputObligations.ReturnChoice<String>> returnChoices(GraphRecipe<String> recipe, long runs) {
        return List.of(new OutputObligations.ReturnChoice<>(0, "S", Set.of("S", "worn"), 2));
    }

    public GraphJobRuntime.Outcome push(GraphRecipe<String> recipe, long runs, Map<String, Long> inputs) {
        check(recipe.id().equals("r0") && runs == 1 && inputs.equals(Map.of("m0", 1L)), inputs);
        check(job.accept("m1", 1, false) == 1, "token credit");
        if (inline) check(job.accept(actual, 1, false) == 1, "inline credit");
        return GraphJobRuntime.Outcome.ACCEPTED;
    }

    public long deliver(String key, long amount) { throw new AssertionError("premature delivery"); }
    public long refund(String key, long amount) { throw new AssertionError("premature refund"); }

    private void run(boolean queued) {
        var source = plan();
        job = new GraphJobRuntime<>(source, source.initial(), Map.of(), Map.of(), GraphJobRuntime.Backend.JIT_GRAPH);
        var tasks = new ArrayDeque<Runnable>();
        check(job.requestJitTemplate(tasks::addLast), "template unavailable");
        if (!queued) tasks.remove().run();
        check(job.tick(this, 0, 1, () -> 0L) == 1, "missing payment");
        if (!inline) check(job.accept(actual, 1, false) == 1, "delayed credit");
        if (queued) tasks.remove().run();
        boolean changed = actual.equals("worn");
        try {
            check(job.pendingStateReturns() && !job.stateReplanReady() && job.needsStateReplan() == changed,
                    "premature replan");
            long resident = job.jitOptimizationMetrics().residentBytes();
            check(changed ? resident == 0 : resident > 0, "unexpected template balance " + resident);
            if (!changed) return;
            check(!job.requestJitTemplate(tasks::addLast) && tasks.isEmpty(), "retired analysis restarted");
            check(job.tick(this, 1, 1, () -> 0L) == 0, "stale suffix dispatched");
            var restored = new GraphJobRuntime<>(job.snapshot());
            check(restored.owned().equals(Map.of("m0", 2L, "m1", 1L, "worn", 1L)) &&
                    restored.expected().equals(Map.of("S", 1L)) && restored.pendingStateReturns(), "lost state ownership");
            check(restored.accept("S", 1, false) == 1 && restored.accept("S", 1, false) == 0 &&
                    restored.stateReplanReady(), "state owner retired incorrectly");
            var cp = restored.beginReplan();
            var suffix = new GraphPlan<>(source.target(), cp.remaining(), true, cp.previous().steps(), source.recipes(),
                    restored.owned(), cp.recoverySeeds(), Map.of(), GraphPlan.Result.FEASIBLE_NOT_PROVEN_OPTIMAL, 0, 0);
            PlanVerifier.verifyRuntimeInventory(suffix);
            var quote = restored.quoteSuffix(cp.epoch(), suffix, Map.of());
            check(quote.wanted().isEmpty() && restored.replaceSuffix(quote, Map.of()), "replacement payment");
            var installed = new GraphJobRuntime<>(restored.snapshot());
            check(installed.owned().equals(restored.owned()) && installed.expected().isEmpty() &&
                    installed.committedRuns().equals(Map.of("r0", 1L)) && installed.pendingRuns().equals(job.pendingRuns()),
                    "accepted prefix changed");
        } finally {
            job.cancel();
        }
    }

    public static void main(String[] args) {
        for (boolean inline : List.of(false, true)) for (boolean queued : List.of(false, true))
            for (boolean changed : List.of(false, true)) new JitStateRetirementTest(inline, changed).run(queued);
    }
}
