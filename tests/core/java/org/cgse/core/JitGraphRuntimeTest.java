// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Exercises the scheduler through the same escrow/receipt path used by AE. */
public final class JitGraphRuntimeTest {
    public static void main(String[] args) {
        prefixAndReceipts();
        shrinkingGrantAndRecovery();
        staleAuthorization();
        oldOrderAndReplan();
        System.out.println("JitGraphRuntimeTest PASS");
    }

    private static void prefixAndReceipts() {
        var use = recipe("use", "a", "b", 1);
        var grow = recipe("grow", "b", "a", 2);
        var spend = recipe("spend", "a", "target", 1);
        var parallel = recipe("parallel", "r", "target", 1);
        var plan = new GraphPlan<>("target", 2, true,
                new PlanStep.Sequence(List.of(new PlanStep.Batch("use", 1), new PlanStep.Batch("grow", 1),
                        new PlanStep.Batch("spend", 1), new PlanStep.Batch("parallel", 1))),
                Map.of("use", use, "grow", grow, "spend", spend, "parallel", parallel),
                Map.of("a", 1L, "r", 1L), Map.of("a", 1L), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        var host = new Host(plan);
        host.block = "use";
        host.tick(0, 8);
        require(host.log.equals(List.of("parallel")) && host.job.held("a") == 1, "protect last seed and run unrelated work");
        host.reload();
        host.block = null;
        host.tick(5, 8);
        require(host.log.equals(List.of("parallel", "use")), "no dispatch against unreceived B");
        require(host.job.accept("b", 1, true) == 1 && host.job.held("b") == 0, "simulation");
        require(host.job.accept("b", 1, false) == 1, "physical return");
        host.tick(6, 8);
        require(host.log.get(2).equals("grow") && host.job.waiting("a") == 2, "wake growth");
        require(host.job.accept("a", 2, false) == 2, "full yield");
        host.tick(7, 8);
        require(host.log.get(3).equals("spend") && host.job.held("a") == 1, "reserve recovered seed");
        host.reload();
        require(host.job.accept("target", 2, false) == 2, "collect both producers");
        host.tick(8, 8);
        require(host.job.finished() && host.delivered == 2 && host.refunded == 1, "settlement");
    }

    private static void shrinkingGrantAndRecovery() {
        var host = new Host(simple());
        host.limit = 2;
        host.synchronous = true;
        host.tick(0, 1);
        require(host.job.held("r") == 3 && host.job.held("p") == 2, "pay exactly the authorized batch");
        require(host.job.snapshot().acceptedRuns().get("make").equals(BigInteger.TWO), "partial acceptance");
        var uncertain = new GraphJobRuntime<>(host.during);
        require(uncertain.backend() == GraphJobRuntime.Backend.JIT_GRAPH &&
                uncertain.state() == GraphJobRuntime.State.NEEDS_ATTENTION && uncertain.tick(host, 1, 2) == 0, "in doubt must not retry");
        host.reload();
        host.tick(2, 8);
        require(host.job.finished() && host.delivered == 5 && host.log.size() == 3, "resume exactly once");
    }

    private static void staleAuthorization() {
        var host = new Host(simple());
        host.pauseInCapacity = true;
        host.tick(0, 3);
        require(host.log.isEmpty() && host.job.held("r") == 5, "changed owner state invalidates capacity");
        host.job.suspend(false);
        host.pauseInCapacity = false;
        host.reject = true;
        host.tick(1, 3);
        require(host.log.size() == 1 && host.job.held("r") == 5 && host.job.expected().isEmpty(), "safe refusal restores escrow");
        host.job.cancel();
        host.reload();
        host.tick(7, 3);
        require(host.job.state() == GraphJobRuntime.State.CANCELLED && host.refunded == 5 && host.log.size() == 1, "cancel on reload");
    }

    private static void oldOrderAndReplan() {
        var plan = simple();
        var legacy = new GraphJobRuntime<>(plan, plan.initial(), Map.of());
        require(new GraphJobRuntime<>(legacy.snapshot()).backend() == GraphJobRuntime.Backend.GRAPH, "old constructor and save");
        var host = new Host(plan);
        var checkpoint = host.job.beginReplan();
        require(host.job.replaceSuffix(checkpoint.epoch(), plan, Map.of(), Map.of()), "replace suffix");
        host.reload();
        host.synchronous = true;
        host.tick(1, 5);
        require(host.delivered == 5 && host.job.finished(), "same backend after replan");
    }

    private static GraphRecipe<String> recipe(String id, String in, String out, long quantity) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(in, 1L, 0)), Map.of(out, quantity));
    }

    private static GraphPlan<String> simple() {
        return new GraphPlan<>("p", 5, false, new PlanStep.Batch("make", 5),
                Map.of("make", recipe("make", "r", "p", 1)), Map.of("r", 5L),
                Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
    }

    private static void require(boolean ok, String detail) {
        if (!ok) throw new AssertionError(detail);
    }

    private static final class Host implements GraphJobRuntime.Adapter<String> {
        GraphJobRuntime<String> job;
        GraphJobRuntime.Snapshot<String> during;
        final List<String> log = new ArrayList<>();
        long limit = Long.MAX_VALUE, delivered, refunded;
        boolean synchronous, pauseInCapacity, reject;
        String block;
        Host(GraphPlan<String> plan) {
            job = new GraphJobRuntime<>(plan, plan.initial(), Map.of(), Map.of(), GraphJobRuntime.Backend.JIT_GRAPH);
        }
        void reload() {
            job = new GraphJobRuntime<>(job.snapshot());
            require(job.backend() == GraphJobRuntime.Backend.JIT_GRAPH, "backend must survive reload");
        }
        void tick(long tick, int budget) { job.tick(this, tick, budget, () -> 0L); }
        public long capacity(GraphRecipe<String> r, long requested) {
            if (pauseInCapacity) job.suspend(true);
            return r.id().equals(block) ? 0 : Math.min(requested, limit);
        }
        public GraphJobRuntime.Outcome push(GraphRecipe<String> r, long runs, Map<String, Long> inputs) {
            require(r.dispatchInputs(runs).equals(inputs) && runs <= limit, "dispatch authority");
            log.add(r.id());
            if (reject) return GraphJobRuntime.Outcome.REJECTED;
            during = job.snapshot();
            require(job.tick(this, 0, 8) == 0, "reentrant dispatch");
            if (synchronous) r.executionOutputs().forEach((key, n) ->
                    require(job.accept(key, n * runs, false) == n * runs, "synchronous receipt"));
            return GraphJobRuntime.Outcome.ACCEPTED;
        }
        public long deliver(String key, long amount) { delivered += amount; return amount; }
        public long refund(String key, long amount) { refunded += amount; return amount; }
    }
}
