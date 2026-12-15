// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Deterministic provider checks, including false hints and non-machine receipts. */
public final class JitReturnWakeTest {
    public static void main(String[] args) {
        budgetAndPartialReceipts();
        falseHintsKeepDeadline();
        blockedHandoff();
        timerOnly();
        deferredSupply();
        sharedPool();
        reloadAndCancel();
        System.out.println("JitReturnWakeTest PASS");
    }

    private static void budgetAndPartialReceipts() {
        var h = new Host(single(2, Map.of("out", 2L), Map.of("raw", 2L, "other", 1L)));
        h.job = new GraphJobRuntime<>(h.plan, Map.of("raw", 2L), Map.of("other", 1L),
                Map.of(), GraphJobRuntime.Backend.JIT_GRAPH);
        require(h.tick(0, 8, "a") == 1, "first batch");
        require(h.job.accept("out", 2, true) == 2, "simulate full return");
        h.receive("other", 1);
        h.tick(1, 8, "a");
        h.receive("out", 1);
        h.tick(2, 8, "a");
        h.receive("out", 1);
        h.tick(3, 0, "a");
        require(h.probes.equals(List.of(0, 0)), "unrelated, simulated, partial or zero-budget wake");
        require(h.tick(4, 1, "a") == 1, "drained pool should wake once budget returns");
        h.receive("out", 2);
        h.tick(5, 8);
        require(h.job.finished() && h.delivered == 4 && h.refunded == 1 && h.probes.size() == 3,
                "no stale timer or duplicate dispatch");
    }

    private static void falseHintsKeepDeadline() {
        var h = new Host(single(3));
        for (int start : List.of(0, 5)) {
            require(h.tick(start, 8, "a") == 1, "original retry at " + start);
            h.receive("out", 1);
            for (int t = start + 1; t < start + 5; t++) h.tick(t, 8);
            require(h.job.held("raw") == 2 - start / 5, "blocked capacity cannot spend inventory");
        }
        require(h.tick(10, 8, "a") == 1, "second false wake must not postpone retry");
        // The first early receipt was not a readiness signal. Suppress
        // the next speculative check without moving the five-tick timer.
        require(h.probes.equals(List.of(0, 0, 1, 5, 5, 10)), "unexpected probes " + h.probes);
        require(h.job.jitRetryMetrics().early() == 1 && h.job.jitRetryMetrics().misses() == 1,
                "false wake accounting");
        h.receive("out", 1);
        h.tick(11, 8);
        require(h.job.finished() && h.delivered == 3, "exact delivery");
    }

    private static void blockedHandoff() {
        var h = new Host(single(2));
        h.tick(0, 8, "a");
        h.receive("out", 1);
        h.blockPush = true;
        require(h.tick(1, 8, "a") == 0 && h.job.held("raw") == 1 && h.job.expected().isEmpty(),
                "blocked handoff restores escrow");
        h.blockPush = false;
        require(h.tick(5, 8, "a") == 1 && h.probes.equals(List.of(0, 0, 1, 5)), "blocked wake deadline");
    }

    private static void timerOnly() {
        var noReceipt = new Host(single(2));
        noReceipt.tick(0, 8, "a");
        assertTimer(noReceipt, "no receipt");

        var external = new Host(single(1, Map.of("out", 1L), Map.of("raw", 1L, "out", 1L)));
        external.job = new GraphJobRuntime<>(external.plan, Map.of("raw", 1L), Map.of("out", 1L),
                Map.of(), GraphJobRuntime.Backend.JIT_GRAPH);
        external.tick(0, 8);
        external.receive("out", 1);
        assertTimer(external, "only external supply");

        var multi = new Host(single(2, Map.of("out", 1L, "side", 1L), Map.of("raw", 2L)));
        multi.tick(0, 8, "a");
        multi.receive("out", 1);
        // The side product is still outstanding, so the physical batch is incomplete.
        assertTimer(multi, "partial multi-output receipt");

        var energy = new Host(single(2));
        energy.retryOnOutput = false;
        energy.tick(0, 8, "a");
        energy.receive("out", 1);
        assertTimer(energy, "energy shortage");

        var disabled = new Host(single(2));
        disabled.job.intelligentScheduling(false);
        disabled.tick(0, 8, "a");
        disabled.receive("out", 1);
        assertTimer(disabled, "disabled scheduling");

        var graph = new Host(single(2));
        graph.job = new GraphJobRuntime<>(graph.plan, graph.plan.initial(), Map.of());
        graph.tick(0, 8, "a");
        graph.receive("out", 1);
        assertTimer(graph, "original Graph");
    }

    private static void deferredSupply() {
        var h = new Host(single(3));
        h.job = new GraphJobRuntime<>(h.plan, Map.of("raw", 2L), Map.of(),
                Map.of("raw", BigInteger.ONE), GraphJobRuntime.Backend.JIT_GRAPH);
        require(h.tick(0, 8, "a") == 1, "first funded dispatch");
        h.receive("out", 1);
        require(h.tick(1, 8, "a") == 1 && h.job.jitRetryMetrics().early() == 1, "unambiguous output wake");
        h.receive("out", 1);
        require(h.tick(2, 8, "a") == 0 && h.job.held("raw") == 0, "deferred supply cannot fund dispatch");
        h.receive("raw", 1);
        require(h.tick(3, 8, "a") == 1, "real supply funds last batch");
        h.receive("out", 1);
        h.tick(4, 8);
        require(h.job.finished() && h.delivered == 3 && h.refunded == 0, "deferred settlement");
    }

