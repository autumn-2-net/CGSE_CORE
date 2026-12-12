// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;

/** Control worker completion relative to the owner tick without timing assumptions. */
public final class JitAsyncExecutionTest implements GraphJobRuntime.Adapter<String> {
    private final Thread owner = Thread.currentThread();
    private final Map<String, BigInteger> accepted = new LinkedHashMap<>();
    private final GraphJobRuntime<String> job;
    private long tick, delivered, refunded;
    private boolean shrunk;

    public static void main(String[] args) throws Exception {
        var worker = Executors.newSingleThreadExecutor();
        try {
            var early = new JitAsyncExecutionTest(128);
            early.compile(worker, () -> {});
            early.finish();
            check(early.shrunk, "provider grant never reduced a batch");

            var late = new JitAsyncExecutionTest(2);
            late.compile(worker, () -> {
                late.step(1);
                check(late.job.dispatches() == 1 && late.job.jitTemplateMetrics().installed() == 0,
                        "first payment must proceed before the worker completes");
            });
            late.finish();
            for (var host : List.of(early, late)) {
                var metrics = host.job.jitTemplateMetrics();
                check(metrics.submitted() == 1 && metrics.installed() == 1 && metrics.applied() > 0 &&
                        metrics.failed() == 0, "worker result did not reach dispatch: " + metrics);
            }

            var rejected = new JitAsyncExecutionTest(2);
            check(!rejected.job.requestJitTemplate(task -> { throw new RejectedExecutionException(); }), "queue full");
            rejected.finish();
            check(rejected.job.jitTemplateMetrics().rejected() == 1, "unreported queue rejection");

            var disabled = new JitAsyncExecutionTest(2);
            disabled.compile(worker, () -> {});
            disabled.job.disableJitTemplates();
            disabled.finish();

            var cancelled = new JitAsyncExecutionTest(2);
            cancelled.compile(worker, cancelled.job::cancel);
            cancelled.step(8);
            check(cancelled.job.state() == GraphJobRuntime.State.CANCELLED && cancelled.accepted.isEmpty() &&
                    cancelled.refunded == 2 && cancelled.delivered == 0, "cancelled order ownership");

            var replaced = new JitAsyncExecutionTest(2);
            replaced.compile(worker, () -> {
                var checkpoint = replaced.job.beginReplan();
                check(replaced.job.replaceSuffix(checkpoint.epoch(), cycle("new", 2), Map.of(), Map.of()),
                        "replacement refused");
            });
            replaced.finish();
            for (var host : List.of(rejected, disabled, cancelled, replaced)) {
                var metrics = host.job.jitTemplateMetrics();
                check(metrics.installed() == 0 && metrics.applied() == 0, "unexpected template: " + metrics);
            }
        } finally {
            worker.shutdownNow();
        }
        System.out.println("JitAsyncExecutionTest PASS");
    }

    private JitAsyncExecutionTest(long stock) {
        var plan = cycle("old", stock);
        job = new GraphJobRuntime<>(plan, plan.initial(), Map.of(), Map.of(), GraphJobRuntime.Backend.JIT_GRAPH);
    }

    private static GraphPlan<String> cycle(String binding, long stock) {
        var recipes = new LinkedHashMap<String, GraphRecipe<String>>();
        var steps = new ArrayList<PlanStep>();
        for (int i = 0; i < 17; i++) {
            String id = binding + i;
            recipes.put(id, new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>("k" + i, 1)),
                    i == 16 ? Map.of("k0", 1L, "out", 1L) : Map.of("k" + (i + 1), 1L)));
            steps.add(new PlanStep.Batch(id, 1));
        }
        return new GraphPlan<>("out", 128, true, new PlanStep.Repeat(new PlanStep.Sequence(steps), 128),
                recipes, Map.of("k0", stock), Map.of("k0", stock), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
    }

    private void compile(ExecutorService worker, Runnable beforeCompile) throws Exception {
        var release = new CountDownLatch(1);
        var tasks = new ArrayList<Future<Thread>>();
        try {
            check(job.requestJitTemplate(task -> tasks.add(worker.submit(() -> {
                release.await();
                task.run();
                return Thread.currentThread();
            }))), "no worker request");
            beforeCompile.run();
        } finally {
            release.countDown();
        }
        check(tasks.size() == 1 && tasks.get(0).get() != owner, "expected one background task");
        check(job.jitTemplateMetrics().installed() == 0, "worker mutated live scheduling state");
    }

    private void step(int budget) { job.tick(this, tick++, budget, () -> 0L); }

    private void finish() {
        while (!job.finished() && tick < 1000) step(8);
        check(job.state() == GraphJobRuntime.State.COMPLETED && accepted.equals(job.plan().patternTimesExact()),
                "incorrect accepted counts");
        check(delivered == 128 && refunded == job.plan().seeds().get("k0"), "target or seed imbalance");
    }

    public long capacity(GraphRecipe<String> recipe, long requested) {
        check(Thread.currentThread() == owner, "background preflight");
        shrunk |= requested > 13;
        return Math.min(requested, 13);
    }

    public GraphJobRuntime.Outcome push(GraphRecipe<String> recipe, long runs, Map<String, Long> inputs) {
        check(Thread.currentThread() == owner && runs <= 13 && inputs.equals(recipe.dispatchInputs(runs)), "invalid payment");
        accepted.merge(recipe.id(), BigInteger.valueOf(runs), BigInteger::add);
        recipe.executionOutputs().forEach((key, n) -> check(job.accept(key, runs * n, false) == runs * n, "receipt"));
        return GraphJobRuntime.Outcome.ACCEPTED;
    }

    public long deliver(String key, long amount) { check(key.equals("out"), "target"); delivered += amount; return amount; }
    public long refund(String key, long amount) { check(key.equals("k0"), "seed"); refunded += amount; return amount; }
    private static void check(boolean ok, String detail) { if (!ok) throw new AssertionError(detail); }
}
