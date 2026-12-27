// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.cgse.core.GraphJobRuntime.Backend;
import org.cgse.core.GraphJobRuntime.Outcome;

/** Overlapping split returns can fill a logical ticket before a single physical lane is free. */
public final class JitSplitRetryTest {
    private static final Map<String, Long> PRODUCTS = Map.of("x", 1L, "y", 1L, "z", 1L, "extra", 1L);

    public static void main(String[] args) {
        for (String last : List.of("y", "z")) {
            overlap(last, false);
            overlap(last, true);
        }
        for (boolean rejection : List.of(false, true)) declined(rejection);
        repeatedDenial();
        severalOutstanding();
        expiredDispatch();
        reload();
        cancel();
        unchangedSingle();
        System.out.println("JitSplitRetryTest PASS");
    }

    private static Host prime() {
        var h = new Host(4, PRODUCTS);
        check(h.tick(0, 2) == 2 && h.probes.equals(List.of(0, 0, 0)), "two occupied lanes");
        // Lane A returns x, y, z at t=1,2,3 and B returns z, x, y.
        // Both return extra at t=1. Per-key FIFO retires A at t=2.
        h.receive("x", 1);
        h.receive("extra", 2);
        h.receive("z", 1);
        check(h.tick(1, 0) == 0 && h.probes.size() == 3, "partial first ticket");
        h.receive("y", 1);
        h.receive("x", 1);
        return h;
    }

    private static void overlap(String last, boolean withheldBudget) {
        var h = prime();
        check(h.tick(2, 0) == 0 && h.job.held("raw") == 2 && h.job.jitRetryMetrics().misses() == 1,
                "FIFO completion granted physical capacity");
        h.receive(last.equals("y") ? "z" : "y", 1);
        check(h.job.accept(last, 1, true) == 1 && h.tick(2, 0) == 0 && h.probes.size() == 4, "simulation or incomplete ticket");
        h.receive(last, 1);
        if (withheldBudget) check(h.tick(3, 2, 0) == 0 && h.probes.size() == 4, "budgetless early probe");
        int due = withheldBudget ? 4 : 3;
        check(h.tick(due, 2) == 2, "lost fresh release " + h.probes);
        check(h.probes.equals(List.of(0, 0, 0, 2, due, due)) && h.job.held("raw") == 0, "unexpected grants " + h.probes);
        check(h.job.jitRetryMetrics().early() == 2 && h.job.jitRetryMetrics().misses() == 1, "probe accounting");
        h.finish(7, 2);
    }

    private static void declined(boolean rejection) {
        var h = prime();
        h.hint = rejection; // false models power denial without a reliable busy signal
        h.reject = rejection;
        check(h.tick(2, rejection ? 1 : 0) == 0 && h.job.held("raw") == 2, "declined handoff debit");
        h.reject = false;
        h.hint = true;
        h.receive("y", 1);
        h.receive("z", 1);
        check(h.tick(3, 2) == 0 && h.tick(4, 2) == 0, "non-busy failure rearmed a ticket");
        check(h.tick(5, 2) == 2 && h.probes.equals(List.of(0, 0, 0, 2, 5, 5)), "original deadline");
        h.finish(6, 2);
    }

    private static void repeatedDenial() {
        var h = new Host(6, PRODUCTS);
        check(h.tick(0, 2) == 2, "initial burst");
        for (int t = 1; t <= 2; t++) {
            h.wave(1);
            check(h.tick(t, 0) == 0 && h.job.held("raw") == 4, "unauthorized push");
        }
        check(h.job.jitRetryMetrics().early() == 2 && h.job.jitRetryMetrics().misses() == 2,
                "too many successive speculative checks");
        check(h.tick(3, 0) == 0 && h.tick(4, 0) == 0, "extra retry");
        check(h.probes.equals(List.of(0, 0, 0, 1, 2)), "early checks continued " + h.probes);
        check(h.tick(5, 2) == 2, "first refusal postponed deadline");
        h.wave(1);
        check(h.tick(6, 0) == 0, "closed");
        h.wave(1);
        for (int t = 7; t < 15; t++) check(h.tick(t, 0) == 0, "closed");
        check(h.tick(15, 2) == 2, "lost normal timer");
        check(h.probes.equals(List.of(0, 0, 0, 1, 2, 5, 5, 5, 10, 15, 15)), "lost cooldown " + h.probes);
        h.finish(16, 2);
    }

    private static void reload() {
        var h = prime();
        h.tick(2, 0);
        h.job = new GraphJobRuntime<>(h.job.snapshot());
        check(h.job.expected().equals(Map.of("y", 1L, "z", 1L)) && h.job.held("raw") == 2, "restored ledger");
        check(h.tick(2, 0) == 0 && h.probes.size() == 5, "restored job must obtain its own grant");
        h.receive("z", 1);
        h.receive("y", 1);
        check(h.tick(3, 2) == 2 && h.job.jitRetryMetrics().early() == 1, "missing restored release");
        h.finish(5, 2);
    }

