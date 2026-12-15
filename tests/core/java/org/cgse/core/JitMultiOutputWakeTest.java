// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.cgse.core.GraphJobRuntime.Backend;
import org.cgse.core.GraphJobRuntime.Outcome;

/** One completed output owner may request one new grant, regardless of the order of its keys. */
public final class JitMultiOutputWakeTest {
    private static final Map<String, Long> PRODUCTS = Map.of("out", 2L, "side", 2L);

    public static void main(String[] args) {
        for (String first : PRODUCTS.keySet()) {
            String last = first.equals("out") ? "side" : "out";
            split(first, last);
            overlapping(first, last);
        }
        reload();
        rejection();
        ambiguous();
        timerOnly();
        System.out.println("JitMultiOutputWakeTest PASS");
    }

    private static void split(String first, String last) {
        var h = new Host(2);
        check(h.tick(0, 1) == 1 && h.probes.equals(List.of(0, 0)), "first push and busy probe");
        h.receive(first, 2);
        check(h.job.accept(last, 2, true) == 2 && h.tick(1, 1) == 0, "simulated completion");
        h.receive(last, 1);
        check(h.tick(2, 1) == 0 && h.probes.size() == 2 && h.job.held("raw") == 1, "partial completion");
        h.receive(last, 1);
        check(h.job.tick(h, 3, 0, () -> 0) == 0 && h.probes.size() == 2, "zero budget");
        check(h.tick(4, 1) == 1 && h.job.jitRetryMetrics().early() == 1, "missing final-key wake " + last);
        h.finish(5);
        check(h.probes.equals(List.of(0, 0, 4)), "stale timer");
    }

    private static void overlapping(String first, String last) {
        var h = new Host(4);
        check(h.tick(0, 2, 2) == 2, "two granted flights");
        // Registration sees different FIFO heads. Only the older ticket is waiting for last alone.
        h.receive(first, 2);
        check(h.tick(1, 0) == 0, "busy with two owners");
        h.receive(last, 2);
        check(h.tick(2, 1) == 1 && h.job.waiting(first) == 4, "oldest dispatch did not wake");
        h.receive(first, 4);
        check(h.tick(3, 1) == 0, "one key crossed two owners");
        h.receive(last, 4);
        check(h.tick(4, 1) == 1 && h.job.jitRetryMetrics().early() == 2, "coalesced final key");
        h.finish(5);
        check(h.probes.equals(List.of(0, 0, 1, 2, 2, 4)), "unexpected probes " + h.probes);
    }

    private static void reload() {
        var h = new Host(2);
        h.tick(0, 1);
        h.receive("out", 2);
        h.job = new GraphJobRuntime<>(h.job.snapshot());
        check(h.tick(1, 0) == 0 && h.job.waiting("side") == 2, "missing restored obligation");
        h.receive("side", 2);
        check(h.tick(2, 1) == 1 && h.job.jitRetryMetrics().early() == 1, "re-arm incomplete ticket");
        h.finish(3);
    }

    private static void rejection() {
        var h = new Host(2);
        h.tick(0, 1);
        h.receive("side", 2);
        h.receive("out", 2);
        h.reject = true;
        check(h.tick(2, 1) == 0 && h.job.held("raw") == 1 && h.job.expected().isEmpty() &&
                h.job.jitRetryMetrics().misses() == 1, "rejected early push leaked escrow");
        h.reject = false;
        check(h.tick(4, 1) == 0 && h.tick(5, 1) == 1, "original retry deadline");
        h.finish(6);
        check(h.probes.equals(List.of(0, 0, 2, 5)), "duplicate wake on rejected owner");
    }

    private static void timerOnly() {
        for (String reason : List.of("host", "external", "choice", "shared")) {
            var h = new Host(2, reason);
            check(h.tick(0, 1) == 1, reason + " setup");
            h.receive("out", 2);
            h.receive("side", reason.equals("external") ? 3 : 2);
            int before = h.probes.size();
            for (int i = 1; i < 5; i++) check(h.tick(i, 0) == 0, reason + " premature push");
            check(h.probes.size() == before && h.job.jitRetryMetrics().early() == 0, reason + " premature probe");
            check(h.tick(5, 1) == 1, reason + " lost timer");
            if (reason.equals("shared")) {
                check(h.tick(10, 1) == 1, "second producer");
                h.receive("side", 1);
            }
            h.finish(11);
        }
    }

