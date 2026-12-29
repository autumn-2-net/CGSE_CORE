// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Owner-controlled worker barriers. No assertion depends on the duration of a slice. */
public final class JitOptimizerConcurrencyTest implements GraphJobRuntime.Adapter<String> {
    private static final int WIDTH = 65;
    private static final int TURNS = 4;
    private static final PlanStep ROOT = new PlanStep.Sequence(List.of(ring("a"), ring("b")));
    private static final Map<String, Long> SEEDS = Map.of("a0", 4L, "b0", 4L, "aTool", 4L, "bTool", 4L);

    private final Thread owner = Thread.currentThread();
    private final GraphJobRuntime<String> job;
    private final Map<String, Long> paid = new HashMap<>(), refunds = new HashMap<>();
    private long delivered;
    private int tick, unit;

    public static void main(String[] args) throws Exception {
        var workers = new ThreadPoolExecutor(2, 2, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(2));
        try {
            reverseCompletion(workers);
            staleCallbacks(workers);
            pressure(workers);
            liveFeedback();
        } finally {
            workers.shutdownNow();
        }
        System.out.println("JitOptimizerConcurrencyTest PASS");
    }

    private static void reverseCompletion(ThreadPoolExecutor workers) throws Exception {
        var host = new JitOptimizerConcurrencyTest(1);
        var tasks = host.takeBoth();
        var started = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        Runnable first = tasks.removeFirst(), second = tasks.removeFirst();
        var slow = workers.submit(() -> {
            started.countDown();
            release.await();
            first.run();
            return Thread.currentThread();
        });
        var fast = workers.submit(() -> {
            started.countDown();
            started.await();
            second.run();
            second.run(); // A repeated executor callback cannot publish twice.
            return Thread.currentThread();
        });
        Thread fastThread;
        try {
            fastThread = fast.get();
            check(host.installed() == 0, "worker installed directly");
            host.install(workers, 1);
            check(host.installed() == 1, "late first region blocked the second result");
        } finally {
            release.countDown();
        }
        check(slow.get() != fastThread, "expected two worker threads");
        host.install(workers, 2);
        workers.submit(first).get();
        host.job.requestJitTemplate(tasks::addLast, true);
        check(tasks.isEmpty() && host.installed() == 2, "duplicate result");
        host.finishBatched();
    }

    private static void staleCallbacks(ThreadPoolExecutor workers) throws Exception {
        var host = new JitOptimizerConcurrencyTest(1);
        var old = host.takeBoth();
        workers.submit(old.removeLast()).get(); // Completed, but still in the old mailbox.
        long generation = host.job.jitOptimizationMetrics().generation();
        var checkpoint = host.job.beginReplan();
        host.unit = 2;
        check(host.job.replaceSuffix(checkpoint.epoch(), plan(host.unit), Map.of(), Map.of()), "replace suffix");
        check(host.job.jitOptimizationMetrics().generation() != generation, "reused suffix generation");
        host.install(workers, 2);
        workers.submit(old.removeFirst()).get();
        check(host.installed() == 2, "old result counted by replacement");
        host.finishBatched();

        var toggled = new JitOptimizerConcurrencyTest(1);
        var disabled = toggled.takeBoth();
        toggled.job.disableJitTemplates();
        check(!toggled.job.requestJitTemplate(disabled::addLast, false), "wide task submitted in short mode");
        toggled.install(workers, 2);
        while (!disabled.isEmpty()) workers.submit(disabled.removeLast()).get();
        long before = toggled.job.jitOptimizationMetrics().residentBytes();
        check(toggled.step(1) == 1, "expected one paid wave");
        long after = toggled.job.jitOptimizationMetrics().residentBytes();
        check(after > 0 && after < before, "one-shot wave certificate was not retired");
        toggled.job.disableJitTemplates();
        toggled.install(workers, 3);
        check(!toggled.job.requestJitTemplate(disabled::addLast, true), "recompiled a consumed wave");
        toggled.finishBatched();

        var cancelled = new JitOptimizerConcurrencyTest(2);
        var late = cancelled.takeBoth();
        cancelled.job.cancel();
        while (!late.isEmpty()) workers.submit(late.removeLast()).get();
        cancelled.step(16);
        check(cancelled.job.state() == GraphJobRuntime.State.CANCELLED && cancelled.installed() == 0 &&
                cancelled.paid.isEmpty() && cancelled.delivered == 0 && cancelled.refunds.equals(SEEDS) &&
                cancelled.job.jitOptimizationMetrics().residentBytes() == 0, "cancelled work revived");
    }

