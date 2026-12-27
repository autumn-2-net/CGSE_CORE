// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Immediate receipts isolate grant and batching behavior. Finite processing
 * time, slot contention and pipeline throughput are tested by JitPipelineTest. */
public final class JitExecutionComparisonTest {
    private enum Mode { GRAPH, SYNC, TEMPLATE }

    public static void main(String[] args) {
        System.out.println("shape,mode,ticks,pushes,checks");
        for (int width : new int[] {3, 9}) {
            for (String form : List.of("flat", "repeat", "nested", "fragmented")) {
                var order = cycle(width, form);
                for (var mode : Mode.values()) run(order, form + width, mode, 128, false);
            }
        }
        for (int count : new int[] {31, 32, 33, 64, 129}) {
            var order = branches(count);
            for (var mode : Mode.values()) run(order, "parallel" + count, mode, 1, true);
        }
        var order = cycle(17, "repeat");
        run(order, "shrink", Mode.GRAPH, 13, false);
        long sync = run(order, "shrink", Mode.SYNC, 13, false);
        long optimized = run(order, "shrink", Mode.TEMPLATE, 13, false);
        check(optimized == 170 && sync == optimized, "ten provider grants per funded block, even without a worker");
        guardReceipts(order);
        templateLifecycle(order);
        poolHints();
        System.out.println("JitExecutionComparisonTest PASS");
    }

