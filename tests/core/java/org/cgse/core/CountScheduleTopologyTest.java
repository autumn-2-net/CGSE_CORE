// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Independent reachability oracle for the physical recipe/material graph. */
public final class CountScheduleTopologyTest {
    private static PlanningBudget budget() {
        return new PlanningBudget(0, 2_000_000, 2_000_000, 2_000_000, 64L << 20, () -> false, System::nanoTime);
    }

    public static void main(String[] args) {
        Random random = new Random(52718309);
        for (int i = 0; i < 1000; i++) randomGraph(random, i);
        longChain(8192);
        openingChain(155);
        configurations();
        paidOrdering();
        System.out.println("CountScheduleTopologyTest passed 1000 reachability graphs, deep chain and configuration inputs");
    }

    private static void randomGraph(Random random, int sample) {
        int n = random.nextInt(18) + 1, m = random.nextInt(16) + 1;
        var recipes = new ArrayList<GraphRecipe<Integer>>();
        var external = new HashSet<Integer>();
        for (int k = 0; k < m; k++) if (random.nextInt(7) == 0) external.add(k);
        var counts = new BigInteger[n];
        boolean[][] path = new boolean[n + m][n + m], net = new boolean[n + m][n + m];
        for (int i = 0; i < n; i++) {
            var slots = new ArrayList<GraphRecipe.Slot<Integer>>();
            var out = new LinkedHashMap<Integer, Long>();
            for (int j = random.nextInt(6); j > 0; j--) slots.add(new GraphRecipe.Slot<>(random.nextInt(m), 1));
            for (int j = 1 + random.nextInt(3); j > 0; j--) out.merge(random.nextInt(m), 1L, Long::sum);
            recipes.add(new GraphRecipe<>("r" + i, "r" + i, slots, out));
            counts[i] = BigInteger.valueOf(random.nextInt(4));
            path[i][i] = true;
            if (counts[i].signum() == 0) continue;
            for (var slot : slots) if (!external.contains(slot.key())) {
                path[n + slot.key()][i] = path[n + slot.key()][n + slot.key()] = net[n + slot.key()][i] = true;
            }
            for (int key : out.keySet()) if (!external.contains(key)) {
                path[i][n + key] = path[n + key][n + key] = true;
                long spent = slots.stream().filter(s -> s.key() == key).mapToLong(GraphRecipe.Slot::amount).sum();
                if (out.get(key) > spent) net[i][n + key] = true;
            }
        }
        for (var reach : List.of(path, net))
            for (int k = 0; k < n + m; k++) for (int i = 0; i < n + m; i++) if (reach[i][k])
                for (int j = 0; j < n + m; j++) reach[i][j] |= reach[k][j];

        var budget = budget();
        long bytes = budget.availableBytes();
        try (var input = CountScheduleInput.fixed(recipes, Map.of(), Map.of(), external, budget);
             var topology = new CountScheduleTopology<>(input, counts, budget, true)) {
            while (!topology.step()) { }
            var groups = Arrays.copyOf(topology.result(), n + m);
            for (int k = 0; k < m; k++) groups[n + k] = topology.component(k);
            for (int i = 0; i < n + m; i++) {
                check((groups[i] >= 0) == path[i][i], "wrong vertex domain", sample);
                for (int j = 0; j < n + m; j++) if (path[i][i] && path[j][j]) {
                    check((groups[i] == groups[j]) == (path[i][j] && path[j][i]), "wrong SCC", sample);
                    if (path[i][j]) check(groups[i] <= groups[j], "wrong dependency order", sample);
                }
            }
        }
        try (var input = CountScheduleInput.fixed(recipes, Map.of(), Map.of(), external, budget);
             var supply = CountScheduleTopology.netSupply(input, counts, budget)) {
            while (!supply.step()) { }
            for (int i = 0; i < n; i++) for (int k = 0; k < m; k++)
                check(supply.connected(i, k) == (net[i][n + k] && net[n + k][i]), "wrong net SCC", sample);
        }
        check(bytes == budget.availableBytes(), "leak", sample);
    }

    private static void longChain(int length) {
        var recipes = new ArrayList<GraphRecipe<Integer>>(length);
        var counts = new BigInteger[length];
        for (int i = 0; i < length; i++) {
            recipes.add(new GraphRecipe<>("r" + i, "r" + i, List.of(new GraphRecipe.Slot<>(i, 1)), Map.of(i + 1, 1L)));
            counts[i] = BigInteger.ONE;
        }
        var budget = budget();
        long bytes = budget.availableBytes();
        try (var input = CountScheduleInput.fixed(recipes, Map.of(length, BigInteger.ONE), Map.of(0, 1L), Set.of(), budget);
             var topology = new CountScheduleTopology<>(input, counts, budget, true)) {
            while (!topology.step()) { }
            var groups = topology.result();
            for (int i = 0; i < length; i++) {
                check(topology.component(i) < groups[i] && groups[i] < topology.component(i + 1), "chain", i);
            }
        }
        check(bytes == budget.availableBytes(), "chain leak", length);
    }

