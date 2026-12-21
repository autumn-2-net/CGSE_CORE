// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Independent reachability oracle for the physical recipe/material graph. */
public final class CountScheduleTopologyTest {
    private static PlanningBudget budget() {
        return new PlanningBudget(0, 2_000_000, 2_000_000, 2_000_000, 64L << 20, () -> false, System::nanoTime, true);
    }

    public static void main(String[] args) {
        Random random = new Random(52718309);
        for (int i = 0; i < 1000; i++) randomGraph(random, i);
        longChain(8192);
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
        boolean[][] path = new boolean[n + m][n + m];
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
                path[n + slot.key()][i] = path[n + slot.key()][n + slot.key()] = true;
            }
            for (int key : out.keySet()) if (!external.contains(key)) {
                path[i][n + key] = path[n + key][n + key] = true;
            }
        }
        for (int k = 0; k < n + m; k++) for (int i = 0; i < n + m; i++) if (path[i][k])
            for (int j = 0; j < n + m; j++) path[i][j] |= path[k][j];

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
        var cancelled = new java.util.concurrent.atomic.AtomicBoolean();
        var budget = new PlanningBudget(0, 10000, 10000, 10000, 1L << 20, cancelled::get, System::nanoTime, true);
        try (var input = CountScheduleInput.fixed(recipes, Map.of(), Map.of("x", 3L), Set.of(), budget)) {
            var topology = new CountScheduleTopology<>(input, new BigInteger[]{BigInteger.ONE, BigInteger.ONE}, budget);
            cancelled.set(true);
            try {
                topology.forOrdering();
                throw new AssertionError("missed cancellation");
            } catch (java.util.concurrent.CancellationException expected) { }
        }
        check(budget.reservedBytes() == 0, "cancelled ordering leak", 0);
    }

    private static void check(boolean value, String message, int sample) {
        if (!value) throw new AssertionError(message + " in sample " + sample);
    }
}