    private static GraphPlan<String> cycle(int width, String form) {
        var recipes = new LinkedHashMap<String, GraphRecipe<String>>();
        var word = new ArrayList<PlanStep>();
        for (int i = 0; i < width; i++) {
            String id = "r" + i, next = "k" + ((i + 1) % width);
            recipes.put(id, new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>("k" + i, 1)),
                    i + 1 == width ? Map.of(next, 1L, "out", 1L) : Map.of(next, 1L)));
            word.add(new PlanStep.Batch(id, 1));
        }
        var body = new PlanStep.Sequence(word);
        var parts = new ArrayList<PlanStep>();
        for (int i = 0; i < 128; i++) parts.addAll(word);
        PlanStep steps = switch (form) {
            case "flat" -> new PlanStep.Sequence(parts);
            case "nested" -> new PlanStep.Repeat(new PlanStep.Repeat(body, 8), 16);
            case "fragmented" -> new PlanStep.Sequence(List.of(new PlanStep.Repeat(body, 31),
                    new PlanStep.Repeat(body, 32), new PlanStep.Repeat(body, 65)));
            default -> new PlanStep.Repeat(body, 128);
        };
        return new GraphPlan<>("out", 128, true, steps, recipes, Map.of("k0", 128L),
                Map.of("k0", 128L), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
    }

    private static GraphPlan<String> branches(int count) {
        var recipes = new LinkedHashMap<String, GraphRecipe<String>>();
        var steps = new ArrayList<PlanStep>();
        for (int i = 0; i < count; i++) {
            var id = "r" + i;
            recipes.put(id, new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>("raw", 1)), Map.of("out", 1L)));
            steps.add(new PlanStep.Batch(id, 1));
        }
        return new GraphPlan<>("out", count, false, new PlanStep.Sequence(steps), recipes, Map.of("raw", (long) count),
                Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
    }

    private static long run(GraphPlan<String> order, String name, Mode mode, long capacity, boolean outage) {
        var host = new Host(order, mode, capacity);
        if (mode == Mode.TEMPLATE) host.submit();
        for (; !host.job.finished() && host.tick < 3000; host.tick++) {
            host.offline = outage && host.tick < 5;
            host.job.tick(host, host.tick, 8, () -> 0L);
            if (mode == Mode.TEMPLATE && !host.job.finished()) host.submit();
        }
        host.checkComplete(name);
        System.out.printf("%s,%s,%d,%d,%d%n", name, mode, host.tick, host.job.dispatches(), host.job.checks());
        return host.job.dispatches();
    }

    private static void guardReceipts(GraphPlan<String> order) {
        var host = new Host(order, Mode.SYNC, 1);
        var recipe = order.recipes().get("r0");
        // Equal ids and amounts can still denote a different binding or input slot.
        var copy = new GraphRecipe<>(recipe.id(), recipe.binding(), recipe.slots(), recipe.outputs());
        var stale = new GraphRecipe<>(recipe.id(), "retired", recipe.slots(), recipe.outputs());
        var slot = new GraphRecipe<>(recipe.id(), recipe.binding(),
                List.of(new GraphRecipe.Slot<>("k0", 1, 7, false)), recipe.outputs());
        check(host.capacity(copy, 1) == 1, "equivalent restored recipe");
        rejected(() -> host.push(stale, 1, Map.of("k0", 1L)));
        rejected(() -> host.push(slot, 1, Map.of("k0", 1L)));
        rejected(() -> host.deliver("k0", 1));
        rejected(() -> host.refund("missing", 1));
        check(host.stock.equals(order.initial()) && host.accepted.isEmpty(), "invalid handoff moved stock");
    }

    private static void rejected(Runnable action) {
        try {
            action.run();
        } catch (AssertionError expected) {
            return;
        }
        throw new AssertionError("oracle accepted incorrect transfer");
    }

    private static void templateLifecycle(GraphPlan<String> order) {
        var host = new Host(order, Mode.TEMPLATE, 11);
        check(host.job.requestJitTemplate(host.queue::add), "submit");
        check(!host.job.requestJitTemplate(host.queue::add), "one outstanding task");
        var checkpoint = host.job.beginReplan();
        host.queue.remove().run();
        host.job.abortReplan(checkpoint.epoch(), "test");
        check(host.job.requestJitTemplate(host.queue::add), "stale generation released");
        host.job.tick(host, 0, 1, () -> 0L);
        check(host.job.dispatches() == 1, "do not wait");
        host.queue.remove().run();
        host.job.cancel();
        check(!host.job.requestJitTemplate(host.queue::add), "cancelled");
        host.job.tick(host, 1, 8, () -> 0L);
        check(host.job.dispatches() == 1, "no redispatch");

        var restored = new Host(order, Mode.TEMPLATE, 13);
        restored.submit();
        restored.job.tick(restored, 0, 2, () -> 0L);
        restored.job = new GraphJobRuntime<>(restored.job.snapshot());
        for (long tick = 1; !restored.job.finished() && tick < 300; tick++)
            restored.job.tick(restored, tick, 8, () -> 0L);
        restored.checkComplete("resume grouped suffix");
    }

    private static void poolHints() {
        var pool = new JitPoolTiming<String>();
        var slow = new GraphRecipe<>("test", "test", List.of(), Map.of("x", 1L));
        for (int i = 0; i < 10; i++) {
            pool.tick(i, true);
            if (i % 5 == 0) pool.confirmed(slow.outputs(), slow.outputs());
            if (i % 5 == 4) pool.drained("x");
        }
        check(pool.score(slow) == 4, "busy interval");
        pool.tick(10, false);
        check(pool.score(slow) == 0, "reset");
    }

    private static final class Host implements GraphJobRuntime.Adapter<String> {
        final ArrayDeque<Runnable> queue = new ArrayDeque<>();
        final Map<String, java.math.BigInteger> accepted = new LinkedHashMap<>();
        final long limit;
        final String tail;
        GraphJobRuntime<String> job;
        final GraphPlan<String> submitted;
        final Map<String, Long> stock, refunds = new LinkedHashMap<>();
        long delivered, tick, authorized;
        String offered;
        boolean offline;

        Host(GraphPlan<String> plan, Mode mode, long limit) {
            job = new GraphJobRuntime<>(plan, plan.initial(), Map.of(), Map.of(),
                    mode == Mode.GRAPH ? GraphJobRuntime.Backend.GRAPH : GraphJobRuntime.Backend.JIT_GRAPH);
            submitted = plan;
            stock = new LinkedHashMap<>(plan.initial());
            this.limit = limit;
            tail = "r" + (plan.recipes().size() - 1);
        }

        void submit() {
            if (job.requestJitTemplate(queue::add)) queue.remove().run();
        }

        public long capacity(GraphRecipe<String> recipe, long requested) {
            JitMachineSimulation.requireRecipe(submitted, recipe);
            offered = recipe.id();
            authorized = offline && !recipe.id().equals(tail) ? 0 : Math.min(limit, requested);
            return authorized;
        }

        public GraphJobRuntime.Outcome push(GraphRecipe<String> recipe, long runs, Map<String, Long> inputs) {
            JitMachineSimulation.requireRecipe(submitted, recipe);
            check(recipe.id().equals(offered) && runs > 0 && runs <= authorized, "invalid grant");
            authorized = 0;
            var outputs = JitMachineSimulation.pay(recipe, runs, inputs, stock);
            accepted.merge(recipe.id(), java.math.BigInteger.valueOf(runs), java.math.BigInteger::add);
            outputs.forEach((key, count) -> {
                check(job.accept(key, count, false) == count, "receipt");
                stock.merge(key, count, Math::addExact);
            });
            return GraphJobRuntime.Outcome.ACCEPTED;
        }

        public long deliver(String key, long amount) {
            check(submitted.target().equals(key), "wrong target");
            JitMachineSimulation.debit(stock, key, amount);
            delivered = Math.addExact(delivered, amount);
            return amount;
        }

        public long refund(String key, long amount) {
            JitMachineSimulation.debit(stock, key, amount);
            refunds.merge(key, amount, Math::addExact);
            return amount;
        }

        void checkComplete(String name) {
            check(job.state() == GraphJobRuntime.State.COMPLETED && delivered == submitted.amount(), "target " + name);
            check(accepted.equals(submitted.patternTimesExact()), "exact counts " + name);
            check(refunds.equals(submitted.seeds()), "seed " + name);
            check(stock.isEmpty() && job.owned().isEmpty() && job.expected().isEmpty(), "unsettled " + name);
        }
    }

    private static void check(boolean success, String detail) { if (!success) throw new AssertionError(detail); }
}
