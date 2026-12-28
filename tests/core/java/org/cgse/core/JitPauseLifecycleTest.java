// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Disable/pause cannot drop an already paid tail, or silently drop the invalidation request. */
public final class JitPauseLifecycleTest implements GraphJobRuntime.Adapter<String> {
    private enum Phase { QUEUE, COMPILED, CAPACITY, RETURN, PUSH }
    private enum Mode { DISABLE, SUSPEND, BOTH }
    private final Mode mode;
    private final Phase phase;
    private final boolean reload;
    private boolean fired;
    private GraphJobRuntime<String> job;
    private final long[] accepted = new long[17];
    private long delivered, refunded;

    private JitPauseLifecycleTest(Mode mode, Phase phase, boolean reload) {
        this.mode = mode;
        this.phase = phase;
        this.reload = reload;
        var rules = new LinkedHashMap<String, GraphRecipe<String>>();
        var steps = new ArrayList<PlanStep>();
        for (int i = 0; i < accepted.length; i++) {
            var id = "p" + i;
            rules.put(id, new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>("k" + i, 1)),
                    i + 1 == accepted.length ? Map.of("k0", 1L, "P", 1L) : Map.of("k" + (i + 1), 1L)));
            steps.add(new PlanStep.Batch(id, 1L));
        }
        var plan = new GraphPlan<>("P", 128L, true, new PlanStep.Repeat(new PlanStep.Sequence(steps), 128L),
                rules, Map.of("k0", 3L), Map.of("k0", 3L), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        job = new GraphJobRuntime<>(plan, plan.initial(), Map.of(), Map.of(), GraphJobRuntime.Backend.JIT_GRAPH);
    }

    private void transition(Phase now) {
        if (now != phase || fired) return;
        fired = true;
        if (mode != Mode.SUSPEND) job.disableJitTemplates();
        if (mode != Mode.DISABLE) job.suspend(true);
    }

    public long capacity(GraphRecipe<String> r, long requested) {
        transition(Phase.CAPACITY);
        return Math.min(2, requested);
    }
    public List<OutputObligations.ReturnChoice<String>> returnChoices(GraphRecipe<String> r, long runs) {
        transition(Phase.RETURN);
        return List.of();
    }
    public GraphJobRuntime.Outcome push(GraphRecipe<String> r, long runs, Map<String, Long> inputs) {
        check(!job.suspended() && runs > 0 && runs <= 2, "unfunded push");
        int index = Integer.parseInt(r.id().substring(1));
        check(inputs.equals(Map.of("k" + index, runs)), "wrong escrow");
        accepted[index] += runs;
        transition(Phase.PUSH);
        r.executionOutputs().forEach((key, count) -> check(job.accept(key, count * runs, false) == count * runs, "receipt"));
        return GraphJobRuntime.Outcome.ACCEPTED;
    }
    public long deliver(String key, long amount) {
        check(key.equals("P"), "target");
        delivered += amount;
        return amount;
    }
    public long refund(String key, long amount) {
        check(key.equals("k0"), "seed");
        refunded += amount;
        return amount;
    }

    private void run() {
        var queue = new ArrayDeque<Runnable>();
        check(job.requestJitTemplate(queue::addLast), "submission");
        transition(Phase.QUEUE);
        queue.removeFirst().run();
        if (phase != Phase.QUEUE) check(job.jitOptimizationMetrics().residentBytes() > 0, "template fixture");
        transition(Phase.COMPILED);
        if (!fired) job.tick(this, 0, 1, () -> 0L);
        check(fired, "callback not exercised");
        long retained = job.jitOptimizationMetrics().residentBytes();
        if (mode != Mode.DISABLE) {
            check(job.suspended() && job.tick(this, 1, 8, () -> 0L) == 0, "pause");
            check(!job.requestJitTemplate(queue::addLast) && queue.isEmpty(), "admission during pause");
        }
        if (reload) {
            var before = job;
            job = new GraphJobRuntime<>(before.snapshot());
            before.cancel(); // Clear resources of the detached fixture before testing the restored runtime.
            check(job.suspended() == (mode != Mode.DISABLE), "persisted pause flag");
        }
        job.suspend(false);
        for (int t = 2; t < 2048 && !job.finished(); t++) job.tick(this, t, 8, () -> 0L);
        for (long n : accepted) check(n == 128, "paid tail count " + n);
        check(job.state() == GraphJobRuntime.State.COMPLETED && delivered == 128 && refunded == 3, "ownership on resume");
        check(retained == 0, "resident after transition " + retained);
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
    public static void main(String[] args) {
        var failed = new ArrayList<String>();
        int selected = 0;
        for (var mode : Mode.values()) for (var phase : Phase.values()) for (boolean reload : List.of(false, true)) {
            String id = mode + "/" + phase + "/reload=" + reload;
            if (args.length > 0 && !id.contains(args[0])) continue;
            selected++;
            try {
                new JitPauseLifecycleTest(mode, phase, reload).run();
                System.out.println("PASS " + id);
            } catch (RuntimeException | AssertionError failure) {
                System.out.println("FAIL " + id + " " + failure);
                failed.add(id + " " + failure);
            }
        }
        check(selected != 0, "No matching pause lifecycle case");
        if (!failed.isEmpty()) throw new AssertionError(failed);
    }
}
