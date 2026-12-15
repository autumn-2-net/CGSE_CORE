// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Shared capacity is a wake hint. Only a fresh preflight can authorize a push. */
public final class JitProviderPoolTest implements GraphJobRuntime.Adapter<String> {
    private enum Hint { SHARED, REBOUND, VETO, FAILED, STALE, UNSUPPORTED }
    private final Hint mode;
    private final Object first = new Object() {
        @Override public int hashCode() { throw new AssertionError("pool identity escaped"); }
        @Override public boolean equals(Object other) { throw new AssertionError("token compared by value"); }
    };
    private final Object second = new Object();
    private final GraphJobRuntime<String> job;
    private int probes, paid;
    private boolean busy, granted;

    private JitProviderPoolTest(Hint mode, int width) {
        this.mode = mode;
        var steps = new ArrayList<PlanStep>();
        var rules = new LinkedHashMap<String, GraphRecipe<String>>();
        for (int i = 0; i < width; i++) {
            String id = "job" + i;
            rules.put(id, new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>("raw", 1)),
                    Map.of("out", 1L, "remainder", 2L)));
            steps.add(new PlanStep.Batch(id, 1));
        }
        var plan = new GraphPlan<>("out", width, false, new PlanStep.Sequence(steps), rules,
                Map.of("raw", (long) width), Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        job = new GraphJobRuntime<>(plan, plan.initial(), Map.of(), Map.of(), GraphJobRuntime.Backend.JIT_GRAPH);
    }

    public static void main(String[] args) {
        for (Hint mode : Hint.values()) new JitProviderPoolTest(mode, 2).completion();
        new JitProviderPoolTest(Hint.SHARED, 512).competition();
        fairness();
        mixed();
        System.out.println("JitProviderPoolTest PASS");
    }

    private static void fairness() {
        var queue = new JitFlowQueue();
        queue.add(0, 1);
        for (int i = 1; i < 128; i++) queue.add(i, 100);
        for (int i = 0; i < 12; i++) {
            check(queue.pollProvider() != 0, "priority never favored a funded lot");
            queue.add(128 + i, 100);
        }
        check(queue.pollProvider() == 0, "oldest binding starved under sustained load");
    }

    private int tick(int tick) {
        return job.tick(this, tick, 1024, () -> 0);
    }

    private void completion() {
        check(tick(0) == 1 && probes == 2, "setup");
        if (mode == Hint.STALE) {
            check(job.held("raw") == 1 && job.waiting("out") == 0 && paid == 1, "stale hint committed");
            return;
        }
        check(job.accept("out", 1, false) == 1 && job.accept("remainder", 1, false) == 1, "partial return");
        check(job.accept("remainder", 1, true) == 1 && tick(1) == 0 && probes == 2, "early wake");
        busy = false;
        check(job.accept("remainder", 1, false) == 1, "final return");
        if (mode == Hint.SHARED) check(tick(2) == 1 && probes == 3, "pool was not released");
        else check(tick(2) == 0 && probes == 2 && tick(5) == 1, "veto or timer ignored " + mode);
        check(paid == 2 && job.held("raw") == 0, "payment");
    }

    private void competition() {
        check(tick(0) == 1 && probes == 512, "initial capacity");
        for (int t = 1; t <= 20; t++) check(tick(t) == 0, "paid on busy");
        check(probes == 516, "busy checks multiplied by number of bindings " + probes);
        for (int i = 1; i <= 512; i++) {
            busy = false;
            check(job.accept("out", 1, false) == 1 && job.accept("remainder", 2, false) == 2, "return");
            check(tick(20 + i) == (i == 512 ? 0 : 1), "empty slot " + i);
        }
        check(paid == 512 && job.expected().isEmpty() && job.held("raw") == 0, "lost shared work");
    }

    private static void mixed() {
        // FIFO receipt accounting does not identify the machine when pools differ.
        var debt = new OutputObligations<String>(Map.of());
        var seen = new ArrayList<Long>();
        var observer = new OutputObligations.ReturnObserver<String>() {
            public void returned(long id, String key, long amount) {}
            public void completed(long owner, Object pool) { seen.add(owner); }
        };
        for (int i = 0; i < 2; i++) {
            long owner = debt.dispatch("r" + i, 1, Map.of("out", 1L), true, List.of());
            debt.confirm(owner, new Object());
        }
        debt.receive("out", 2, 0, observer);
        check(seen.isEmpty(), "mixed providers");
        long owner = debt.dispatch("external", 1, Map.of("out", 1L), true, List.of());
        debt.confirm(owner, new Object());
        debt.addExternal(Map.of("out", 1L));
        debt.receive("out", 2, 0, observer);
        check(seen.isEmpty(), "external contribution");
        owner = debt.dispatch("alone", 1, Map.of("out", 1L), true, List.of());
        debt.confirm(owner, new Object());
        debt.receive("out", 1, 0, observer);
        check(seen.equals(List.of(owner)), "clean round never recovered");
    }

    public long capacity(GraphRecipe<String> recipe, long count) {
        probes++;
        granted = !busy;
        return busy ? 0 : 1;
    }

    public Object providerPool() {
        if (mode == Hint.UNSUPPORTED) return null;
        if (!busy) return first;
        if (mode == Hint.REBOUND) return second;
        if (mode == Hint.FAILED) throw new IllegalStateException("hint unavailable");
        if (mode == Hint.STALE) job.accept("out", 1, false);
        return first;
    }

    public boolean retryOnOutput() { return mode != Hint.VETO; }

    public GraphJobRuntime.Outcome push(GraphRecipe<String> recipe, long n, Map<String, Long> escrow) {
        check(granted && !busy && n == 1 && escrow.equals(Map.of("raw", 1L)), "unapproved push");
        busy = true;
        granted = false;
        paid++;
        return GraphJobRuntime.Outcome.ACCEPTED;
    }

    public long deliver(String key, long n) { return n; }
    public long refund(String key, long n) { return n; }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
