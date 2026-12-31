// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** The first declared output can be an automatically returned configuration tool. */
public final class ReplanPhysicalBindingTest {
    private static final Map<String, Long> STOCK = Map.of("ore", 1L, "tool", 1L);

    private static GraphRecipe<String> make(String id, boolean toolFirst) {
        var outputs = new LinkedHashMap<String, Long>();
        if (toolFirst) outputs.put("tool", 1L);
        outputs.put("P", 1L);
        outputs.put("tool", 1L);
        return new GraphRecipe<>(id, "mix", List.of(new GraphRecipe.Slot<>("ore", 1, 0),
                new GraphRecipe.Slot<>("tool", 1, 1, true, true)), outputs);
    }

    private static void check(boolean ok, Object message) {
        if (!ok) throw new AssertionError(message);
    }

    private static long run(GraphJobRuntime.Backend backend, boolean reload, boolean renamed,
                            boolean toolFirst, long compilation) {
        var old = make("mix", toolFirst);
        var current = make(renamed ? "updated" : "mix", toolFirst);
        var original = new GraphPlan<>("P", 1, false, new PlanStep.Batch(old.id(), 1), Map.of(old.id(), old),
                STOCK, Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        PlanVerifier.verifyRuntimeInventory(original);
        var job = new GraphJobRuntime<>(original, STOCK, Map.of(), Map.of(), backend);
        if (reload) job = new GraphJobRuntime<>(job.snapshot());
        var checkpoint = job.beginReplan();
        var compiler = new GraphCompiler<>(List.of(current));
        check(compiler.producers("tool").isEmpty(), "unexpected tool supplier");
        var b = new PlanningBudget(0, 200_000, compilation, 0, 8L << 20, () -> false, () -> 0L);
        b.enableMetrics();
        var request = new RequestPlanningWork<>(compiler, "P", 1, Map.of(), Set.of(), checkpoint,
                false, false, "REPLAN", CatalystPolicy.MINIMAL, false, false, b, () -> false, ignored -> {});
        try {
            while (!request.advance(null)) {}
            var plan = request.result();
            PlanVerifier.verifyRuntimeInventory(plan);
            var reuse = b.candidates().origins().get(PlanningBudget.CandidateOrigin.PLAN_REUSE);
            check(reuse != null && reuse.accepted() == 1, b.diagnostics());
            check(plan.initial().equals(STOCK) && plan.patternTimes().equals(Map.of(current.id(), 1L)), "wrong charge");
            check(plan.recipes().get(current.id()) == current, "stale provider");
            check(job.replaceSuffix(checkpoint.epoch(), plan, Map.of(), Map.of()), "failed to install");
            var restored = new GraphJobRuntime<>(job.snapshot());
            check(restored.pendingRuns().equals(plan.patternTimes()) && restored.forecastInventory().equals(STOCK),
                    "lost suffix or tool");
        } finally {
            request.close();
            check(b.reservedBytes() == 0, "rebind memory");
        }
        return b.compilationWork();
    }

    public static void main(String[] args) {
        for (var backend : GraphJobRuntime.Backend.values()) for (boolean reload : List.of(false, true))
            for (boolean renamed : List.of(false, true)) {
                long measured = run(backend, reload, renamed, false, 200_000);
                run(backend, reload, renamed, true, measured);
            }
    }
}