    private static void assertTimer(Host h, String label) {
        int calls = h.probes.size();
        require(calls > 0 && h.job.reason().equals("WAIT_PROVIDER_OR_ENERGY"), label + " setup");
        for (int t = 1; t < 5; t++) h.tick(t, 8, "a");
        require(h.probes.size() == calls && h.tick(5, 8, "a") == 1, label + " probes " + h.probes);
    }

    private static void sharedPool() {
        var a = recipe("a", Map.of("out", 1L));
        var b = recipe("b", Map.of("out", 1L));
        var steps = new PlanStep.Sequence(List.of(new PlanStep.Batch("a", 2), new PlanStep.Batch("b", 2)));
        var h = new Host(new GraphPlan<>("out", 4, false, steps, Map.of("a", a, "b", b),
                Map.of("raw", 4L), Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0));
        require(h.tick(0, 8, "a", "b") == 2 && h.probes.size() == 4, "two busy providers");
        h.receive("out", 1);
        h.tick(1, 8);
        require(h.probes.size() == 4, "shared pool still has an outstanding unit");
        h.receive("out", 1);
        for (int t = 2; t < 5; t++) h.tick(t, 8);
        require(h.probes.size() <= 5, "one drain cannot wake every producer");
        require(h.tick(5, 1, "a", "b") == 1 && h.tick(6, 1, "a", "b") == 1, "bounded retries");
        h.receive("out", 2);
        h.tick(7, 8);
        require(h.job.finished() && h.delivered == 4 && h.refunded == 0, "shared pool accounting");
    }

    private static void reloadAndCancel() {
        var h = new Host(single(2));
        h.tick(0, 8, "a");
        h.job = new GraphJobRuntime<>(h.job.snapshot());
        require(h.job.waiting("out") == 1 && h.job.held("raw") == 1, "restored physical state");
        h.receive("out", 1);
        require(h.tick(1, 8, "a") == 1, "resume suffix");
        h.receive("out", 1);
        h.tick(2, 8);
        require(h.job.finished() && h.delivered == 2, "exactly once after reload");

        var cancelled = new Host(single(2));
        cancelled.tick(0, 8, "a");
        cancelled.receive("out", 1);
        cancelled.job.cancel();
        cancelled.tick(1, 8, "a");
        require(cancelled.job.state() == GraphJobRuntime.State.CANCELLED && cancelled.refunded == 2 &&
                cancelled.delivered == 0 && cancelled.probes.size() == 2, "cancel before queued wake");
    }

    private static GraphRecipe<String> recipe(String id, Map<String, Long> outputs) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>("raw", 1)), outputs);
    }

    private static GraphPlan<String> single(long runs) {
        return single(runs, Map.of("out", 1L), Map.of("raw", runs));
    }

    private static GraphPlan<String> single(long runs, Map<String, Long> outputs, Map<String, Long> initial) {
        return new GraphPlan<>("out", runs * outputs.get("out"), false, new PlanStep.Batch("a", runs),
                Map.of("a", recipe("a", outputs)), initial, Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
    }

    private static final class Host implements GraphJobRuntime.Adapter<String> {
        final GraphPlan<String> plan;
        GraphJobRuntime<String> job;
        final List<Integer> probes = new ArrayList<>();
        final Set<String> ready = new HashSet<>();
        int now;
        long delivered, refunded;
        boolean retryOnOutput = true, blockPush;

        Host(GraphPlan<String> plan) {
            this.plan = plan;
            job = new GraphJobRuntime<>(plan, plan.initial(), Map.of(), Map.of(), GraphJobRuntime.Backend.JIT_GRAPH);
        }

        int tick(int tick, int budget, String... providers) {
            now = tick;
            ready.clear();
            ready.addAll(List.of(providers));
            int sent = job.tick(this, tick, budget, () -> 0L);
            require(sent <= budget, "dispatch budget");
            return sent;
        }

        void receive(String key, long amount) {
            require(job.accept(key, amount, false) == amount, "unexpected receipt " + key);
        }

        public boolean retryOnOutput() { return retryOnOutput; }

        public long capacity(GraphRecipe<String> recipe, long requested) {
            probes.add(now);
            return ready.contains(recipe.id()) ? 1 : 0;
        }

        public GraphJobRuntime.Outcome push(GraphRecipe<String> recipe, long runs, Map<String, Long> inputs) {
            require(ready.remove(recipe.id()) && runs == 1 && inputs.equals(Map.of("raw", 1L)), "unfunded push");
            return blockPush ? GraphJobRuntime.Outcome.BLOCKED : GraphJobRuntime.Outcome.ACCEPTED;
        }

        public long deliver(String key, long amount) {
            require(key.equals("out"), "wrong target");
            delivered += amount;
            return amount;
        }

        public long refund(String key, long amount) {
            refunded += amount;
            return amount;
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