    private static void ambiguous() {
        var h = new Host(2, "uncertain");
        check(h.tick(0, 1) == 0 && h.job.state() == GraphJobRuntime.State.NEEDS_ATTENTION, "ambiguous handoff");
        h.job = new GraphJobRuntime<>(h.job.snapshot());
        h.receive("out", 2);
        h.receive("side", 2);
        check(h.tick(1, 1) == 0 && h.tick(5, 1) == 0 && h.probes.size() == 1 && h.job.committedRuns().isEmpty(),
                "uncertain dispatch was retried");
    }

    private static final class Host implements GraphJobRuntime.Adapter<String> {
        GraphJobRuntime<String> job;
        final String mode;
        final List<Integer> probes = new ArrayList<>();
        int now, free;
        boolean reject;
        long delivered, refunded;

        Host(int runs) { this(runs, "normal"); }

        Host(int runs, String mode) {
            this.mode = mode;
            boolean shared = mode.equals("shared"), external = mode.equals("external");
            var a = new GraphRecipe<>("a", "a", List.of(new GraphRecipe.Slot<>("raw", 1)), PRODUCTS);
            var b = new GraphRecipe<>("b", "b", List.of(), Map.of("side", 1L));
            var batch = new PlanStep.Batch("a", runs);
            PlanStep steps = shared ? new PlanStep.Sequence(List.of(batch, new PlanStep.Batch("b", 1))) : batch;
            var stock = Map.of("raw", (long) runs);
            var plan = new GraphPlan<>("out", 2L * runs, false, steps, shared ? Map.of("a", a, "b", b) : Map.of("a", a),
                    external ? Map.of("raw", (long) runs, "side", 1L) : stock, Map.of(), Map.of(),
                    GraphPlan.Result.FEASIBLE, 0, 0);
            job = new GraphJobRuntime<>(plan, stock, external ? Map.of("side", 1L) : Map.of(), Map.of(), Backend.JIT_GRAPH);
        }

        int tick(int tick, int slots) { return tick(tick, slots, 8); }

        int tick(int tick, int slots, int budget) {
            now = tick;
            free = slots;
            return job.tick(this, tick, budget, () -> 0L);
        }

        void receive(String key, long amount) {
            check(job.accept(key, amount, false) == amount, "unexpected receipt " + key);
        }

        void finish(int tick) {
            receive("out", 2);
            receive("side", 2);
            int extra = mode.equals("external") || mode.equals("shared") ? 1 : 0;
            check(tick(tick, 1) == 0 && job.finished() && job.expected().isEmpty() && job.owned().isEmpty() &&
                    delivered == job.plan().amount() && refunded == delivered + extra &&
                    job.committedRuns().equals(job.plan().patternTimes()), "settlement");
        }

        public long capacity(GraphRecipe<String> recipe, long requested) {
            if (!recipe.id().equals("a")) return now >= 10 ? 1 : 0;
            probes.add(now);
            return free > 0 ? 1 : 0;
        }

        public boolean retryOnOutput() { return !mode.equals("host"); }

        public List<OutputObligations.ReturnChoice<String>> returnChoices(GraphRecipe<String> recipe, long runs) {
            return mode.equals("choice") ? List.of(new OutputObligations.ReturnChoice<>(
                    0, "side", Set.of("side", "other"), 2)) : List.of();
        }

        public Outcome push(GraphRecipe<String> recipe, long runs, Map<String, Long> inputs) {
            check(--free >= 0 && runs == 1 && inputs.equals(recipe.inputs()), "invalid physical push");
            if (mode.equals("uncertain")) return Outcome.IN_DOUBT;
            return reject ? Outcome.REJECTED : Outcome.ACCEPTED;
        }

        public long deliver(String key, long amount) { delivered += amount; return amount; }
        public long refund(String key, long amount) { refunded += amount; return amount; }
    }

    private static void check(boolean ok, String message) { if (!ok) throw new AssertionError(message); }
}
