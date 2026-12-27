// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** Every material lookup on a receipt is an independent pre- or post-commit failure point. */
public final class ReceiptAtomicityTest implements GraphJobRuntime.Adapter<ReceiptAtomicityTest.Key> {
    private enum Order { SPLIT, EXTERNAL, PARTIAL, SUBSTITUTE, SYNCHRONOUS }
    private int nth, reads;
    private final Order order;
    private final Key raw = new Key("raw"), goal = new Key("goal"), spent = new Key("spent");
    private GraphJobRuntime<Key> job;
    private long pushed, delivered;
    private final int fault;

    final class Key {
        final String id;
        Key(String name) { id = name; }
        @Override public String toString() { return id; }
        @Override public int hashCode() {
            if (nth > 0 && ++reads == nth) throw new IllegalStateException("material-read");
            return id.hashCode();
        }
    }

    private ReceiptAtomicityTest(Order order, int fault) {
        this.order = order;
        this.fault = fault;
    }

    private void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(order + "#" + fault + " " + message);
    }

    public long capacity(GraphRecipe<Key> recipe, long runs) { return 1; }

    public List<OutputObligations.ReturnChoice<Key>> returnChoices(GraphRecipe<Key> recipe, long runs) {
        if (order != Order.SUBSTITUTE) return List.of();
        return List.of(new OutputObligations.ReturnChoice<>(0, spent, Set.of(raw, spent), runs));
    }

    public GraphJobRuntime.Outcome push(GraphRecipe<Key> recipe, long n, Map<Key, Long> escrow) {
        check(n == 1 && escrow.equals(Map.of(raw, 1L)), "escrow");
        pushed++;
        if (order == Order.SYNCHRONOUS) collect(goal, 1);
        return GraphJobRuntime.Outcome.ACCEPTED;
    }

    public long deliver(Key key, long count) {
        check(key == goal, "wrong delivery");
        delivered += count;
        return count;
    }

    public long refund(Key key, long count) { throw new AssertionError("surplus " + key); }

    private void collect(Key key, long amount) {
        var old = job.owned();
        var expected = job.expected();
        var flights = job.inFlight();
        var supply = job.externalWaiting();
        var version = job.version();
        long due = job.receivable(key);
        check(job.accept(key, amount, true) == amount, "simulation");
        long accepted;
        nth = fault;
        try {
            accepted = job.accept(key, amount, false);
        } catch (IllegalStateException e) {
            nth = 0;
            if (!"material-read".equals(e.getMessage())) throw e;
            check(job.version() == version && job.owned().equals(old) && job.expected().equals(expected) &&
                    job.inFlight().equals(flights) && job.externalWaiting().equals(supply) &&
                    !job.needsStateReplan() && job.receivable(key) == due, "partial receipt before acknowledgement");
            if (order != Order.SYNCHRONOUS) {
                var restored = new GraphJobRuntime<>(job.snapshot());
                check(restored.accept(key, amount, false) == amount && restored.receivable(key) == due - amount,
                        "receipt on restored owner");
            }
            accepted = job.accept(key, amount, false);
        } finally {
            nth = 0;
        }
        check(accepted == amount && job.receivable(key) == due - accepted, "payment count");
    }

    private int run(GraphJobRuntime.Backend backend, boolean replan) {
        boolean split = order == Order.SPLIT || order == Order.PARTIAL;
        long runs = split ? 2 : 1, yield = order == Order.PARTIAL ? 2 : 1;
        var held = Map.of(raw, runs);
        var supply = order == Order.EXTERNAL ? Map.of(goal, 1L) : Map.<Key, Long>of();
        var stock = new LinkedHashMap<>(held);
        stock.putAll(supply);
        var amount = runs * yield + supply.size();
        var outputs = order == Order.SUBSTITUTE ? Map.of(goal, 1L, spent, 1L) : Map.of(goal, yield);
        var recipe = new GraphRecipe<>("M", "M", List.of(new GraphRecipe.Slot<>(raw, 1, 0)), outputs);
        var plan = new GraphPlan<>(goal, amount, false, new PlanStep.Batch("M", runs),
                Map.of("M", recipe), stock, Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        PlanVerifier.verify(plan);
        job = new GraphJobRuntime<>(plan, held, supply, Map.of(), backend);
        for (long tick = 0; tick < 10 && pushed < runs; tick++) job.tick(this, tick, 1);
        check(pushed == runs, "dispatch");
        var token = replan ? job.beginReplan() : null;
        if (order == Order.SUBSTITUTE) {
            collect(raw, 1);
            check(job.needsStateReplan() && job.owned().equals(Map.of(raw, 1L)) &&
                    job.expected().equals(Map.of(goal, 1L)) && job.accept(goal, 1, false) == 1, "substitution");
            var restored = new GraphJobRuntime<>(job.snapshot());
            check(restored.needsStateReplan() && restored.owned().equals(Map.of(raw, 1L, goal, 1L)) &&
                    restored.inFlight().isEmpty() && restored.expected().isEmpty(), "substituted save");
            return reads;
        }
        if (order != Order.SYNCHRONOUS) collect(goal, order == Order.PARTIAL ? amount - 1 : amount);
        if (order == Order.PARTIAL)
            check(job.inFlight().equals(Map.of(goal, 1L)) && job.accept(goal, 1, false) == 1, "tail");
        check(job.accept(goal, amount, false) == 0 && job.externalWaiting().isEmpty(), "double receipt");
        if (token != null) {
            check(job.forecastInventory().equals(token.forecast()), "replan drift");
            job.abortReplan(token.epoch(), "");
        }
        for (long tick = 11; tick < 16 && !job.finished(); tick++) job.tick(this, tick, 4);
        check(job.finished() && pushed == runs && delivered == amount && job.owned().isEmpty() &&
                job.inFlight().isEmpty() && job.expected().isEmpty(), "balance");
        return reads;
    }

    public static void main(String[] args) {
        for (var backend : GraphJobRuntime.Backend.values()) for (var order : Order.values()) {
            if (args.length > 0 && !args[0].equals(order.name())) continue;
            for (boolean pending : List.of(false, true)) {
                if (pending && (order == Order.SUBSTITUTE || order == Order.SYNCHRONOUS)) continue;
                int positions = new ReceiptAtomicityTest(order, Integer.MAX_VALUE).run(backend, pending);
                if (positions == 0) throw new AssertionError("empty audit");
                for (int i = 1; i <= positions; i++) new ReceiptAtomicityTest(order, i).run(backend, pending);
                System.out.println(backend + " " + order + " replan=" + pending + " lookups=" + positions);
            }
        }
    }
}
