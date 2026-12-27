// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.cgse.core.GraphJobRuntime.Backend;
import org.cgse.core.GraphJobRuntime.Outcome;

/** A paid dispatch can discharge all of its own credits inside the provider callback. */
public final class JitInlineRetryTest {
    private static final Map<String, Long> SINGLE = Map.of("out", 1L);
    private static final Map<String, Long> SPLIT = Map.of("out", 1L, "side", 2L);
    private enum Response { NOW, SIMULATE, PART, REFUSE, UNCERTAIN }

    public static void main(String[] args) {
        complete(SINGLE, 1);
        complete(SPLIT, 2);
        withheld();
        slow();
        cooldown();
        rejected();
        partial();
        simulated();
        veto();
        olderOwner();
        sameTickMixed();
        bindings();
        parallel();
        reload();
        lifecycle();
        System.out.println("JitInlineRetryTest PASS");
    }

    private static void complete(Map<String, Long> outputs, int width) {
        var h = new Host(width * 2, outputs);
        check(h.tick(0, width) == width && h.job.expected().isEmpty(), "missing inline payment");
        check(h.tick(0, 0) == 0 && h.probes.size() == width + 1, "same-tick recheck");
        check(h.tick(1, width) == width, "missed inline release " + h.probes);
        check(h.job.jitRetryMetrics().early() == 1 && h.job.jitRetryMetrics().misses() == 0, "one release per burst");
        h.verify();
    }

    private static void withheld() {
        var h = new Host(2, SINGLE);
        h.tick(0, 1);
        check(h.job.skipIdleTicks(0, 7) == 0, "virtual clock skipped release");
        check(h.tick(1, 1, 0) == 0 && h.probes.equals(List.of(0, 0)), "no dispatch allowance");
        check(h.tick(4, 1) == 1 && h.probes.equals(List.of(0, 0, 4)), "late first service opportunity");
        h.verify();
        h = new Host(2, SINGLE);
        h.tick(0, 1);
        check(h.tick(5, 1) == 1 && h.job.jitRetryMetrics().early() == 0, "expired hint displaced timer");
        h.verify();
    }

    private static void slow() {
        var h = new Host(2, SINGLE);
        h.tick(0, 1);
        for (int t = 1; t < 20; t++) check(h.tick(t, 0) == 0, "phantom slot");
        check(h.tick(20, 1) == 1 && h.probes.equals(List.of(0, 0, 1, 5, 10, 15, 20)), "deadline drift " + h.probes);
        check(h.job.jitRetryMetrics().early() == 1 && h.job.jitRetryMetrics().misses() == 1, "false signal accounting");
        h.verify();
    }

    private static void cooldown() {
        var h = new Host(3, SINGLE);
        h.tick(0, 1);
        check(h.tick(1, 0) == 0 && h.tick(5, 1) == 1, "normal retry");
        for (int t = 6; t < 10; t++) check(h.tick(t, 1) == 0, "false signal bypassed cooldown");
        check(h.tick(10, 1) == 1 && h.probes.equals(List.of(0, 0, 1, 5, 5, 10)), "throttled timer");
        h.verify();
    }

    private static void rejected() {
        var h = new Host(2, SINGLE);
        h.tick(0, 1);
        h.response = Response.REFUSE;
        check(h.tick(1, 1) == 0 && h.job.held("raw") == 1 && h.job.expected().isEmpty(), "rejection lost escrow");
        h.response = Response.NOW;
        for (int t = 2; t < 5; t++) check(h.tick(t, 1) == 0, "rejection minted release");
        check(h.tick(5, 1) == 1 && h.probes.equals(List.of(0, 0, 1, 5)), "original deadline after rejection");
        h.verify();
        h = new Host(2, SINGLE);
        h.response = Response.UNCERTAIN;
        h.tick(0, 1);
        h.tick(1, 1);
        check(h.job.state() == GraphJobRuntime.State.NEEDS_ATTENTION && h.probes.size() == 1,
                "receipt followed by rejection was retried");
    }

