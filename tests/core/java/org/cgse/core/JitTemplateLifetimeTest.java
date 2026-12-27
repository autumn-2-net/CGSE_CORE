// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.RejectedExecutionException;

/** All callbacks run on one deterministic owner queue. No clock or GC assertions. */
public final class JitTemplateLifetimeTest implements GraphJobRuntime.Adapter<String> {
    private enum Fault { CAPACITY, RETURN, PUSH, CANCEL }
    private final Fault fault;
    private JitTemplateLifetimeTest(Fault fault) { this.fault = fault; }

    private static GraphPlan<String> ring() {
        var rules = new LinkedHashMap<String, GraphRecipe<String>>();
        var blocks = new ArrayList<PlanStep>();
        for (int i = 0; i < 17; i++) {
            String id = "turn" + i;
            rules.put(id, new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>("k" + i, 1)),
                    i == 16 ? Map.of("k0", 1L, "P", 1L) : Map.of("k" + (i + 1), 1L)));
            blocks.add(new PlanStep.Batch(id, 1));
        }
        return new GraphPlan<>("P", 128L, true, new PlanStep.Repeat(new PlanStep.Sequence(blocks), 128L),
                rules, Map.of("k0", 1L), Map.of("k0", 1L), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
    }

    private static void check(boolean ok, String detail) {
        if (!ok) throw new AssertionError(detail);
    }

    public long capacity(GraphRecipe<String> recipe, long requested) {
        if (fault == Fault.CAPACITY) throw new IllegalStateException("provider closed");
        return requested;
    }
    public List<OutputObligations.ReturnChoice<String>> returnChoices(GraphRecipe<String> recipe, long runs) {
        if (fault == Fault.RETURN) throw new IllegalStateException("contract failed");
        return List.of();
    }
    public GraphJobRuntime.Outcome push(GraphRecipe<String> recipe, long runs, Map<String, Long> inputs) {
        if (fault == Fault.PUSH) return GraphJobRuntime.Outcome.IN_DOUBT;
        return GraphJobRuntime.Outcome.REJECTED;
    }
    public long deliver(String key, long n) { return n; }
    public long refund(String key, long n) { return n; }

    private void terminal() {
        var plan = ring();
        var job = new GraphJobRuntime<>(plan, plan.initial(), Map.of(), Map.of(), GraphJobRuntime.Backend.JIT_GRAPH);
        var queue = new ArrayDeque<Runnable>();
        check(job.requestJitTemplate(queue::addLast), "template requested");
        queue.removeFirst().run();
        check(job.jitOptimizationMetrics().residentBytes() > 0, "fixture lacks a resident certificate");
        if (fault == Fault.CANCEL) job.cancel();
        else {
            job.tick(this, 0, 2, () -> 0L);
            check(job.state() == GraphJobRuntime.State.NEEDS_ATTENTION, "fault was not handled " + job.state());
        }
        check(!job.requestJitTemplate(queue::addLast), "work submitted for terminal job");
        long retained = job.jitOptimizationMetrics().residentBytes();
        job.cancel();
        check(retained == 0, "unreachable optimizer held " + retained + " bytes until explicit cancellation");
    }

    private static void nestedSubmission(boolean rejection) {
        var plan = ring();
        var optimizer = new JitOptimizer<>(plan.recipes());
        var body = (PlanStep.Sequence) ((PlanStep.Repeat) plan.steps()).body();
        var slot = optimizer.register(body, 0);
        var oldQueue = new ArrayDeque<Runnable>();
        var liveQueue = new ArrayDeque<Runnable>();
        try {
            optimizer.request(task -> {
                optimizer.invalidate();
                check(optimizer.request(liveQueue::addLast, 1, true, true, null), "new generation submit");
                if (rejection) throw new RejectedExecutionException("owner queue replaced");
                oldQueue.addLast(task);
            }, 0, true, true, null);
            liveQueue.removeFirst().run();
            optimizer.onPoll();
            check(slot.program != null, "submission lost after executor reentry");
            var program = slot.program;
            oldQueue.forEach(Runnable::run);
            optimizer.onPoll();
            check(slot.program == program && optimizer.metrics().installed() == 1, "old callback clobbered current program");
            check(!optimizer.request(liveQueue::addLast, 10, true, true, null), "already installed program rescheduled");
        } finally {
            optimizer.retire(slot);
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
        var failed = new ArrayList<String>();
        for (var f : Fault.values()) test(failed, f.name(), () -> new JitTemplateLifetimeTest(f).terminal());
        test(failed, "accepted-reentry", () -> nestedSubmission(false));
        test(failed, "rejected-reentry", () -> nestedSubmission(true));
        if (!failed.isEmpty()) throw new AssertionError(failed);
    }
}