    private static void pressure(ThreadPoolExecutor workers) throws Exception {
        var hosts = new ArrayList<JitOptimizerConcurrencyTest>();
        for (int i = 0; i < 6; i++) hosts.add(new JitOptimizerConcurrencyTest(1 + i % 2));
        var started = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        var pending = new ArrayList<Future<?>>();
        try {
            for (Runnable task : hosts.get(0).takeBoth()) {
                pending.add(workers.submit(() -> {
                    started.countDown();
                    release.await();
                    task.run();
                    return null;
                }));
            }
            started.await();
            // Both workers are occupied. Two submissions fit and the rest
            // must observe backpressure while every CPU can still dispatch.
            for (int i = 1; i < hosts.size(); i++) {
                var host = hosts.get(i);
                boolean admitted = host.job.requestJitTemplate(task -> pending.add(workers.submit(task)), true);
                check(admitted == (i <= 2), "unexpected queue admission");
                if (!admitted) check(host.job.jitTemplateMetrics().rejected() == 1, "unreported rejection");
            }
            for (var host : hosts) check(host.step(1) == 1, "owner waited for optimization");
        } finally {
            release.countDown();
        }
        for (var future : pending) future.get();
        for (int turn = 0; turn < 100; turn++) {
            pending.clear();
            boolean active = false;
            for (var host : hosts) {
                if (host.job.finished()) continue;
                active = true;
                host.job.requestJitTemplate(task -> pending.add(workers.submit(task)), true);
                host.step(16);
            }
            if (!active) break;
            for (var future : pending) future.get();
        }
        for (var host : hosts) {
            host.verify();
            System.out.println(host.job.jitOptimizationMetrics());
        }
    }

    private ArrayDeque<Runnable> takeBoth() {
        var tasks = new ArrayDeque<Runnable>();
        check(job.jitOptimizationMetrics().wide() == 2, "two independent long regions");
        check(job.requestJitTemplate(tasks::addLast, true) && job.requestJitTemplate(tasks::addLast, true)
                && tasks.size() == 2, "second region not issued concurrently");
        return tasks;
    }

    private long installed() { return job.jitTemplateMetrics().installed(); }

    private void install(ThreadPoolExecutor workers, int target) throws Exception {
        var tasks = new ArrayDeque<Runnable>();
        for (int i = 0; i < 64 && installed() < target; i++) {
            job.requestJitTemplate(tasks::addLast, true);
            if (!tasks.isEmpty()) workers.submit(tasks.removeFirst()).get();
        }
        check(installed() == target, "missing installation " + job.jitTemplateMetrics());
    }

    private static PlanStep ring(String prefix) {
        var blocks = new ArrayList<PlanStep>();
        for (int i = 0; i < WIDTH; i++) blocks.add(new PlanStep.Batch(prefix + i, 1));
        return new PlanStep.Repeat(new PlanStep.Sequence(blocks), TURNS);
    }