    private static void partial() {
        var h = new Host(2, SPLIT);
        h.response = Response.PART;
        h.tick(0, 1);
        check(h.job.expected().equals(Map.of("side", 1L)), "partial ledger");
        check(h.tick(1, 1) == 0 && h.probes.size() == 2, "premature split release");
        h.receive("side", 1);
        h.response = Response.NOW;
        check(h.tick(2, 1) == 1 && h.probes.equals(List.of(0, 0, 2)), "lost actual split release");
        h.verify();
    }

    private static void simulated() {
        var h = new Host(2, SINGLE);
        h.response = Response.SIMULATE;
        h.tick(0, 1);
        check(h.tick(1, 1) == 0 && h.probes.size() == 2 && h.job.waiting("out") == 1, "simulation counted as receipt");
        h.receive("out", 1);
        h.response = Response.NOW;
        check(h.tick(2, 1) == 1, "actual receipt");
        h.verify();
    }

    private static void veto() {
        for (int mode = 0; mode < 3; mode++) {
            var h = new Host(2, SINGLE);
            h.veto = mode == 0;
            h.fault = mode == 1;
            if (mode == 2) h.job.intelligentScheduling(false);
            h.tick(0, 1);
            h.fault = h.veto = false;
            check(h.tick(1, 1) == 0 && h.tick(5, 1) == 1 && h.probes.equals(List.of(0, 0, 5)), "host veto ignored");
            h.verify();
        }
    }

    private static void olderOwner() {
        var h = new Host(3, SINGLE);
        h.response = Response.SIMULATE;
        h.tick(0, 1, 1);
        h.response = Response.NOW;
        h.tick(0, 1);
        check(h.job.waiting("out") == 1 && h.tick(1, 1) == 0, "older return credited next owner");
        h.receive("out", 1);
        check(h.tick(2, 1) == 1 && h.probes.equals(List.of(0, 0, 0, 2)), "older owner wake");
        h.verify();
    }

    private static void sameTickMixed() {
        var h = new Host(3, SINGLE);
        h.tick(0, 1, 1);
        h.response = Response.SIMULATE;
        h.tick(0, 1);
        check(h.job.waiting("out") == 1 && h.tick(1, 1) == 0, "earlier signal overrode next batch");
        h.receive("out", 1);
        h.response = Response.NOW;
        check(h.tick(2, 1) == 1 && h.probes.equals(List.of(0, 0, 0, 2)), "live batch wake");
        h.verify();
    }

    private static Object token() {
        return new Object() {
            @Override public int hashCode() { throw new AssertionError("token hash"); }
            @Override public boolean equals(Object other) { throw new AssertionError("token equality"); }
        };
    }

    private static void bindings() {
        var h = new Host(2, SINGLE);
        h.granted = h.busy = token();
        h.tick(0, 1);
        check(h.tick(1, 1) == 1 && h.probes.equals(List.of(0, 0, 1)), "shared release");
        h.verify();
        h = new Host(2, SINGLE);
        h.granted = token();  // Some direct providers only expose a token while granting.
        h.tick(0, 1);
        check(h.tick(1, 1) == 1 && h.probes.equals(List.of(0, 0, 1)), "same recipe busy");
        h.verify();
        h = new Host(2, SINGLE);
        h.granted = token();
        h.busy = token();
        h.tick(0, 1);
        check(h.tick(1, 1) == 0 && h.tick(5, 1) == 1 && h.probes.equals(List.of(0, 0, 5)), "rebound token");
        h.verify();
    }

    private static void parallel() {
        var h = new Host(4, SPLIT);
        h.granted = h.busy = token();
        check(h.tick(0, 2) == 2 && h.tick(1, 1) == 0, "speculated on parallel slots");
        check(h.tick(5, 1) == 1 && h.tick(6, 1) == 0, "forgot concurrent grants");
        check(h.tick(10, 1) == 1 && h.probes.equals(List.of(0, 0, 0, 5, 5, 10)), "parallel deadline");
        h.verify();
    }

