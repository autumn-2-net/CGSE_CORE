// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.*;

/** Exact escrow and output headroom through both runtime backends. */
public final class JitDispatchLedgerTest {
    private static class Host implements GraphJobRuntime.Adapter<String> {
        long offered;
        Map<String, Long> seen;
        public long capacity(GraphRecipe<String> recipe, long requested) {
            offered = requested;
            return requested;
        }
        public GraphJobRuntime.Outcome push(GraphRecipe<String> recipe, long n, Map<String, Long> inputs) {
            seen = inputs;
            return GraphJobRuntime.Outcome.ACCEPTED;
        }
        public long deliver(String key, long n) { return 0; }
        public long refund(String key, long n) { return 0; }
    }

    private static void space(GraphJobRuntime.Backend backend, boolean reusable, long free) {
        long amount = Long.MAX_VALUE - free;
        var config = new GraphRecipe.Slot<>("x", 1, 0, true, reusable);
        var r = new GraphRecipe<>("grow", "grow", List.of(config), Map.of("x", reusable ? 2L : 1L, "p", 1L));
        var plan = new GraphPlan<>("p", 1, false, new PlanStep.Batch("grow", 1),
                Map.of("grow", r), Map.of("x", amount), Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        var job = new GraphJobRuntime<>(plan, plan.initial(), Map.of(), Map.of(), backend);
        var host = new Host();
        int sent = job.tick(host, 0, 1, () -> 0);
        if (free == 0 && reusable) {
            if (sent != 0 || host.offered != 0 || job.held("x") != amount || job.waiting("x") != 0)
                throw new AssertionError("A virtual read cannot release storage");
        } else if (sent != 1 || job.waiting("x") != 1 || job.held("x") != amount - (reusable ? 0 : 1) ||
                !host.seen.equals(reusable ? Map.of() : Map.of("x", 1L))) throw new AssertionError(backend);
    }

    private static void inputs() {
        var random = new Random(32191);
        for (int sample = 0; sample < 4096; sample++) {
            var slots = new ArrayList<GraphRecipe.Slot<Integer>>();
            var outputs = new LinkedHashMap<Integer, Long>();
            var expected = new LinkedHashMap<Integer, Long>();
            long batch = sample % 7 + 1;
            outputs.put(6, 1L);
            int count = 1 + random.nextInt(9);
            for (int slot = 0; slot < count; slot++) {
                int key = random.nextInt(5), amount = 1 + random.nextInt(7);
                int type = sample % 2 == 0 ? 0 : random.nextInt(3);
                slots.add(new GraphRecipe.Slot<>(key, amount, slot, type != 0, type == 2));
                if (type == 2) outputs.merge(key, (long) amount, Long::sum);
                else expected.merge(key, type == 0 ? batch * amount : (long) amount, Long::sum);
            }
            var rule = new GraphRecipe<>("make", "make", slots, outputs);
            var escrow = rule.dispatchInputs(batch);
            if (!new ArrayList<>(expected.entrySet()).equals(new ArrayList<>(escrow.entrySet())))
                throw new AssertionError("Escrow differs from physical slots");
            if (!rule.dispatchOutputs(batch).equals(Map.of(6, batch))) throw new AssertionError("Wrong physical output");
            try {
                escrow.put(9, 1L);
                throw new AssertionError("Escrow was mutable");
            } catch (UnsupportedOperationException expectedFailure) {}
            var bank = new ResourceLedger<>(expected);
            bank.takeDispatch(escrow);
            if (!bank.isEmpty()) throw new AssertionError("Unpaid input");
            bank.restore(escrow);
            if (!bank.snapshot().equals(expected)) throw new AssertionError("Lost escrow");
        }
        var bank = new ResourceLedger<>(Map.of("a", 1L));
        var partial = new LinkedHashMap<String, Long>();
        partial.put("a", 1L);
        partial.put("b", 1L);
        try {
            bank.takeDispatch(Collections.unmodifiableMap(partial));
            throw new AssertionError("Partial grant");
        } catch (IllegalStateException insufficient) {
            if (bank.get("a") != 1) throw new AssertionError("Partial debit");
        }
    }

    // Providers can retain the escrow map after a call, even while the
    // same binding receives different grants and old flights complete.
    private static void alternating(GraphJobRuntime.Backend backend) {
        int[] caps = {5, 8, 5, 8, 2, 8, 2, 1, 7, 8, 5, 1, 1, 4};
        long total = Arrays.stream(caps).sum();
        var recipe = new GraphRecipe<>("bind", "machine", List.of(
                new GraphRecipe.Slot<>("tool", 1, 0, true, true),
                new GraphRecipe.Slot<>("feed", 4),
                new GraphRecipe.Slot<>("setting", 1, 2, true),
                new GraphRecipe.Slot<>("feed", 2, 3, true)),
                Map.of("out", 1L, "tool", 1L, "byproduct", 3L));
        var plan = new GraphPlan<>("out", total, false, new PlanStep.Batch("bind", total),
                Map.of("bind", recipe), Map.of("tool", 1L, "feed", 6 * total, "setting", total),
                Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        var job = new GraphJobRuntime<>(plan, plan.initial(), Map.of(), Map.of(), backend);
        var kept = new ArrayList<Map<String, Long>>();
        var adapter = new GraphJobRuntime.Adapter<String>() {
            long previous, delivered;
            public long capacity(GraphRecipe<String> rule, long requested) {
                return Math.min(requested, caps[kept.size()]);
            }
            public GraphJobRuntime.Outcome push(GraphRecipe<String> rule, long runs, Map<String, Long> escrow) {
                if (runs != caps[kept.size()] || job.waiting("out") != previous + runs ||
                        job.waiting("byproduct") != runs * 3) throw new AssertionError("Stale amount");
                kept.add(escrow);
                if (previous != 0 && job.accept("out", previous, false) != previous)
                    throw new AssertionError("Earlier flight lost");
                if (job.accept("byproduct", runs * 3, false) != runs * 3)
                    throw new AssertionError("Lost byproduct");
                var during = job.snapshot();
                if (!during.expected().equals(Map.of("out", runs)) || !during.uncertainInputs().equals(escrow))
                    throw new AssertionError("Mid-push save");
                previous = runs;
                return GraphJobRuntime.Outcome.ACCEPTED;
            }
            public long deliver(String key, long amount) { delivered += amount; return amount; }
            public long refund(String key, long amount) { return amount; }
        };
        for (int t = 0; kept.size() < caps.length && t < 100; t++) job.tick(adapter, t, 3, () -> 0);
        if (kept.size() != caps.length || job.accept("out", adapter.previous, false) != adapter.previous)
            throw new AssertionError("Incomplete batches");
        for (int i = 0; i < caps.length; i++) {
            var escrow = kept.get(i);
            if (!escrow.equals(Map.of("feed", 4L * caps[i] + 2, "setting", 1L)))
                throw new AssertionError("Escrow changed after handoff");
            try {
                escrow.clear();
                throw new AssertionError("Mutable handoff");
            } catch (UnsupportedOperationException expected) { /* immutable */ }
        }
        for (int t = 100; t < 110; t++) job.tick(adapter, t, 8, () -> 0);
        if (job.state() != GraphJobRuntime.State.COMPLETED || adapter.delivered != total)
            throw new AssertionError("Delivery mismatch");
    }

    // Probe the exact boundary of the surplus queue with a return
    // still in flight. A configuration is held once per push, so it
    // cannot be deducted per run from the conservative output bound.
    private static void surplus(GraphJobRuntime.Backend backend, boolean config, int room) {
        var slot = new GraphRecipe.Slot<>("x", 1, 0, config);
        var recipe = new GraphRecipe<>("make", "make", List.of(slot), Map.of("x", 2L, "p", 1L));
        long held = Long.MAX_VALUE - room - 1;
        var plan = new GraphPlan<>("p", 2, false, new PlanStep.Batch("make", 2),
                Map.of("make", recipe), Map.of("x", held + 1), Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        var original = new GraphJobRuntime<>(plan, Map.of("x", held), Map.of("x", 1L), Map.of(), backend);
        for (var job : List.of(original, new GraphJobRuntime<>(original.snapshot()))) {
            var host = new Host() {
                long refund;
                public long capacity(GraphRecipe<String> rule, long requested) { return 0; }
                public long refund(String key, long n) {
                    if (!key.equals("x") || refund != 0) throw new AssertionError("unexpected surplus");
                    refund = n;
                    return 0;
                }
            };
            job.tick(host, 0, 1, () -> 0);
            long expected = room < (config ? 4 : 2) ? held - 2 : 0;
            if (host.refund != expected || job.held("x") != held || job.waiting("x") != 1)
                throw new AssertionError("surplus " + backend + " config=" + config + " room=" + room);
        }
    }

    public static void main(String[] args) {
        for (var backend : GraphJobRuntime.Backend.values()) for (int free = 1; free <= 4; free++) {
            surplus(backend, true, free);
            surplus(backend, false, free);
        }
        for (var backend : GraphJobRuntime.Backend.values()) alternating(backend);
        for (var backend : GraphJobRuntime.Backend.values())
            for (long free = 0; free <= 1; free++) for (boolean read : new boolean[]{false, true})
                space(backend, read, free);
        inputs();
        System.out.println("Verified headroom on both backends and 4096 escrow transactions");
    }
}
