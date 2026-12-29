// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.cgse.core.GraphJobRuntime.Backend;
import org.cgse.core.GraphJobRuntime.Outcome;

/** A full output can be freed by another recipe, an early refund or a target delivery. */
public final class JitStorageWakeTest implements GraphJobRuntime.Adapter<String> {
    private enum Release { CONSUME, REFUND, DELIVER }
    private static final long MAX = Long.MAX_VALUE;
    private final ArrayDeque<Map<String, Long>> pending = new ArrayDeque<>();
    private GraphJobRuntime<String> runtime;
    private BigInteger exported = BigInteger.ZERO;
    private long delivered, parts, byproducts;
    private int now, second = -1, unlock;
    private boolean delayed;

    public static void main(String[] args) {
        for (var backend : Backend.values()) for (var release : Release.values()) {
            for (int mask = 0; mask < 8; mask++) {
                new JitStorageWakeTest().run(backend, release, (mask & 1) != 0, (mask & 2) != 0, (mask & 4) != 0);
            }
        }
    }

    private void run(Backend backend, Release release, boolean delayed, boolean reverse, boolean restore) {
        this.delayed = delayed;
        unlock = release == Release.CONSUME ? 0 : 3;
        var out = new LinkedHashMap<String, Long>();
        if (reverse) out.put("part", 1L);
        out.put("bulk", MAX);
        out.put("part", 1L);
        var p = new GraphRecipe<>("p", "p", List.of(new GraphRecipe.Slot<>("raw", 1)), out);
        var s = new GraphRecipe<>("s", "s", List.of(new GraphRecipe.Slot<>("bulk", MAX)), Map.of("spent", 1L));
        var make = new PlanStep.Batch("p", 1);
        boolean consume = release == Release.CONSUME, deliverBulk = release == Release.DELIVER;
        var initial = Map.of("raw", 2L);
        var plan = new GraphPlan<>(deliverBulk ? "bulk" : "part", deliverBulk ? MAX : 2, false,
                new PlanStep.Sequence(consume ? List.of(make, new PlanStep.Batch("s", 1), make) : List.of(make, make)),
                consume ? Map.of("p", p, "s", s) : Map.of("p", p), initial,
                Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        runtime = new GraphJobRuntime<>(plan, initial, Map.of(), Map.of(), backend);
        for (; now < 32 && !runtime.finished(); now++) {
            if (restore && now == 1) runtime = new GraphJobRuntime<>(runtime.snapshot());
            while (!pending.isEmpty()) receive(pending.removeFirst());
            runtime.tick(this, now, 16, () -> 0L);
        }
        if (runtime.state() != GraphJobRuntime.State.COMPLETED || runtime.backend() != backend ||
                !pending.isEmpty() || !runtime.expected().isEmpty() || !runtime.owned().isEmpty() ||
                delivered != plan.amount() || parts != 2 || byproducts != (consume ? 1 : 0) ||
                !exported.equals(BigInteger.valueOf(MAX).multiply(BigInteger.valueOf(consume ? 1 : 2))))
            throw new AssertionError("Unbalanced " + backend + " " + release + " " + runtime.reason());
        int freeAt = consume ? (delayed ? 1 : 0) : unlock;
        if (second < freeAt || backend == Backend.JIT_GRAPH && second != freeAt)
            throw new AssertionError(release + " reverse=" + reverse + " due=" + freeAt + " actual=" + second);
    }

    public long capacity(GraphRecipe<String> recipe, long requested) { return requested; }

    public Outcome push(GraphRecipe<String> recipe, long runs, Map<String, Long> inputs) {
        if (runs != 1 || !recipe.inputs().equals(inputs)) throw new AssertionError("Unpaid batch");
        if (recipe.id().equals("p") && runtime.held("raw") == 0) second = now;
        if (delayed) pending.addLast(recipe.executionOutputs());
        else receive(recipe.executionOutputs());
        return Outcome.ACCEPTED;
    }

    private void receive(Map<String, Long> values) {
        values.forEach((key, n) -> {
            if (runtime.accept(key, n, false) != n) throw new AssertionError("Lost " + key);
        });
    }

    public long deliver(String key, long amount) {
        if (!key.equals(runtime.plan().target())) throw new AssertionError("Wrong delivery");
        long paid = refund(key, amount);
        delivered = Math.addExact(delivered, paid);
        return paid;
    }

    public long refund(String key, long amount) {
        if (now < unlock) return 0;
        switch (key) {
            case "bulk" -> exported = exported.add(BigInteger.valueOf(amount));
            case "part" -> parts += amount;
            case "spent" -> byproducts += amount;
            default -> throw new AssertionError("Unspent input");
        }
        return amount;
    }
}
