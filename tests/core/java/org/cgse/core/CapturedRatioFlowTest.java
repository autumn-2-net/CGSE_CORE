// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;
import static org.cgse.core.CapturedRecipe.*;

public final class CapturedRatioFlowTest {
    private static PlanningBudget budget() {
        return new PlanningBudget(0, 60_000_000, 60_000_000, 8192, 128L << 20,
                () -> false, System::nanoTime);
    }

    // Each block is shared by two rows. Its common scale may be a
    // fraction, or may have factors absent from other blocks of a row.
    private static void order(GraphMode mode, boolean tail, int[] weights, int[] factors) {
        int[][] blocks = {{0, 2}, {1, 0}, {1}, {2}};
        int[] witness = {2, 0, 1, 2};
        int width = 32;
        long runs = 1_000_000_000L;
        var inputs = new ArrayList<Input<String>>();
        var stock = new LinkedHashMap<String, Long>();
        for (int row = 0; row < weights.length; row++) {
            var choices = new ArrayList<Candidate<String>>();
            if (tail) {
                choices.add(new Candidate<>(new Amount<>("p" + row, weights[row]), null, false));
                stock.put("p" + row, (long) row * weights[row]);
            }
            for (int block : blocks[row]) for (int k = 0; k < width; k++) {
                String key = "k" + block + "_" + k;
                long price = weights[row] * (1 + k % 3);
                int factor = factors[block];
                price = factor < 0 ? price / -factor : price * factor;
                choices.add(new Candidate<>(new Amount<>(key, price), null, false));
                long count = runs / width - (tail && k == width - 1 ? row : 0);
                if (witness[row] == block) stock.merge(key, count * price, Long::sum);
            }
            inputs.add(new Input<>(1, choices, InputMode.INDIVISIBLE));
        }
        var recipe = new CapturedRecipe<>(inputs, List.of(new Amount<>("T", 1)), false, false);
        var catalog = new CapturedCatalog<>(List.of(new CapturedCatalog.Entry<>("T", "T", recipe)));
        var budget = budget();
        try (var work = catalog.begin("T", runs, stock, true, true, budget)
                .graphMode(mode).conditionalPreviews(true);
             var domain = recipe.domain(budget)) {
            while (!work.step()) {}
            var plan = work.result().plan();
            if (!plan.status().executable() || !plan.missingExact().isEmpty() || budget.nodes() > 100_000)
                throw new AssertionError(mode + " " + plan.status() + " " + budget.diagnostics());
            PlanVerifier.verifyRuntimeInventory(plan);
            var used = new HashMap<String, BigInteger>();
            var fired = ZERO;
            for (var e : plan.patternTimesExact().entrySet()) {
                String id = e.getKey();
                var ordinal = new BigInteger(id.substring(id.lastIndexOf('#') + 1));
                var slots = domain.resolve(ordinal).slots();
                if (!slots.equals(plan.recipes().get(id).slots())) throw new AssertionError(id);
                for (var slot : slots)
                    used.merge(slot.key(), e.getValue().multiply(valueOf(slot.amount())), BigInteger::add);
                fired = fired.add(e.getValue());
            }
            if (!fired.equals(valueOf(runs)) || !used.equals(plan.initialExact())) throw new AssertionError(fired);
            used.forEach((key, n) -> {
                if (n.compareTo(valueOf(stock.get(key))) > 0) throw new AssertionError(key);
            });
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("workspace leak");
    }

    // A cycle of ratios with two different paths to each row. Every
    // demand and every total capacity in flow units is a multiple of 210,
    // the lcm of the four weights. Price residues cannot fund any stack.
    private static void cycle(Random random) {
        int[] weight = {6, 10, 15, 21};
        int[] denominator = {2, 5, 3, 3};
        var stock = new LinkedHashMap<Integer, BigInteger>();
        var replay = new HashMap<Integer, BigInteger>();
        var costs = new ArrayList<Map<Integer, BigInteger>>();
        var picks = new ArrayList<Map<Integer, BigInteger>>();
        var needs = new ArrayList<BigInteger>();
        var budget = budget();
        try (var matching = new CapturedStackMatching<>(stock, budget)) {
            for (int row = 0; row < weight.length; row++) {
                var keys = new ArrayList<Integer>();
                for (int k = 0; k < 32; k++)
                    if (k % 4 == row || (k + 1) % 4 == row) keys.add(k);
                Collections.shuffle(keys, random);
                var prices = new LinkedHashMap<Integer, BigInteger>();
                var need = ZERO;
                for (int k : keys) {
                    int scale = 1 + k / 4;
                    var price = valueOf(weight[row] * scale / denominator[k % 4]);
                    var count = valueOf(1 + random.nextInt(100_000)).multiply(valueOf(210 / weight[row]));
                    prices.put(k, price);
                    stock.putIfAbsent(k, valueOf(random.nextInt(scale)));
                    stock.merge(k, count.multiply(price), BigInteger::add);
                    need = need.add(count);
                }
                costs.add(prices);
                picks.add(new LinkedHashMap<>());
                needs.add(need);
                if (!matching.add(keys, ONE, need, picks.get(row), prices)) throw new AssertionError(matching.declined());
            }
            replay.putAll(stock);
            while (!matching.step()) {}
            for (int i = 0; i < weight.length; i++) {
                if (!picks.get(i).values().stream().reduce(ZERO, BigInteger::add).equals(needs.get(i)))
                    throw new AssertionError("row " + i);
                var prices = costs.get(i);
                picks.get(i).forEach((k, n) -> replay.merge(k, prices.get(k).multiply(n).negate(), BigInteger::add));
            }
            if (matching.declined() != null || !replay.equals(stock) || replay.values().stream().anyMatch(n -> n.signum() < 0))
                throw new AssertionError(replay + " " + budget.diagnostics());
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("workspace leak");
    }

    public static void main(String[] args) {
        for (var mode : List.of(GraphMode.FULL, GraphMode.ACYCLIC)) for (boolean tail : new boolean[]{false, true}) {
            order(mode, tail, new int[]{40, 20, 10, 8}, new int[]{2, 3, 5});
            order(mode, tail, new int[]{40, 20, 10, 8}, new int[]{-2, -5, -4});
            // Integral scales but one or two split rows in block 2.
            order(mode, tail, new int[]{35, 17, 7, 5}, new int[]{1, 1, 1});
            order(mode, tail, new int[]{37, 17, 7, 11}, new int[]{1, 1, 1});
        }
        var random = new Random(20261213L);
        for (int i = 0; i < 128; i++) cycle(random);
        System.out.println("CapturedRatioFlowTest passed (16 orders, 128 ratio cycles)");
    }
}
