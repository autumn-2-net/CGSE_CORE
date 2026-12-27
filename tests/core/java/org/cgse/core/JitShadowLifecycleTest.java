// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.RejectedExecutionException;

/** Deliberately invalidate shadow work at host callback boundaries, with deterministic owner queues. */
public final class JitShadowLifecycleTest implements GraphJobRuntime.Adapter<String> {
    private enum Stop { SUSPEND, CANCEL, POLICY, PLACEHOLDER }
    private GraphJobRuntime<String> job;

    private static GraphRecipe<String> recipe(String id, String in, String out) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(in, 1)), Map.of(out, 1L));
    }
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
    public long capacity(GraphRecipe<String> r, long requested) { return Math.min(requested, 1L); }
    public GraphJobRuntime.Outcome push(GraphRecipe<String> r, long n, Map<String, Long> inputs) {
        // Delay the first receipt to enable the online profiler. The final P is a host completion marker.
        if (r.id().equals("a") && job.dispatches() > 0)
            check(job.accept("mid", n, false) == n, "second mid receipt");
        return GraphJobRuntime.Outcome.ACCEPTED;
    }
    public long refund(String key, long n) { return n; }
    public long deliver(String key, long n) { throw new AssertionError("fabricated marker"); }

    private void runtime(Stop stop) {
        var plan = new GraphPlan<>("P", 3, false, new PlanStep.Sequence(List.of(new PlanStep.Batch("a", 2),
                new PlanStep.Batch("b", 1), new PlanStep.Batch("end", 2))),
                Map.of("a", recipe("a", "raw", "mid"), "b", recipe("b", "raw", "P"), "end", recipe("end", "mid", "P")),
                Map.of("raw", 3L), Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        job = new GraphJobRuntime<>(plan, plan.initial(), Map.of(), Map.of(), GraphJobRuntime.Backend.JIT_GRAPH);
        var q = new ArrayDeque<Runnable>();
        try {
            check(job.tick(this, 0, 1, () -> 0L) == 1 && job.waiting("mid") == 1L, "first wave");
            check(!job.requestJitTemplate(q::addLast, true), "unobserved shadow pass");
            job.tick(this, 1, 0, () -> 0L); // Advance the service clock without another grant.
            if (stop == Stop.POLICY) {
                job.intelligentScheduling(false);
                check(!job.requestJitTemplate(q::addLast, true), "activation before observation");
            }
            check(job.accept("mid", 1, false) == 1, "delayed mid receipt");
            if (stop == Stop.POLICY) {
                check(!job.requestJitTemplate(q::addLast, true), "disabled policy restarted shadow");
            } else {
                check(job.requestJitTemplate(q::addLast, true), "shadow submission");
                check(job.jitOptimizationMetrics().residentBytes() > 0, "missing shadow state");
                switch (stop) {
                    case SUSPEND -> job.suspend(true);
                    case CANCEL -> job.cancel();
                    case PLACEHOLDER -> {
                        for (int t = 2; t < 32 && !job.pendingRuns().isEmpty(); t++) job.tick(this, t, 8, () -> 0L);
                        check(job.expected().equals(Map.of("P", 3L)) && job.completePlaceholder(), "placeholder precondition");
                        job.tick(this, 32, 8, () -> 0L);
                        check(job.state() == GraphJobRuntime.State.COMPLETED, "placeholder settlement");
                    }
                    default -> throw new AssertionError();
                }
            }
            while (!q.isEmpty()) q.removeFirst().run();
            check(job.jitOptimizationMetrics().residentBytes() == 0, "retained " + job.jitOptimizationMetrics().residentBytes());
            check(job.jitTemplateMetrics().installed() == 0, "stale installation");
        } finally {
            job.cancel();
        }
    }

    private static void reentrant(boolean replace, boolean reject) {
        var r = new JitShadowPlanner.Route(new int[0], 0, new int[0], 0, 3L, false);
        var planner = new JitShadowPlanner(new JitShadowPlanner.Network(new JitShadowPlanner.Route[]{ r }, 0, false));
        var q = new ArrayDeque<Runnable>();
        try {
            planner.pump(q::addLast, null, 0, false);
            check(planner.observe(0, 4, 3, 0, 0), "initial sample");
            planner.pump(task -> {
                planner.disable();
                if (replace) {
                    planner.pump(q::addLast, null, 1, false);
                    check(planner.observe(0, 7, 2, 0, 0), "replacement sample");
                    check(planner.pump(q::addLast, null, 1, true), "replacement submission");
                }
                if (reject) throw new RejectedExecutionException("retired");
                throw new IllegalStateException("retired");
            }, null, 0, true);
            if (replace) {
                check(!planner.pump(q::addLast, null, 7, true) && q.size() == 1, "resumed stale work on replacement");
                q.removeFirst().run();
                planner.pump(q::addLast, null, 8, false);
                check(planner.installed == 1, "lost new result");
                var stage = new JitExecutionGraph.Stage("p", 0, 1, 0, 3);
                check(planner.priority(stage) == 14, "stale ranking");
            } else check(planner.residentBytes() == 0 && planner.idle(), "not idle");
        } finally {
            planner.disable();
        }
    }

    private static void test(List<String> failures, String id, Runnable action) {
        try {
            action.run();
            System.out.println("PASS " + id);
        } catch (RuntimeException | AssertionError failure) {
            System.out.println("FAIL " + id + " " + failure);
            failures.add(id + " " + failure);
        }
    }
    public static void main(String[] args) {
        var failures = new ArrayList<String>();
        for (var stop : Stop.values()) test(failures, stop.name(), () -> new JitShadowLifecycleTest().runtime(stop));
        for (var replace : List.of(false, true)) for (var reject : List.of(false, true))
            test(failures, "new=" + replace + "/reject=" + reject, () -> reentrant(replace, reject));
        if (!failures.isEmpty()) throw new AssertionError(failures);
    }
}
