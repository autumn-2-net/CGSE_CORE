// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Retired registrations and failed continuation submission must not strand a job or workspace. */
public final class JitRetirementAndFaultTest implements GraphJobRuntime.Adapter<String> {
    private GraphJobRuntime<String> job;
    private long delivered, refunded;
    private static void check(boolean ok, String reason) {
        if (!ok) throw new AssertionError(reason);
    }
    private static GraphRecipe<String> step(String id, String in, String out) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(in, 1)), Map.of(out, 1L));
    }
    private static void queued() {
        var body = new PlanStep.Sequence(List.of(new PlanStep.Batch("a", 1), new PlanStep.Batch("b", 1)));
        var opt = new JitOptimizer<>(Map.of("a", step("a", "x", "y"), "b", step("b", "y", "x")));
        var first = opt.register(body, 0);
        var next = opt.register(body, 0);
        opt.retire(next);
        opt.retire(next);
        check(!opt.idle(), "retired live sibling");
        opt.retire(first);
        check(opt.idle(), "dead registrations keep the virtual clock active");
    }
    private static void funding() {
        var body = new PlanStep.Sequence(List.of(new PlanStep.Batch("a", 1), new PlanStep.Batch("b", 1)));
        var opt = new JitOptimizer<>(Map.of("a", step("a", "x", "y"), "b", step("b", "y", "x")));
        var first = opt.register(body, 4);
        var next = opt.register(body, 4);
        opt.funding = Map.of("x", new JitWideAnalysis.Funding(BigInteger.ONE, BigInteger.TWO));
        opt.retire(first);
        opt.retire(first);
        opt.invalidate();
        check(!opt.funding.isEmpty(), "active sibling lost its static proof inputs");
        opt.retire(next);
        check(opt.funding.isEmpty(), "retired wide regions still pin their exact funding table");
    }
    private static void continuedFailure() {
        var pairs = new ArrayList<PlanStep>();
        for (int i = 0; i < 2048; i++) {
            pairs.add(new PlanStep.Batch("a", 1));
            pairs.add(new PlanStep.Batch("b", 1));
        }
        var opt = new JitOptimizer<>(Map.of("a", step("a", "x", "y"), "b", step("b", "y", "x")));
        var slot = opt.register(new PlanStep.Sequence(pairs), 4);
        var tasks = new ArrayDeque<Runnable>();
        var fault = new LinkageError("continuation service unloaded");
        try {
            check(opt.request(tasks::addLast, 0, true, true, task -> { throw fault; }), "submission");
            try {
                tasks.removeFirst().run();
                throw new AssertionError("swallowed linkage error");
            } catch (LinkageError propagated) {
                check(propagated == fault, "changed error");
            }
            opt.onPoll();
            check(opt.diagnostics().residentBytes() == 0 && opt.metrics().failed() == 1,
                    "dead continuation retained " + opt.diagnostics().residentBytes() + " bytes");
        } finally {
            opt.retire(slot);
        }
    }
    private void idleReceipt() {
        var recipes = new LinkedHashMap<String, GraphRecipe<String>>();
        var blocks = new ArrayList<PlanStep>();
        for (int i = 0; i < 17; i++) {
            String id = "p" + i;
            recipes.put(id, new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>("x" + i, 1)),
                    i == 16 ? Map.of("x0", 1L, "P", 1L) : Map.of("x" + (i + 1), 1L)));
            blocks.add(new PlanStep.Batch(id, 1));
        }
        var plan = new GraphPlan<>("P", 128, true, new PlanStep.Repeat(new PlanStep.Sequence(blocks), 128),
                recipes, Map.of("x0", 128L), Map.of("x0", 128L), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        job = new GraphJobRuntime<>(plan, plan.initial(), Map.of(), Map.of(), GraphJobRuntime.Backend.JIT_GRAPH);
        int tick = 0;
        // Async optimization is disabled. Every real token comes back immediately except the final product.
        for (; tick < 128 && !job.pendingRuns().isEmpty(); tick++) job.tick(this, tick, 64, () -> 0L);
        check(job.pendingRuns().isEmpty() && job.expected().equals(Map.of("P", 128L)), "receipt fixture");
        job.tick(this, tick, 64, () -> 0L);
        long skipped = job.skipIdleTicks(tick, tick + 1001L);
        check(job.accept("P", 128L, false) == 128L, "receipt");
        job.tick(this, tick + 1001L, 64, () -> 0L);
        check(job.state() == GraphJobRuntime.State.COMPLETED && delivered == 128 && refunded == 128, "settlement");
        check(skipped == 1000, "silent callback interval skipped " + skipped + "/1000");
    }
    public long capacity(GraphRecipe<String> recipe, long requested) { return requested; }
    public GraphJobRuntime.Outcome push(GraphRecipe<String> recipe, long runs, Map<String, Long> inputs) {
        recipe.executionOutputs().forEach((key, n) -> {
            if (!key.equals("P")) check(job.accept(key, runs * n, false) == runs * n, "receipt");
        });
        return GraphJobRuntime.Outcome.ACCEPTED;
    }
    public long deliver(String key, long n) { check(key.equals("P"), "target"); delivered += n; return n; }
    public long refund(String key, long n) { check(key.equals("x0"), "seed"); refunded += n; return n; }
    private static void test(List<String> failures, String id, Runnable run) {
        try {
            run.run();
            System.out.println("PASS " + id);
        } catch (RuntimeException | AssertionError failure) {
            System.out.println("FAIL " + id + " " + failure);
            failures.add(id + " " + failure);
        }
    }
    public static void main(String[] args) {
        var failed = new ArrayList<String>();
        test(failed, "retired-queue", JitRetirementAndFaultTest::queued);
        test(failed, "funding", JitRetirementAndFaultTest::funding);
        test(failed, "continuation", JitRetirementAndFaultTest::continuedFailure);
        test(failed, "idle-receipt", () -> new JitRetirementAndFaultTest().idleReceipt());
        if (!failed.isEmpty()) throw new AssertionError(failed);
    }
}
