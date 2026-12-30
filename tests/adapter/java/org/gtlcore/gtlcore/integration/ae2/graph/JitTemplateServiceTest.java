package org.gtlcore.gtlcore.integration.ae2.graph;

import org.cgse.core.*;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

final class JitTemplateServiceTest {

    // The host owns the executor and has no public pause or drain barrier. Use
    // this bridge only to inject external backpressure and join worker tasks.
    private static ThreadPoolExecutor worker(JitTemplateService service) throws ReflectiveOperationException {
        var field = JitTemplateService.class.getDeclaredField("worker");
        field.setAccessible(true);
        return (ThreadPoolExecutor) field.get(service);
    }

    static void run() throws Exception {
        check(JitTemplateService.workerCount(8, 4) == 2 && JitTemplateService.workerCount(4, 2) == 1 &&
                JitTemplateService.workerCount(3, 12) == 3, "worker limit did not reserve processors");
        var service = new JitTemplateService(1);
        var worker = worker(service);
        var blocked = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        int capacity = worker.getQueue().remainingCapacity();
        check(capacity > 0 && capacity < Integer.MAX_VALUE, "An unbounded template queue cannot reject excess work");
        var drained = new CountDownLatch(capacity);
        var first = job();
        var second = job();
        var a = new JitTemplateService.Order(first);
        var b = new JitTemplateService.Order(second);
        try {
            worker.execute(() -> {
                blocked.countDown();
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            check(blocked.await(5, TimeUnit.SECONDS), "worker never started");
            for (int i = 0; i < capacity; i++) worker.execute(drained::countDown);
            service.touch(a, true, false);
            service.drain(false, false);
            check(first.jitTemplateMetrics().submitted() == 0, "full queue ran optional work");
            release.countDown();
            check(drained.await(5, TimeUnit.SECONDS), "queue didn't drain");
            for (int i = 0; i < 10 && first.jitTemplateMetrics().submitted() == 0; i++) {
                service.touch(a, true, false);
                service.touch(b, true, true);
                service.drain(false, true);
            }
            check(first.jitTemplateMetrics().submitted() == 1 && second.jitTemplateMetrics().submitted() == 0,
                    "planner priority or admission order changed");
            worker.submit(() -> {}).get(5, TimeUnit.SECONDS);
            check(first.jitTemplateMetrics().installed() == 0, "worker installed results");
            for (int i = 0; i < 1000 && first.jitTemplateMetrics().installed() == 0; i++) {
                service.touch(a, true, false);
                service.touch(b, true, true);
                service.drain(false, false);
            }
            check(first.jitTemplateMetrics().installed() == 1 && second.jitTemplateMetrics().submitted() > 0,
                    "next rotation failed to serve both jobs");
            for (int i = 0; i < 4; i++) service.drain(false, false);
            check(!service.idle() && first.jitOptimizationMetrics().residentBytes() > 0, "lost work between CPU updates");
            service.touch(a, false, false);
            service.touch(b, true, true);
            for (int i = 0; i < 10 && !service.idle(); i++) service.drain(true, false);
            check(service.idle(), "disabled or memory-starved work retained");
            service.touch(a, true, true);
            for (int i = 0; i < 25 && !service.idle(); i++) service.drain(false, false);
            check(service.idle(), "unloaded CPU kept its request alive");
            service.touch(b, true, true);
        } finally {
            release.countDown();
            service.stop();
        }
        check(worker.awaitTermination(5, TimeUnit.SECONDS) && b.get() == null, "shutdown leaked work");
        parallel();
        continuous();
        System.out.println("JIT host admission, backpressure, installation and lifecycle passed");
    }

    private static void parallel() throws Exception {
        var service = new JitTemplateService(2);
        var worker = worker(service);
        var blocked = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        var first = job(2);
        var second = job();
        var a = new JitTemplateService.Order(first);
        var b = new JitTemplateService.Order(second);
        try {
            for (int i = 0; i < 2; i++) worker.execute(() -> {
                blocked.countDown();
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            check(blocked.await(5, TimeUnit.SECONDS), "workers did not run concurrently");
            for (int i = 0; i < 10 && first.jitTemplateMetrics().submitted() + second.jitTemplateMetrics().submitted() < 3; i++) {
                service.touch(a, true, true);
                service.touch(b, true, true);
                service.drain(false, false);
                if (first.jitTemplateMetrics().submitted() > 1)
                    check(second.jitTemplateMetrics().submitted() > 0, "second region displaced another order");
            }
            check(first.jitTemplateMetrics().submitted() == 2 && second.jitTemplateMetrics().submitted() == 1 &&
                    worker.getQueue().size() == 3, "expected two independent regions and another order pending concurrently");
        } finally {
            service.stop();
            release.countDown();
        }
        check(worker.awaitTermination(5, TimeUnit.SECONDS) && first.jitTemplateMetrics().installed() == 0 &&
                second.jitTemplateMetrics().installed() == 0, "shutdown installed queued work");
    }

    private static void continuous() throws Exception {
        var service = new JitTemplateService(1);
        var worker = worker(service);
        var job = job(1, 4097);
        var order = new JitTemplateService.Order(job);
        try {
            service.touch(order, true, true);
            service.drain(false, false);
            // One worker. Every unfinished slice leaves its successor behind
            // this marker before it returns. No owner tick drives that chain.
            var idle = new CountDownLatch(1);
            worker.execute(new Runnable() {
                public void run() {
                    if (worker.getQueue().isEmpty()) idle.countDown();
                    else worker.execute(this);
                }
            });
            check(idle.await(10, TimeUnit.SECONDS), "worker failed to finish the long period");
            check(job.jitTemplateMetrics().installed() == 0, "worker installed a certificate");
            service.touch(order, true, true);
            service.drain(false, false);
            check(job.jitTemplateMetrics().submitted() == 1 && job.jitTemplateMetrics().installed() == 1 &&
                    job.jitOptimizationMetrics().slices() > 2, "idle pool waited for CPU ticks between slices");
        } finally {
            service.stop();
        }
    }

    private static GraphJobRuntime<String> job() {
        return job(1);
    }

    private static GraphJobRuntime<String> job(int rings) {
        return job(rings, 17);
    }

    private static GraphJobRuntime<String> job(int rings, int size) {
        var recipes = new LinkedHashMap<String, GraphRecipe<String>>();
        var steps = new ArrayList<PlanStep>();
        var seeds = new LinkedHashMap<String, Long>();
        for (int j = 0; j < rings; j++) {
            String key = j + "_k";
            seeds.put(key + 0, 8L);
            var body = new ArrayList<PlanStep>();
            for (int i = 0; i < size; i++) {
                String id = j + "_r" + i;
                recipes.put(id, new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(key + i, 1)),
                        i == size - 1 ? Map.of(key + 0, 1L, "out", 1L) : Map.of(key + (i + 1), 1L)));
                body.add(new PlanStep.Batch(id, 1));
            }
            steps.add(new PlanStep.Repeat(new PlanStep.Sequence(body), 128));
        }
        var plan = new GraphPlan<>("out", 128 * rings, true, new PlanStep.Sequence(steps),
                recipes, seeds, seeds, Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        return new GraphJobRuntime<>(plan, plan.initial(), Map.of(), Map.of(), GraphJobRuntime.Backend.JIT_GRAPH);
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
