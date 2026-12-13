// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.Phaser;
import java.util.concurrent.TimeUnit;

/** A large family of independent circulating seeds, no artificial stock cutoff. */
public final class JitWideAdmissionTest implements GraphJobRuntime.Adapter<JitWideAdmissionTest.Key> {
    private static final Thread OWNER = Thread.currentThread();
    private static boolean installing;

    record Key(int id) {
        @Override public int hashCode() {
            if (Thread.currentThread() == OWNER && installing) throw new AssertionError("rescanned ports on owner");
            return id;
        }
    }

    public static void main(String[] args) throws Exception {
        var from = new ArrayList<GraphRecipe.Slot<Key>>();
        var to = new ArrayList<GraphRecipe.Slot<Key>>();
        var fresh = new LinkedHashMap<Key, Long>();
        var used = new LinkedHashMap<Key, Long>();
        var seeds = new LinkedHashMap<Key, Long>();
        var product = new Key(-1);
        for (int i = 0; i < 50_000; i++) {
            var a = new Key(2 * i);
            var b = new Key(2 * i + 1);
            from.add(new GraphRecipe.Slot<>(a, 1L));
            to.add(new GraphRecipe.Slot<>(b, 1L));
            fresh.put(a, 1L);
            used.put(b, 1L);
            seeds.put(a, 8L);
        }
        fresh.put(product, 1L);
        var a = new GraphRecipe<>("a", "from", from, used);
        var b = new GraphRecipe<>("b", "to", to, fresh);
        var body = new PlanStep.Sequence(List.of(new PlanStep.Batch("a", 1), new PlanStep.Batch("b", 1)));
        var plan = new GraphPlan<>(product, 32, true, new PlanStep.Repeat(body, 32), Map.of("a", a, "b", b),
                seeds, seeds, Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        check(plan, seeds, false);
        check(plan, seeds, true);
    }

    private static void check(GraphPlan<Key> plan, Map<Key, Long> seeds, boolean yieldOnce) throws Exception {
        var runtime = new GraphJobRuntime<>(plan, seeds, Map.of(), Map.of(), GraphJobRuntime.Backend.JIT_GRAPH);
        var executor = Executors.newSingleThreadExecutor();
        var pending = new Phaser(1);
        Executor background = task -> {
            pending.register();
            executor.execute(() -> {
                try {
                    task.run();
                } finally {
                    pending.arriveAndDeregister();
                }
            });
        };
        try {
            installing = true;
            if (yieldOnce) {
                if (!runtime.requestJitTemplate(background, true, task -> false)) throw new AssertionError("first slice");
                pending.awaitAdvanceInterruptibly(pending.arrive(), 30, TimeUnit.SECONDS);
                if (runtime.jitTemplateMetrics().installed() != 0) throw new AssertionError("premature install");
            }
            if (!runtime.requestJitTemplate(background, true, task -> {
                if (Thread.currentThread() == OWNER) throw new AssertionError("owner requeue");
                background.execute(task);
                return true;
            })) throw new AssertionError("submission");
            // Test-only barrier. No owner pump or CPU tick between pieces.
            pending.awaitAdvanceInterruptibly(pending.arrive(), 30, TimeUnit.SECONDS);
            if (runtime.requestJitTemplate(background, true)) throw new AssertionError("extra submission");
        } finally {
            installing = false;
            executor.shutdownNow();
        }
        var metrics = runtime.jitOptimizationMetrics();
        if (metrics.slices() < 3 || runtime.jitTemplateMetrics().installed() != 1 ||
                runtime.jitTemplateMetrics().submitted() != (yieldOnce ? 2 : 1))
            throw new AssertionError(metrics + " " + runtime.jitTemplateMetrics());
        var adapter = new JitWideAdmissionTest();
        runtime.tick(adapter, 1, 1, () -> 0L);
        if (adapter.requested != 8 || runtime.dispatches() != 0) throw new AssertionError("grant " + adapter.requested);
        runtime.cancel();
        if (runtime.jitOptimizationMetrics().residentBytes() != 0) throw new AssertionError("reservation leak");
        System.out.println("JitWideAdmissionTest PASS " + metrics);
    }

    private long requested;

    public long capacity(GraphRecipe<Key> recipe, long amount) { requested = amount; return 0; }

    public GraphJobRuntime.Outcome push(GraphRecipe<Key> recipe, long runs, Map<Key, Long> input) {
        throw new AssertionError("paid without permission");
    }

    public long deliver(Key key, long n) { throw new AssertionError("unexpected delivery"); }

    public long refund(Key key, long n) { throw new AssertionError("unexpected refund"); }
}
