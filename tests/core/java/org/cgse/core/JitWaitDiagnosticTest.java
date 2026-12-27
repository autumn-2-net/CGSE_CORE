// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.List;
import java.util.Map;

import org.cgse.core.GraphJobRuntime.Backend;
import org.cgse.core.GraphJobRuntime.Outcome;

/** One branch finishes while another is subscribed to a delayed physical return. */
public final class JitWaitDiagnosticTest implements GraphJobRuntime.Adapter<String> {
    private GraphJobRuntime<String> job;
    private boolean busy;
    private long delivered;
    private int probes;

    public static void main(String[] args) {
        for (boolean reload : new boolean[]{false, true}) {
            new JitWaitDiagnosticTest().run("x", "y", reload);
            new JitWaitDiagnosticTest().run("y", "x", reload);
        }
    }

    private static GraphRecipe<String> recipe(String id, String in, String out) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(in, 1)), Map.of(out, 1L));
    }

    private void run(String slow, String fast, boolean reload) {
        var plan = new GraphPlan<>("out", 2L, false, new PlanStep.Sequence(List.of(
                new PlanStep.Batch("a", 1), new PlanStep.Batch("b", 1),
                new PlanStep.Batch("c", 1), new PlanStep.Batch("d", 1))),
                Map.of("a", recipe("a", "rawA", "x"), "b", recipe("b", "rawB", "y"),
                        "c", recipe("c", "x", "out"), "d", recipe("d", "y", "out")),
                Map.of("rawA", 1L, "rawB", 1L), Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        job = new GraphJobRuntime<>(plan, plan.initial(), Map.of(), Map.of(), Backend.JIT_GRAPH);
        check(tick(0) == 2 && job.accept(fast, 1, false) == 1, "branch setup");
        check(tick(1) == 1 && job.accept("out", 1, false) == 1, "other branch");
        for (int i = 2; i <= 42; i++) {
            if (i == 22 && reload) job = new GraphJobRuntime<>(job.snapshot());
            check(tick(i) == 0, "dispatch before return");
        }
        check(job.expected().equals(Map.of(slow, 1L)) && job.held("out") == 1, "split inventory");
        var saved = job.snapshot();
        long version = job.version();
        int before = probes;
        check(job.accept(slow, 1, true) == 1 && job.reason().equals("WAIT_INPUT"), "lost input diagnostic");
        check(probes == before && job.version() == version && saved.reason().equals(job.snapshot().reason()), "observer side effects");
        job.suspend(true);
        check(job.reason().equals(saved.reason()), "transient reason while paused");
        job.suspend(false);
        check(job.reason().equals("WAIT_INPUT"), "resume");
        var checkpoint = job.beginReplan();
        check(job.reason().equals("REPLANNING"), "replan masked");
        job.abortReplan(checkpoint.epoch(), "");
        check(job.accept(slow, 1, false) == 1 && !job.reason().equals("WAIT_INPUT"), "stale reason after wake");
        busy = true;
        check(tick(43) == 0 && job.reason().equals("WAIT_PROVIDER_OR_ENERGY"), "provider wait masked");
        busy = false;
        for (int i = 44; i <= 60 && job.waiting("out") == 0; i++) tick(i);
        check(job.accept("out", 1, false) == 1 && tick(61) == 0, "delayed branch");
        check(job.finished() && job.owned().isEmpty() && job.expected().isEmpty() && delivered == 2 &&
                job.committedRuns().equals(plan.patternTimes()), "settlement");
    }

    private int tick(int t) { return job.tick(this, t, 8, () -> 0L); }

    public long capacity(GraphRecipe<String> recipe, long requested) {
        probes++;
        return busy ? 0 : requested;
    }

    public Outcome push(GraphRecipe<String> recipe, long runs, Map<String, Long> inputs) {
        check(runs == 1 && inputs.equals(recipe.inputs()), "physical inputs");
        return Outcome.ACCEPTED;
    }

    public long deliver(String key, long amount) {
        check(key.equals("out"), "target");
        delivered += amount;
        return amount;
    }

    public long refund(String key, long amount) { throw new AssertionError("unexpected surplus"); }

    private static void check(boolean ok, String message) { if (!ok) throw new AssertionError(message); }
}