    private static void openingChain(int length) {
        // A sink competes for the only start of a long return path.
        var recipes = new ArrayList<GraphRecipe<Integer>>();
        recipes.add(new GraphRecipe<>("sink", "sink", List.of(new GraphRecipe.Slot<>(0, 1)), Map.of(length, 1L)));
        for (int i = 0; i < length; i++)
            recipes.add(new GraphRecipe<>("r" + i, "r" + i, List.of(new GraphRecipe.Slot<>(i, i == 0 ? 2 : 1)),
                    i + 1 == length ? Map.of(0, 3L) : Map.of(i + 1, 1L)));
        var remaining = new BigInteger[recipes.size()];
        Arrays.fill(remaining, BigInteger.ONE);
        remaining[0] = BigInteger.valueOf(4);
        var held = new HashMap<Integer, BigInteger>();
        held.put(0, remaining[0]);
        var budget = budget();
        try (var input = CountScheduleInput.fixed(recipes, Map.of(), Map.of(0, 4L), Set.of(), budget);
             var order = new CountScheduleOrder<>(input, recipes.stream().map(SequenceSummary::recipe).toList(), budget)) {
            while (Arrays.stream(remaining).anyMatch(v -> v.signum() > 0)) {
                int i;
                do { i = order.choose(held, remaining, new BitSet()); } while (i == CountScheduleOrder.PENDING);
                check(i >= 0 && remaining[i].signum() > 0, "opening lost", length);
                var capacity = remaining[i];
                for (var debit : recipes.get(i).inputs().entrySet()) {
                    var current = held.getOrDefault(debit.getKey(), BigInteger.ZERO);
                    capacity = capacity.min(current.divide(BigInteger.valueOf(debit.getValue())));
                }
                var runs = order.batch(i, capacity, held, remaining);
                check(runs.signum() > 0 && runs.compareTo(remaining[i]) <= 0, "incorrect lot", length);
                remaining[i] = remaining[i].subtract(runs);
                for (var debit : recipes.get(i).inputs().entrySet()) {
                    var balance = held.merge(debit.getKey(), runs.multiply(BigInteger.valueOf(-debit.getValue())), BigInteger::add);
                    check(balance.signum() >= 0, "borrowed later output", length);
                }
                recipes.get(i).outputs().forEach((k, v) -> held.merge(k, runs.multiply(BigInteger.valueOf(v)), BigInteger::add));
            }
            check(held.get(length).equals(BigInteger.valueOf(4)) && held.get(0).equals(BigInteger.ONE), "delivery", length);
        }
        check(budget.reservedBytes() == 0, "return path leak", length);
    }

    private static void configurations() {
        var budget = budget();
        for (boolean external : List.of(true, false)) for (boolean reusable : List.of(true, false)) {
            var recipe = new GraphRecipe<>("r", "r", List.of(new GraphRecipe.Slot<>("k", 1, 0, true, reusable)),
                    reusable ? Map.of("out", 1L, "k", 1L) : Map.of("out", 1L));
            try (var input = CountScheduleInput.fixed(List.of(recipe), Map.of(), Map.of(), external ? Set.of("k") : Set.of(), budget);
                 var topology = new CountScheduleTopology<>(input, new BigInteger[]{BigInteger.ONE}, budget, true)) {
                while (!topology.step()) { }
                check((topology.result() != null) == (external || reusable), "configuration", 0);
            }
        }
    }

    private static void paidOrdering() {
        var recipes = List.of(
                new GraphRecipe<>("loss", "loss", List.of(new GraphRecipe.Slot<>("x", 2)), Map.of("y", 1L)),
                new GraphRecipe<>("read", "read", List.of(new GraphRecipe.Slot<>("x", 1)), Map.of("x", 1L, "z", 1L)));
        // Even if the loss exactly exhausts x, the subsequent read still
        // needs one x. With one extra unit, either ordering is possible.
        for (long stock : new long[]{2, 3, Long.MAX_VALUE}) {
            for (BigInteger n : List.of(BigInteger.ONE, BigInteger.ONE.shiftLeft(62), BigInteger.ONE.shiftLeft(90))) {
                var counts = new BigInteger[]{n, BigInteger.ONE};
                var budget = budget();
                try (var input = CountScheduleInput.fixed(recipes, Map.of(), Map.of("x", stock), Set.of(), budget);
                     var raw = new CountScheduleTopology<>(input, counts, budget);
                     var ordered = new CountScheduleTopology<>(input, counts, budget).forOrdering()) {
                    while (!raw.step()) { }
                    while (!ordered.step()) { }
                    boolean funded = n.shiftLeft(1).add(BigInteger.ONE).compareTo(BigInteger.valueOf(stock)) <= 0;
                    check(raw.component("x") == raw.result()[1], "lost physical self loop", 0);
                    check((ordered.component("x") != ordered.result()[1]) == funded, "incorrect funded debit", 0);
                }
                check(budget.reservedBytes() == 0, "ordering leak", 0);
            }
        }
        // Selecting the heuristic may stay lazy. Cancellation must interrupt
        // its actual construction and release partial debit and SCC storage.
        for (boolean immediately : List.of(true, false)) {
            var owner = new PlanningBudget[1];
            long[] stop = {Long.MAX_VALUE};
            var budget = new PlanningBudget(0, 10000, 10000, 10000, 1L << 20,
                    () -> owner[0] != null && owner[0].searchWork() >= stop[0], System::nanoTime);
            owner[0] = budget;
            try (var input = CountScheduleInput.fixed(recipes, Map.of(), Map.of("x", 3L), Set.of(), budget);
                 var topology = new CountScheduleTopology<>(input, new BigInteger[]{BigInteger.ONE, BigInteger.ONE}, budget)) {
                stop[0] = budget.searchWork() + (immediately ? 0 : 1);
                try {
                    topology.forOrdering();
                    while (!topology.step()) { }
                    throw new AssertionError("missed cancellation");
                } catch (java.util.concurrent.CancellationException expected) {
                    check(topology.result() == null, "partial order escaped cancellation", 0);
                }
            }
            check(budget.reservedBytes() == 0, "cancelled ordering leak", 0);
        }
    }

    private static void check(boolean value, String message, int sample) {
        if (!value) throw new AssertionError(message + " in sample " + sample);
    }
}