    private static void reload() {
        var h = new Host(2, SPLIT);
        h.tick(0, 1);
        h.job = new GraphJobRuntime<>(h.job.snapshot());
        check(h.job.held("raw") == 1 && h.job.held("side") == 2 && h.job.expected().isEmpty(), "load inventory");
        check(h.tick(1, 0) == 0 && h.tick(2, 1) == 0, "reload retained speculative capacity");
        check(h.tick(6, 1) == 1 && h.probes.equals(List.of(0, 0, 1, 6)), "new timer after reload");
        h.verify();
    }

    private static void lifecycle() {
        var h = new Host(2, SINGLE);
        h.tick(0, 1);
        h.job.cancel();
        h.tick(1, 1);
        check(h.job.state() == GraphJobRuntime.State.CANCELLED && h.delivered == 0 && h.refunded == 2 &&
                h.probes.equals(List.of(0, 0)), "cancelled release still runnable");
    }

    private static final class Host implements GraphJobRuntime.Adapter<String> {
        final int runs;
        final Map<String, Long> outputs;
        final List<Integer> probes = new ArrayList<>();
        GraphJobRuntime<String> job;
        int now, slots, accepted;
        long delivered, refunded;
        boolean fault, veto;
        Object granted, busy;
        Response response = Response.NOW;

        Host(int runs, Map<String, Long> outputs) {
            this.runs = runs;
            this.outputs = outputs;
            var recipe = new GraphRecipe<>("P", "P", List.of(new GraphRecipe.Slot<>("raw", 1)), outputs);
            var plan = new GraphPlan<>("out", runs, false, new PlanStep.Batch("P", runs), Map.of("P", recipe),
                    Map.of("raw", (long) runs), Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
            PlanVerifier.verify(plan);
            job = new GraphJobRuntime<>(plan, plan.initial(), Map.of(), Map.of(), Backend.JIT_GRAPH);
        }
        int tick(int time, int free) { return tick(time, free, 16); }
        int tick(int time, int free, int allowance) {
            now = time;
            slots = free;
            return job.tick(this, now, allowance, () -> 0L);
        }
        public long capacity(GraphRecipe<String> recipe, long requested) {
            probes.add(now);
            return slots > 0 ? 1 : 0;
        }
        public Object providerPool() { return slots == 0 ? busy : granted; }
        public boolean retryOnOutput() {
            if (fault) throw new IllegalStateException("unavailable");
            return !veto;
        }
        public Outcome push(GraphRecipe<String> recipe, long count, Map<String, Long> inputs) {
            check(count == 1 && slots > 0 && inputs.equals(Map.of("raw", 1L)), "unpaid handoff");
            if (response == Response.REFUSE) return Outcome.REJECTED;
            accepted++;
            slots--;
            for (var e : outputs.entrySet()) {
                check(job.accept(e.getKey(), e.getValue(), true) == e.getValue(), "missing prepared owner");
                if (response != Response.SIMULATE)
                    receive(e.getKey(), response == Response.PART && e.getKey().equals("side") ? 1 : e.getValue());
            }
            return response == Response.UNCERTAIN ? Outcome.REJECTED : Outcome.ACCEPTED;
        }
        void receive(String k, long n) { check(job.accept(k, n, false) == n, "lost actual units"); }
        public long deliver(String key, long n) { check(key.equals("out"), "target"); delivered += n; return n; }
        public long refund(String key, long n) { refunded += n; return n; }
        void verify() {
            check(job.state() == GraphJobRuntime.State.COMPLETED && accepted == runs && delivered == runs &&
                    refunded == runs * outputs.getOrDefault("side", 0L) && job.owned().isEmpty() && job.expected().isEmpty(),
                    "settlement " + job.state() + " " + probes);
        }
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
