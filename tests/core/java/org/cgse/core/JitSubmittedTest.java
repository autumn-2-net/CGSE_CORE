// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.*;

/** The launcher may fail in its own bookkeeping after the real work has returned. */
public final class JitSubmittedTest {
    public static void main(String[] args) {
        for (String mode : args.length == 0 ? new String[]{"ok", "before", "stale", "after", "reject",
                "warm", "shadowOk", "shadowBefore", "shadowStale", "shadowAfter", "shadowReject"} : args)
            if (mode.startsWith("shadow")) shadow(mode.substring(6).toLowerCase(Locale.ROOT));
            else template(mode);
    }

    private static Executor launch(String mode, Runnable retire) {
        return command -> {
            if (mode.equals("before")) throw new RejectedExecutionException("before work");
            command.run();
            if (mode.equals("stale")) retire.run();
            if (mode.equals("reject")) throw new RejectedExecutionException("post-run observer");
            if (!mode.equals("ok")) throw new IllegalStateException("post-run observer");
        };
    }

    private static GraphPlan<String> ring() {
        var recipes = new LinkedHashMap<String, GraphRecipe<String>>();
        var sequence = new ArrayList<PlanStep>();
        for (int i = 0; i < 17; i++) {
            String id = "r" + i;
            recipes.put(id, new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>("k" + i, 1)),
                    i == 16 ? Map.of("k0", 1L, "goal", 1L) : Map.of("k" + (i + 1), 1L)));
            sequence.add(new PlanStep.Batch(id, 1));
        }
        var plan = new GraphPlan<>("goal", 128, true, new PlanStep.Repeat(new PlanStep.Sequence(sequence), 128),
                recipes, Map.of("k0", 1L), Map.of("k0", 1L), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        PlanVerifier.verify(plan);
        PlanVerifier.verifyRuntimeInventory(plan);
        return plan;
    }

    private static void template(String mode) {
        var p = ring();
        var job = new GraphJobRuntime<>(p, p.initial(), Map.of(), Map.of(), GraphJobRuntime.Backend.JIT_GRAPH);
        var warm = new GraphJobRuntime<>(p, p.initial(), Map.of(), Map.of(), GraphJobRuntime.Backend.JIT_GRAPH);
        try {
            if (mode.equals("warm")) {
                warm.requestJitTemplate(Runnable::run, true);
                warm.requestJitTemplate(Runnable::run, true);
                if (warm.jitTemplateMetrics().installed() != 1) throw new AssertionError("warmup");
            }
            boolean accepted = job.requestJitTemplate(launch(mode, job::cancel), true);
            if (job.jitTemplateMetrics().installed() != 0) throw new AssertionError("worker installed directly");
            var later = new ArrayDeque<Runnable>();
            job.requestJitTemplate(later::addLast, true);
            var metrics = job.jitTemplateMetrics();
            if (mode.equals("before") || mode.equals("stale")) {
                if (metrics.installed() != 0) throw new AssertionError("ghost installation");
            } else if (metrics.installed() != 1 || metrics.submitted() != 1) {
                throw new AssertionError("completed worker result rolled back by submission");
            }
        } finally {
            job.cancel();
            warm.cancel();
            if (job.jitOptimizationMetrics().residentBytes() != 0 || warm.jitOptimizationMetrics().residentBytes() != 0)
                throw new AssertionError("orphaned optimizer memory");
        }
    }

    private static void shadow(String mode) {
        var r = new JitShadowPlanner.Route(new int[0], 0, new int[0], 0, 3L, false);
        var planner = new JitShadowPlanner(new JitShadowPlanner.Network(new JitShadowPlanner.Route[]{r}, 0, false));
        try {
            planner.pump(Runnable::run, null, 0, false);
            if (!planner.observe(0, 7, 2, 0, 0)) throw new AssertionError("no sample");
            boolean accepted = planner.pump(launch(mode, planner::disable), null, 0, true);
            if (planner.installed != 0) throw new AssertionError("worker installed directly");
            planner.pump(Runnable::run, null, 0, false);
            var stage = new JitExecutionGraph.Stage("p", 0, 1, 0, 3);
            long priority = planner.priority(stage);
            if (mode.equals("before") || mode.equals("stale")) {
                if (planner.installed != 0 || planner.ranked(stage)) throw new AssertionError("ghost priority");
            } else if (planner.installed != 1 || priority != 14 || planner.submitted != 1) {
                throw new AssertionError("worker receipt lost or accounting reversed");
            }
        } finally {
            planner.disable();
            if (planner.residentBytes() != 0) throw new AssertionError("orphaned shadow memory");
        }
    }
}
