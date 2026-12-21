// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

import static org.cgse.core.CapturedRecipe.*;

public final class StockLaneTest {
    private static void arithmetic() {
        var random = new Random(137);
        for (int lanes = 2; lanes <= 63; lanes++) {
            int width = StockLanes.width(lanes);
            long mask = (1L << width) - 1;
            for (int sample = 0; sample < 1024; sample++) {
                long a = 0, b = 0, sum = 0, difference = 0, high = 0, paid = 0;
                boolean carry = false, borrow = false;
                for (int i = 0; i < lanes; i++) {
                    long x = random.nextLong() & mask, y = random.nextLong() & mask;
                    if (sample % 4 == 0) y = x;
                    if (sample % 4 == 1) y = mask - x;
                    if (sample % 4 == 2) x = i == sample % lanes ? 0 : mask;
                    int shift = i * width;
                    a |= x << shift;
                    b |= y << shift;
                    long top = 1L << (shift + width - 1);
                    high |= top;
                    if (x >= y) paid |= top;
                    carry |= x + y > mask;
                    borrow |= x < y;
                    sum |= ((x + y) & mask) << shift;
                    difference |= ((x - y) & mask) << shift;
                }
                if (StockLanes.sum(a, b, high) != (carry ? -1 : sum)
                        || StockLanes.difference(a, b, high) != (borrow ? -1 : difference)
                        || StockLanes.atLeast(a, b, high) != paid)
                    throw new AssertionError(lanes + " lanes, sample " + sample);
            }
        }
    }

    private static void variableWidths() {
        var random = new Random(21839);
        for (int test = 0; test < 8000; test++) {
            long a = 0, b = 0, high = 0, paid = 0, expanded = 0, sum = 0, rest = 0;
            boolean carry = false, borrow = false;
            int bits = test % 2 == 0 ? 63 : 2 + random.nextInt(62);
            for (int shift = 0; shift < bits;) {
                int width = Math.min(bits - shift, 1 + random.nextInt(31));
                long mask = (1L << width) - 1;
                long x = random.nextLong() & mask;
                long y = random.nextLong() & mask;
                if (test % 4 == 0) y = x;
                if (test % 4 == 1) y = mask - x;
                long top = 1L << (shift + width - 1);
                high |= top;
                a |= x << shift;
                b |= y << shift;
                if (x >= y) {
                    paid |= top;
                    expanded |= mask << shift;
                }
                carry |= x + y > mask;
                borrow |= x < y;
                sum |= ((x + y) & mask) << shift;
                rest |= ((x - y) & mask) << shift;
                shift += width;
            }
            if (StockLanes.sum(a, b, high) != (carry ? -1 : sum)
                    || StockLanes.difference(a, b, high) != (borrow ? -1 : rest)
                    || StockLanes.atLeast(a, b, high) != paid
                    || StockLanes.expand(paid, high) != expanded)
                throw new AssertionError("variable fields " + test);
        }
    }

    private static Candidate<String> option(String key, long n) {
        return new Candidate<>(new Amount<>(key, n), null, false);
    }

    private static void binding() {
        // A long sequence of alternative slots with just one payable choice.
        // Deterministic slots between them have radix one and still consume B.
        int pairs = 113;
        var inputs = new ArrayList<Input<String>>();
        long unit = 5_001_003_307L;
        for (int i = 0; i < pairs; i++) {
            inputs.add(new Input<>(1, List.of(option("A", 1), option("B", unit))));
            inputs.add(new Input<>(1, List.of(option("B", unit))));
        }
        var recipe = new CapturedRecipe<>(inputs, List.of(new Amount<>("T", 1)), false, false);
        var catalog = List.of(new CapturedCatalog.Entry<>("r", "r", recipe));
        var stock = Map.of("T", 7L, "B", unit * 2 * pairs + 3);
        for (long seed : new long[]{3, 4}) {
            var budget = new PlanningBudget(0, 100_000, 100_000, 8192, 4L << 20, () -> false, System::nanoTime, true);
            try (var search = CapturedStockFrontier.begin(catalog, 1, i -> i, Set.of("T", "B", "A"),
                    Map.of("B", unit), "T", 1, stock, Set.of(), Map.of("B", seed), true, budget, 80_000)) {
                while (!search.step()) {}
                if (seed == 4) {
                    if (!search.path().isEmpty()) throw new AssertionError("consumed final reserve");
                } else {
                    if (search.path().size() != 1) throw new AssertionError("lost wide binding");
                    var ordinal = search.path().get(0).ordinal();
                    if (!ordinal.equals(BigInteger.ONE.shiftLeft(pairs).subtract(BigInteger.ONE)))
                        throw new AssertionError(ordinal);
                    try (var domain = new CapturedRecipeDomain<>(recipe, budget)) {
                        var slots = domain.resolve(ordinal).slots();
                        if (slots.size() != 2 * pairs) throw new AssertionError(slots);
                        for (var debit : slots)
                            if (!debit.key().equals("B") || debit.amount() != unit) throw new AssertionError(debit);
                    }
                }
            }
            if (budget.reservedBytes() != 0) throw new AssertionError("workspace not released");
        }
    }

    // Same problem under a different unit for each item, including the
    // delivered product. Sub-lot dust can never enable an extra recipe.
    private static void units() {
        var random = new Random(8831);
        for (int test = 0; test < 24; test++) {
            var lot = new LinkedHashMap<String, Long>();
            for (var key : List.of("A", "B", "C", "X", "Y", "T"))
                lot.put(key, test == 0 ? 1L : 20_000_000_000L + random.nextInt(100_000));
            var stock = Map.of("A", 4 * lot.get("A") - 1, "B", 3 * lot.get("B"), "C", lot.get("C"));
            var rules = new ArrayList<GraphRecipe<String>>();
            // A -> X, XC -> YC, A -> X, CXY -> XYY, YX -> XT, YX -> T.
            for (var pair : List.of("B:C", "XYC:X", "YX:T", "XC:CY", "A:X", "AX:XX", "YX:XT", "Y:X", "CXY:XYY")) {
                var ports = pair.split(":");
                var ins = new ArrayList<GraphRecipe.Slot<String>>();
                var outs = new LinkedHashMap<String, Long>();
                for (var item : ports[0].split("")) ins.add(new GraphRecipe.Slot<>(item, lot.get(item)));
                for (var item : ports[1].split("")) outs.merge(item, lot.get(item), Math::addExact);
                rules.add(new GraphRecipe<>(pair, pair, ins, outs));
            }
            if (test > 0) Collections.shuffle(rules, random);
            var budget = new PlanningBudget(0, 50_000, 50_000, 8192, 32L << 20, () -> false, System::nanoTime, true);
            var planner = new GraphPlanner<>(new GraphCompiler<>(rules));
            var plan = planner.plan("T", 2 * lot.get("T"), stock, false, true, budget);
            if (!plan.feasible() || !plan.missingExact().isEmpty()) throw new AssertionError(budget.diagnostics());
            PlanVerifier.verify(plan);
            PlanVerifier.verifyRuntimeInventory(plan);
            plan.initialExact().forEach((k, n) -> {
                if (n.compareTo(BigInteger.valueOf(stock.getOrDefault(k, 0L))) > 0) throw new AssertionError(k);
            });
            if (budget.reservedBytes() != 0) throw new AssertionError("unit conversion");
        }
    }

    public static void main(String[] args) {
        arithmetic();
        variableWidths();
        binding();
        units();
    }
}
