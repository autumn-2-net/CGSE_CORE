// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.RejectedExecutionException;

/** Independent rings share only a monotone target. All receipts are synchronous unless held for reload. */
public final class JitRegionTest implements GraphJobRuntime.Adapter<String> {
    private enum Mode { SYNC, SHORT, ADVANCED }

    public static void main(String[] args) {
        for (int[] widths : new int[][]{{2}, {63}, {64}, {65}, {128}, {2, 64}, {2, 65},
                {65, 2}, {2, 64, 2}, {2, 65, 2}}) {
            for (Mode mode : Mode.values()) {
                var host = new JitRegionTest(widths);
                host.finish(mode);
                System.out.printf("%s %s ticks=%d pushes=%s %s%n", mode, Arrays.toString(widths),
                        host.tick, Arrays.toString(host.pushes), host.job.jitTemplateMetrics());
                for (int i = 0; i < widths.length; i++) {
                    if (widths[i] == 2)
                        host.expectPushes(i, 8);
                    if (widths[i] == 65 && mode == Mode.ADVANCED) host.expectPushes(i, 260);
                }
                if (widths.length == 1 && widths[0] == 65 && mode == Mode.ADVANCED)
                    check(host.job.jitTemplateMetrics().submitted() > 0, "long ring skipped the worker");
            }
        }
        for (Mode mode : Mode.values()) {
            var longRing = new JitRegionTest(2, 0, false, new int[]{1024});
            longRing.finish(mode);
            if (mode == Mode.ADVANCED) longRing.expectPushes(0, 1024);
            for (int ports : new int[]{511, 512, 513}) {
                var host = new JitRegionTest(32, ports, false, new int[]{2, 3, 2});
                host.finish(mode);
                if (mode == Mode.ADVANCED) host.expectPushes(1, 12);
                if (ports == 513) {
                    host.expectPushes(0, 8);
                    host.expectPushes(2, 8);
                }
            }
            var configured = new JitRegionTest(32, 0, true, new int[]{2, 3, 2});
            configured.finish(mode);
            configured.expectPushes(0, 8);
            configured.expectPushes(2, 8);
        }
        equivalentWords();
        syncIndependence();
        workerTiming();
        partialGrantAndReload();
        System.out.println("JitRegionTest PASS");
    }