    private static void liveFeedback() {
        var recipes = new LinkedHashMap<>(plan(1).recipes());
        var steps = new ArrayList<>(((PlanStep.Sequence) ROOT).children());
        for (String id : List.of("feed", "finish", "direct")) {
            var input = new GraphRecipe.Slot<>(id.equals("finish") ? "intermediate" : "ore", 1);
            var output = Map.of(id.equals("feed") ? "intermediate" : "out", 1L);
            recipes.put(id, new GraphRecipe<>(id, id, List.of(input), output));
            steps.add(new PlanStep.Batch(id, 8));
        }
        var stock = new LinkedHashMap<>(SEEDS);
        stock.put("ore", 16L);
        var plan = new GraphPlan<>("out", 2 * TURNS + 16, true, new PlanStep.Sequence(steps), recipes,
                stock, SEEDS, Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        var scheduler = new JitGraphScheduler<>(plan, null, plan.patternTimesExact(), k -> stock.getOrDefault(k, 0L));
        var queue = new ArrayDeque<Runnable>();
        try {
            scheduler.timing.tick(1, true);
            check(scheduler.requestTemplate(queue::addLast, true, null), "first region");
            scheduler.timing.confirmedKey("intermediate", Map.of("intermediate", 1L), 0, 1, 7);
            scheduler.timing.tick(2, true);
            scheduler.timing.drained("intermediate");
            long paid = scheduler.diagnostics().residentBytes();
            check(paid > 0, "missing machine observation");
            check(scheduler.requestTemplate(queue::addLast, true, null), "feedback pass");
            queue.removeLast().run();
            check(scheduler.requestTemplate(queue::addLast, true, null), "next independent template");
            check(scheduler.metrics().installed() == 1 && scheduler.diagnostics().residentBytes() == paid &&
                    queue.size() == 2, "live machine feedback was queued behind speculative templates");
        } finally {
            scheduler.invalidateTemplate();
            queue.forEach(Runnable::run);
            check(scheduler.diagnostics().residentBytes() == 0, "stale mixed worker charge");
        }
    }

    // Same immutable root and recipe IDs for all orders. A different binding
    // changes a later input constraint, invisible at the first block's preflight.
    private static GraphPlan<String> plan(int unit) {
        var recipes = new LinkedHashMap<String, GraphRecipe<String>>();
        for (String prefix : List.of("a", "b")) {
            for (int i = 0; i < WIDTH; i++) {
                String id = prefix + i;
                var slots = new ArrayList<GraphRecipe.Slot<String>>();
                slots.add(new GraphRecipe.Slot<>(id, 1));
                if (i == 1) slots.add(new GraphRecipe.Slot<>(prefix + "Tool", unit));
                var outputs = i + 1 == WIDTH ? Map.of(prefix + 0, 1L, prefix + "Tool", (long) unit, "out", 1L)
                        : Map.of(prefix + (i + 1), 1L);
                recipes.put(id, new GraphRecipe<>(id, id + "/" + unit, slots, outputs));
            }
        }
        return new GraphPlan<>("out", 2 * TURNS, true, ROOT, recipes, SEEDS, SEEDS, Map.of(),
                GraphPlan.Result.FEASIBLE, 0, 0);
    }

    private JitOptimizerConcurrencyTest(int unit) {
        this.unit = unit;
        job = new GraphJobRuntime<>(plan(unit), SEEDS, Map.of(), Map.of(), GraphJobRuntime.Backend.JIT_GRAPH);
    }

    private int step(int budget) {
        int sent = job.tick(this, tick++, budget, () -> 0L);
        check(sent <= budget, "dispatch budget exceeded");
        return sent;
    }

    private void finishBatched() {
        while (!job.finished() && tick < 100) step(16);
        verify();
        check(job.dispatches() == 2L * WIDTH * unit, "incorrect width for binding " + unit);
    }

    private void verify() {
        check(job.state() == GraphJobRuntime.State.COMPLETED && job.expected().isEmpty(), "stuck " + job.reason());
        check(paid.keySet().equals(job.plan().recipes().keySet()) && paid.values().stream().allMatch(n -> n == TURNS),
                "recipe counts");
        check(delivered == 2 * TURNS && refunds.equals(SEEDS), "settlement");
        check(job.jitTemplateMetrics().failed() == 0 && job.jitOptimizationMetrics().residentBytes() == 0,
                "failed or retained work");
    }

    public long capacity(GraphRecipe<String> recipe, long requested) {
        check(Thread.currentThread() == owner && recipe.binding().equals(recipe.id() + "/" + unit), "stale preflight");
        return Math.min(TURNS, requested);
    }

    public GraphJobRuntime.Outcome push(GraphRecipe<String> recipe, long runs, Map<String, Long> inputs) {
        check(Thread.currentThread() == owner && runs > 0 && runs <= TURNS / unit &&
                inputs.equals(recipe.dispatchInputs(runs)), "unfunded or stale grant");
        paid.merge(recipe.id(), runs, Math::addExact);
        recipe.executionOutputs().forEach((key, n) -> check(job.accept(key, runs * n, false) == runs * n, "return"));
        return GraphJobRuntime.Outcome.ACCEPTED;
    }

    public long deliver(String key, long amount) {
        check(Thread.currentThread() == owner && key.equals("out"), "wrong target");
        delivered += amount;
        return amount;
    }

    public long refund(String key, long amount) {
        check(Thread.currentThread() == owner, "worker refund");
        refunds.merge(key, amount, Math::addExact);
        return amount;
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
