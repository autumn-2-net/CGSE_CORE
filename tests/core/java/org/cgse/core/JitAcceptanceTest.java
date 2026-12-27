// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** Timing observations run after the provider's ACCEPTED return and both ledger commits. */
public final class JitAcceptanceTest implements GraphJobRuntime.Adapter<JitAcceptanceTest.Item> {
    private static final class TimingFailure extends RuntimeException {}
    static final class Item {
        final String id;
        Runnable callback;
        boolean fired;
        Item(String id) { this.id = id; }
        public String toString() { return id; }
        public int hashCode() {
            if (!fired && callback != null) for (var frame : Thread.currentThread().getStackTrace()) {
                if (frame.getClassName().equals(JitPoolTiming.class.getName()) &&
                        frame.getMethodName().equals("confirmedKey")) {
                    fired = true;
                    callback.run();
                }
            }
            return id.hashCode();
        }
    }

    private final Item raw = new Item("R"), target = new Item("T");
    private final String mode;
    private final boolean immediate;
    private GraphJobRuntime<Item> job;
    private GraphJobRuntime.Snapshot<Item> observed;
    private int pushes;
    private long delivered;

    private JitAcceptanceTest(String mode) {
        this.mode = mode;
        immediate = !mode.endsWith("Delayed");
    }

    public long capacity(GraphRecipe<Item> recipe, long n) { return n; }
    public GraphJobRuntime.Outcome push(GraphRecipe<Item> recipe, long n, Map<Item, Long> inputs) {
        if (++pushes > 1 || n != 1 || !inputs.equals(Map.of(raw, 1L))) throw new AssertionError("wrong debit");
        if (immediate && job.accept(target, 1, false) != 1) throw new AssertionError("missing synchronous return");
        if (mode.equals("before")) observed = job.snapshot();
        if (mode.startsWith("fault")) target.callback = () -> { throw new TimingFailure(); };
        if (mode.startsWith("save")) target.callback = () -> observed = job.snapshot();
        return GraphJobRuntime.Outcome.ACCEPTED;
    }
    public long deliver(Item key, long n) { delivered += n; return n; }
    public long refund(Item key, long n) { throw new AssertionError("phantom byproduct"); }

    private void run() {
        var r = new GraphRecipe<>("make", "make", List.of(new GraphRecipe.Slot<>(raw, 1)), Map.of(target, 1L));
        var plan = new GraphPlan<>(target, 1, false, new PlanStep.Batch("make", 1), Map.of("make", r),
                Map.of(raw, 1L), Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        PlanVerifier.verifyRuntimeInventory(plan);
        job = new GraphJobRuntime<>(plan, plan.initial(), Map.of(), Map.of(), GraphJobRuntime.Backend.JIT_GRAPH);
        job.intelligentScheduling(true);
        boolean escaped = false;
        try { job.tick(this, 1, 1); } catch (TimingFailure expected) { escaped = true; }
        if (target.fired != (mode.startsWith("save") || mode.startsWith("fault")))
            throw new AssertionError("timing hook");
        var after = job.snapshot();
        var saved = observed != null ? observed : after;
        if (mode.equals("before")) {
            if (saved.state() != GraphJobRuntime.State.NEEDS_ATTENTION || !saved.uncertainInputs().equals(plan.initial()))
                throw new AssertionError("unsafe early commit while push is in progress");
            saved = after;
        }
        if (saved.state() != GraphJobRuntime.State.RUNNING || !saved.uncertainInputs().isEmpty() ||
                !saved.acceptedRuns().equals(plan.patternTimesExact()) || job.dispatches() != 1 ||
                !saved.owned().equals(immediate ? Map.of(target, 1L) : Map.of()) ||
                !saved.expected().equals(immediate ? Map.of() : Map.of(target, 1L)))
            throw new AssertionError("post-accept save still owns a prepared dispatch");
        job = new GraphJobRuntime<>(saved);
        if (!immediate && job.accept(target, 1, false) != 1) throw new AssertionError("wrong delayed credit");
        for (int i = 2; i <= 8 && !job.finished(); i++) job.tick(this, i, 4);
        if (!job.finished() || delivered != 1 || pushes != 1 || escaped)
            throw new AssertionError("timing callback changed acceptance");
    }

    public static void main(String[] args) {
        for (String mode : args.length == 0 ? new String[]{"clean", "cleanDelayed", "before", "save", "saveDelayed",
                "fault", "faultDelayed"} : args) new JitAcceptanceTest(mode).run();
    }
}