    private static void severalOutstanding() {
        var h = new Host(6, PRODUCTS);
        check(h.tick(0, 4) == 4, "four occupied lanes");
        for (int t = 1; t <= 4; t++) {
            h.wave(1);
            check(h.tick(t, 0) == 0, "closed lane");
        }
        check(h.probes.equals(List.of(0, 0, 0, 0, 0, 1)), "followed a non-final ticket " + h.probes);
        check(h.tick(5, 2) == 2, "missed the original deadline");
        h.finish(6, 2);
    }

    private static void expiredDispatch() {
        var h = new Host(4, PRODUCTS);
        check(h.tick(0, 2) == 2, "initial burst");
        check(h.tick(5, 0) == 0, "still occupied at the regular retry");
        h.wave(1);
        check(h.tick(6, 0) == 0, "busy after the first owner");
        h.wave(1);
        for (int t = 7; t < 10; t++) check(h.tick(t, 2) == 0, "timer inherited a stale dispatch");
        check(h.tick(10, 2) == 2 && h.probes.equals(List.of(0, 0, 0, 5, 6, 10, 10)), "old retry was displaced");
        h.finish(11, 2);
    }

    private static void cancel() {
        var h = prime();
        h.tick(2, 0);
        h.receive("y", 1);
        h.receive("z", 1);
        h.job.cancel();
        h.tick(3, 2);
        check(h.job.state() == GraphJobRuntime.State.CANCELLED && h.refunds == 10 && h.delivery == 0 &&
                h.probes.size() == 4, "cancelled return became dispatchable");
    }

    private static void unchangedSingle() {
        var h = new Host(4, Map.of("x", 1L));
        h.tick(0, 2);
        h.receive("x", 1);
        h.tick(1, 0);
        h.receive("x", 1);
        for (int t = 2; t < 5; t++) check(h.tick(t, 2) == 0, "single-output cooldown changed");
        check(h.tick(5, 2) == 2 && h.probes.equals(List.of(0, 0, 0, 1, 5, 5)), "normal retry");
        h.finish(6, 2);
    }

    private static final class Host implements GraphJobRuntime.Adapter<String> {
        final int runs;
        final Map<String, Long> outputs;
        final List<Integer> probes = new ArrayList<>();
        GraphJobRuntime<String> job;
        boolean hint = true, reject;
        int tick, slots, accepted;
        long delivery, refunds;

        Host(int runs, Map<String, Long> outputs) {
            this.runs = runs;
            this.outputs = outputs;
            var r = new GraphRecipe<>("p", "p", List.of(new GraphRecipe.Slot<>("raw", 1)), outputs);
            var plan = new GraphPlan<>("x", runs, false, new PlanStep.Batch("p", runs), Map.of("p", r),
                    Map.of("raw", (long) runs), Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
            PlanVerifier.verify(plan);
            job = new GraphJobRuntime<>(plan, plan.initial(), Map.of(), Map.of(), Backend.JIT_GRAPH);
        }

        int tick(int t, int free) { return tick(t, free, 16); }
        int tick(int t, int free, int budget) {
            tick = t;
            slots = free;
            return job.tick(this, t, budget, () -> 0L);
        }
        void receive(String key, long n) { check(job.accept(key, n, false) == n, "bad receipt " + key); }
        void wave(int n) { outputs.keySet().forEach(k -> receive(k, n)); }
        void finish(int t, int remaining) {
            wave(remaining);
            check(tick(t, 0) == 0 && job.state() == GraphJobRuntime.State.COMPLETED &&
                    job.expected().isEmpty() && job.owned().isEmpty(), "incomplete settlement");
            check(delivery == runs && accepted == runs && refunds == (long) runs * (outputs.size() - 1), "conservation");
        }
        public long capacity(GraphRecipe<String> recipe, long requested) {
            probes.add(tick);
            return slots > 0 ? 1 : 0;
        }
        public boolean retryOnOutput() { return hint; }
        public Outcome push(GraphRecipe<String> recipe, long count, Map<String, Long> inputs) {
            check(count == 1 && inputs.equals(Map.of("raw", 1L)) && slots > 0, "unpaid push");
            if (reject) return Outcome.REJECTED;
            slots--;
            accepted++;
            return Outcome.ACCEPTED;
        }
        public long deliver(String key, long amount) {
            check(key.equals("x"), "wrong target");
            delivery += amount;
            return amount;
        }
        public long refund(String key, long amount) { refunds += amount; return amount; }
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