    private static void equivalentWords() {
        for (int copies : new int[]{4, 32}) {
            var host = new JitRegionTest(65);
            var plan = host.job.plan();
            var unit = (PlanStep.Sequence) ((PlanStep.Repeat) plan.steps()).body();
            var word = new ArrayList<PlanStep>();
            for (int i = 0; i < copies; i++) word.addAll(unit.children());
            PlanStep root = new PlanStep.Sequence(word);
            if (copies < 32) root = new PlanStep.Repeat(root, 32 / copies);
            var folded = new GraphPlan<>("product", 32, true, root, plan.recipes(), plan.initial(),
                    plan.seeds(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
            host.job = new GraphJobRuntime<>(folded, folded.initial(), Map.of(), Map.of(), GraphJobRuntime.Backend.JIT_GRAPH);
            host.finish(Mode.ADVANCED);
            host.expectPushes(0, 260);
        }
    }

    // A long ring with an unavailable supplier must not stall a fully
    // independent ring. Test both the left and right side of the boundary.
    private static void syncIndependence() {
        for (int[] order : new int[][]{{65, 2}, {2, 65}}) {
            var host = new JitRegionTest(order);
            host.blocked = order[0] == 65 ? 0 : 1;
            int other = 1 - host.blocked;
            for (int tick = 0; tick < 8; tick++) host.step(16);
            host.expectPushes(host.blocked, 0);
            host.expectPushes(other, 8);
            host.blocked = -1;
            host.finish(Mode.SYNC);
        }
    }

    private static void workerTiming() {
        var queue = new ArrayDeque<Runnable>();
        var delayed = new JitRegionTest(65);
        check(delayed.job.requestJitTemplate(queue::addLast), "no long ring submission");
        check(delayed.step(1) == 1, "dispatch waited for the worker");
        queue.removeFirst().run();
        delayed.finish(Mode.ADVANCED);

        var cancelled = new JitRegionTest(65);
        check(cancelled.job.requestJitTemplate(queue::addLast, true), "no cancellable work");
        cancelled.job.cancel();
        queue.removeFirst().run();
        cancelled.step(16);
        check(cancelled.job.state() == GraphJobRuntime.State.CANCELLED && cancelled.paid.isEmpty() &&
                cancelled.delivered == 0 && cancelled.refunds.equals(cancelled.job.plan().seeds()), "late cancellation");

        var rejected = new JitRegionTest(2, 65, 2);
        while (!rejected.job.finished() && rejected.tick < 5000) {
            rejected.job.requestJitTemplate(task -> { throw new RejectedExecutionException(); }, true);
            rejected.step(16);
        }
        rejected.verify();
        check(rejected.job.jitTemplateMetrics().rejected() > 0, "queue rejection not exercised");
        rejected.expectPushes(0, 8);
        rejected.expectPushes(2, 8);

        var disabled = new JitRegionTest(2, 65, 2);
        check(disabled.job.requestJitTemplate(queue::addLast, true), "no pending work");
        disabled.job.disableJitTemplates();
        queue.removeFirst().run();
        disabled.finish(Mode.SYNC);
        disabled.expectPushes(0, 8);
        disabled.expectPushes(2, 8);
    }

    private static void partialGrantAndReload() {
        var host = new JitRegionTest(65);
        host.prepare(Mode.ADVANCED);
        host.limit = 5;
        host.hold = true;
        check(host.step(1) == 1 && host.shrunk && host.pending.size() == 1, "missing reduced handoff");
        String key = host.pending.keySet().iterator().next();
        check(host.pending.get(key) == 5 && host.job.accept(key, 2, false) == 2, "partial receipt");
        host.job = new GraphJobRuntime<>(host.job.snapshot());
        check(host.job.waiting(key) == 3 && host.job.held(key) == 2, "restored return ownership");
        check(host.job.accept(key, 3, false) == 3, "restored receipt");
        host.pending.clear();
        host.hold = false;
        host.limit = 8;
        host.finish(Mode.SYNC);
    }

    private final Map<String, Integer> region = new LinkedHashMap<>();
    private final Map<String, Long> refunds = new LinkedHashMap<>(), paid = new LinkedHashMap<>();
    private final Map<String, Long> pending = new LinkedHashMap<>();
    private final int[] pushes;
    private final int rounds;
    private GraphJobRuntime<String> job;
    private int tick, limit = 8, blocked = -1;
    private long delivered;
    private boolean hold, shrunk;

    private JitRegionTest(int... widths) {
        this(32, 0, false, widths);
    }

    private JitRegionTest(int rounds, int ports, boolean configured, int[] widths) {
        this.rounds = rounds;
        pushes = new int[widths.length];
        var recipes = new LinkedHashMap<String, GraphRecipe<String>>();
        var roots = new ArrayList<PlanStep>();
        var initial = new LinkedHashMap<String, Long>();
        var seeds = new LinkedHashMap<String, Long>();
        for (int i = 0; i < widths.length; i++) {
            String prefix = "g" + i + "-";
            var body = new ArrayList<PlanStep>();
            seeds.put(prefix + 0, 8L);
            int count = 0;
            for (int k = 0; k < widths[i]; k++) {
                String id = prefix + k;
                region.put(id, i);
                var slots = new ArrayList<GraphRecipe.Slot<String>>();
                slots.add(new GraphRecipe.Slot<>(id, 1));
                var outputs = new LinkedHashMap<String, Long>();
                outputs.put(prefix + ((k + 1) % widths[i]), 1L);
                if (k + 1 == widths[i]) outputs.put("product", 1L);
                if (i == 1 && k == 0) {
                    // Two ports per block plus one target port before padding.
                    for (int p = 2 * widths[i] + 1; p < ports; p++) {
                        slots.add(new GraphRecipe.Slot<>("raw" + p, 1));
                        initial.put("raw" + p, (long) rounds);
                    }
                    if (configured) {
                        slots.add(new GraphRecipe.Slot<>("token", 1, 1, true, true));
                        outputs.put("token", 1L);
                        seeds.put("token", 1L);
                    }
                }
                var recipe = new GraphRecipe<>(id, id, slots, outputs);
                recipes.put(id, recipe);
                count += recipe.inputs().size() + recipe.outputs().size();
                body.add(new PlanStep.Batch(id, 1));
            }
            if (i == 1 && ports != 0) check(count == ports, "incorrect port fixture");
            roots.add(new PlanStep.Repeat(new PlanStep.Sequence(body), rounds));
        }
        initial.putAll(seeds);
        PlanStep root = roots.size() == 1 ? roots.get(0) : new PlanStep.Sequence(roots);
        var plan = new GraphPlan<>("product", rounds * roots.size(), true, root, recipes,
                initial, seeds, Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        job = new GraphJobRuntime<>(plan, initial, Map.of(), Map.of(), GraphJobRuntime.Backend.JIT_GRAPH);
    }

    private void prepare(Mode mode) {
        // Deterministic worker completion before the first dispatch, including mixed regions.
        if (mode != Mode.SYNC) for (int i = 0; i < 1000; i++)
            if (!job.requestJitTemplate(Runnable::run, mode == Mode.ADVANCED)) break;
    }

    private int step(int budget) {
        int sent = job.tick(this, tick++, budget, () -> 0L);
        check(sent <= budget, "dispatch budget");
        return sent;
    }

    private void finish(Mode mode) {
        if (tick == 0) prepare(mode);
        while (!job.finished() && tick < 5000) {
            if (mode != Mode.SYNC) job.requestJitTemplate(Runnable::run, mode == Mode.ADVANCED);
            step(16);
        }
        verify();
    }

    private void verify() {
        check(job.state() == GraphJobRuntime.State.COMPLETED && job.expected().isEmpty(), "unfinished " + job.reason());
        check(delivered == job.plan().amount() && refunds.equals(job.plan().seeds()), "target or seed imbalance");
        check(paid.keySet().equals(job.plan().recipes().keySet()) && paid.values().stream().allMatch(n -> n == rounds),
                "wrong recipe counts");
    }

    private void expectPushes(int i, int expected) {
        check(pushes[i] == expected, "expected " + expected + " pushes for region " + i + ", got " + Arrays.toString(pushes));
    }

    public long capacity(GraphRecipe<String> recipe, long requested) {
        if (region.get(recipe.id()) == blocked) return 0;
        shrunk |= requested > limit;
        return Math.min(requested, limit);
    }

    public GraphJobRuntime.Outcome push(GraphRecipe<String> recipe, long runs, Map<String, Long> inputs) {
        check(runs > 0 && runs <= limit && recipe.equals(job.plan().recipes().get(recipe.id())), "binding or grant");
        var expected = new LinkedHashMap<String, Long>();
        for (var slot : recipe.slots()) {
            if (slot.reusable()) check(job.held(slot.key()) == 1, "missing configuration token");
            else expected.put(slot.key(), runs);
        }
        check(inputs.equals(expected), "payment mismatch");
        pushes[region.get(recipe.id())]++;
        paid.merge(recipe.id(), runs, Math::addExact);
        recipe.executionOutputs().forEach((key, amount) -> {
            long output = runs * amount;
            if (hold) pending.merge(key, output, Math::addExact);
            else check(job.accept(key, output, false) == output, "receipt mismatch");
        });
        return GraphJobRuntime.Outcome.ACCEPTED;
    }

    public long deliver(String key, long amount) {
        check(key.equals("product"), "wrong target");
        delivered += amount;
        return amount;
    }

    public long refund(String key, long amount) {
        refunds.merge(key, amount, Math::addExact);
        return amount;
    }

    private static void check(boolean ok, String detail) {
        if (!ok) throw new AssertionError(detail);
    }
}
