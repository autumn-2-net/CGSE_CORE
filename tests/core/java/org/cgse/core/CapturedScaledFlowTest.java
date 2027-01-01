// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;
import static org.cgse.core.CapturedRecipe.*;

public final class CapturedScaledFlowTest {
    private static PlanningBudget budget() {
        return new PlanningBudget(0, 60_000_000, 60_000_000, 8192, 128L << 20,
                () -> false, System::nanoTime);
    }

    // The third row needs all of block 1, displacing row 1 to block 0
    // and row 0 to block 2. No key is shared by every row.
    private static void order(GraphMode mode, boolean weighted, boolean privateKeys, boolean residue) {
        long[] weights = weighted ? new long[]{40, 20, 10, 8} : new long[]{1, 1, 1, 1};
        int[][] blocks = {{0, 2}, {1, 0}, {1}, {2}};
        int[] witness = {2, 0, 1, 2};
        int width = 32;
        long runs = 1_000_000_000L;
        var inputs = new ArrayList<Input<String>>();
        var stock = new LinkedHashMap<String, Long>();
        for (int row = 0; row < weights.length; row++) {
            var choices = new ArrayList<Candidate<String>>();
            int tail = privateKeys ? row : 0;
            if (privateKeys) {
                choices.add(new Candidate<>(new Amount<>("p" + row, weights[row]), null, false));
                stock.put("p" + row, tail * weights[row]);
            }
            for (int block : blocks[row]) for (int i = 0; i < width; i++) {
                String key = "k" + block + "_" + i;
                long scale = 1 + i % 3, price = weights[row] * scale;
                choices.add(new Candidate<>(new Amount<>(key, price), null, false));
                long n = runs / width - (i == width - 1 ? tail : 0);
                if (block == witness[row])
                    stock.merge(key, n * price + (residue && block == 2 ? scale : 0), Long::sum);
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
            var total = ZERO;
            for (var e : plan.patternTimesExact().entrySet()) {
                String id = e.getKey();
                var ordinal = new BigInteger(id.substring(id.lastIndexOf('#') + 1));
                var slots = domain.resolve(ordinal).slots();
                if (!slots.equals(plan.recipes().get(id).slots())) throw new AssertionError(id);
                for (var slot : slots)
                    used.merge(slot.key(), e.getValue().multiply(valueOf(slot.amount())), BigInteger::add);
                total = total.add(e.getValue());
            }
            if (!total.equals(valueOf(runs)) || !used.equals(plan.initialExact())) throw new AssertionError(total);
            used.forEach((key, n) -> {
                if (n.compareTo(valueOf(stock.get(key))) > 0) throw new AssertionError(key);
            });
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("workspace leak");
    }

    // Generate independent sparse witnesses. Each shared column has the
    // same per-key scale across rows. Integral augmentations are guaranteed
    // by choosing all row totals and key capacities in multiples of 60.
    private static void generated(Random random, boolean weighted) {
        int width = 3 + random.nextInt(16), rows = 3 + random.nextInt(8);
        var stock = new LinkedHashMap<Integer, BigInteger>();
        var replay = new HashMap<Integer, BigInteger>();
        var prices = new ArrayList<Map<Integer, BigInteger>>();
        var picks = new ArrayList<Map<Integer, BigInteger>>();
        var needs = new ArrayList<BigInteger>();
        int[] weights = {3, 4, 5, 6, 10, 12};
        var budget = budget();
        try (var matching = new CapturedStackMatching<>(stock, budget)) {
            for (int row = 0; row < rows; row++) {
                int weight = weighted ? weights[random.nextInt(weights.length)] : 1;
                var costs = new LinkedHashMap<Integer, BigInteger>();
                var need = ZERO;
                for (int key = 0; key < width; key++) {
                    if (key != row % width && key != (row + 1) % width && random.nextBoolean()) continue;
                    // Each row includes two consecutive scales, or scale one.
                    var price = valueOf((key + 1L) * weight);
                    costs.put(key, price);
                    var n = valueOf(1 + random.nextInt(100_000)).multiply(valueOf(weighted ? 60 / weight : 1));
                    stock.merge(key, price.multiply(n), BigInteger::add);
                    need = need.add(n);
                }
                prices.add(costs);
                needs.add(need);
                picks.add(new HashMap<>());
                if (!matching.add(costs.keySet(), ONE, need, picks.get(row), costs))
                    throw new AssertionError(matching.declined());
            }
            replay.putAll(stock);
            while (!matching.step()) {}
            for (int i = 0; i < rows; i++) {
                var costs = prices.get(i);
                if (!picks.get(i).values().stream().reduce(ZERO, BigInteger::add).equals(needs.get(i)))
                    throw new AssertionError("row " + i);
                picks.get(i).forEach((key, n) -> replay.merge(key, costs.get(key).multiply(n).negate(), BigInteger::add));
            }
            if (matching.declined() != null || !replay.equals(stock) || replay.values().stream().anyMatch(n -> n.signum() != 0))
                throw new AssertionError(replay + " " + budget.diagnostics());
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("workspace leak");
    }

    private static void fractional() {
        // A flow can split 4,6,9 into 8 and 11. No subset sums to 8.
        // The closest whole payment uses 9 and 10, needing one extra item.
        var stock = new LinkedHashMap<>(Map.of("a", valueOf(8), "b", valueOf(11)));
        var budget = budget();
        try (var matching = new CapturedStackMatching<>(stock, budget)) {
            for (long price : new long[]{4, 6, 9})
                if (!matching.add(List.of("a", "b"), valueOf(price), ONE, new HashMap<>()))
                    throw new AssertionError(matching.declined());
            while (!matching.step()) {}
            var gap = stock.values().stream().map(n -> n.negate().max(ZERO)).reduce(ZERO, BigInteger::add);
            if (matching.declined() != null || !gap.equals(ONE)) throw new AssertionError(stock);
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("workspace leak");
    }

    public static void main(String[] args) {
        for (var mode : List.of(GraphMode.FULL, GraphMode.ACYCLIC)) for (boolean tail : new boolean[]{false, true}) {
            order(mode, false, tail, false);
            order(mode, true, tail, false);
            order(mode, true, tail, true);
        }
        fractional();
        var random = new Random(20261213L);
        for (int i = 0; i < 256; i++) generated(random, (i & 1) != 0);
        System.out.println("CapturedScaledFlowTest passed (12 orders, 256 sparse witnesses, fractional rejection)");
    }
}
