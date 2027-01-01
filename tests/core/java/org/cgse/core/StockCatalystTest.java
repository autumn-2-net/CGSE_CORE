// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static org.cgse.core.CapturedRecipe.*;

/** A catalyst returns after all debits, including other slots in this firing. */
public final class StockCatalystTest {
    private static void check(boolean ok, Object detail) {
        if (!ok) throw new AssertionError(detail);
    }

    private static Candidate<String> tool(String key) {
        return new Candidate<>(new Amount<>(key, 1), key, false);
    }

    private static void test(List<Input<String>> inputs, Map<String, Long> stock, int amount, int expected) {
        var recipe = new CapturedRecipe<>(inputs, List.of(new Amount<>("T", 1)), true, false);
        var catalog = List.of(new CapturedCatalog.Entry<>("r", "r", recipe));
        for (boolean fund : List.of(false, true)) {
            var budget = new PlanningBudget(0, 80_000, 80_000, 8192, 4L << 20, () -> false, System::nanoTime);
            // Omitted return options must not imply stock coverage, even when
            // this is the only pattern and the raw stock tier is exhausted.
            var credit = new CapturedStockFrontier.Funding<>(Set.of("T", "H", "M"), Map.of(), true);
            try (var walk = CapturedStockFrontier.begin(catalog, 1, i -> i,
                    Set.of("T", "H", "M", "A"), Map.of(), "T", amount, stock, fund ? credit : null,
                    Set.of(), Map.of(), true, budget)) {
                check(walk != null, stock);
                while (!walk.step()) {}
                check(!walk.stockExhausted(), "unsupported coverage");
                check(walk.path().isEmpty() == (expected < 0), budget.diagnostics() + stock + inputs);
                if (expected < 0) continue;
                var held = new HashMap<>(stock);
                try (var d = recipe.domain(budget)) {
                    for (var step : walk.path()) {
                        check(step.ordinal().equals(BigInteger.valueOf(expected)), step);
                        check(step.width() == 0, step);
                        var bound = d.resolve(step.ordinal());
                        for (int n = step.firings().intValueExact(); n > 0; --n) {
                            for (var debit : bound.slots()) {
                                long rest = held.merge(debit.key(), -debit.amount(), Math::addExact);
                                check(rest >= 0, debit);
                            }
                            bound.outputs().forEach((k, v) -> held.merge(k, v, Math::addExact));
                        }
                    }
                }
                check(held.get("T") == amount && held.getOrDefault("H", 0L).equals(stock.getOrDefault("H", 0L)) &&
                        held.getOrDefault("M", 0L).equals(stock.getOrDefault("M", 0L)), held);
            } finally {
                check(budget.reservedBytes() == 0, budget.reservedBytes());
            }
        }
    }

    // Each positive entry is a new input key, each negative entry its
    // two-unit stack. Keys 5 and 6 are returned after all debits.
    private static CapturedCatalog.Entry<Integer> rule(String name, int out, int[]... slots) {
        var inputs = new ArrayList<Input<Integer>>();
        for (int[] slot : slots) {
            var options = new ArrayList<Candidate<Integer>>();
            for (int item : slot) {
                int key = Math.abs(item);
                options.add(new Candidate<>(new Amount<>(key, item < 0 ? 2 : 1), key >= 5 ? key : null, false));
            }
            inputs.add(new Input<>(1, options, InputMode.INDIVISIBLE));
        }
        return new CapturedCatalog.Entry<>(name, name,
                new CapturedRecipe<>(inputs, List.of(new Amount<>(out, 1)), true, false));
    }

    // Spend one 3 on a 1, then three 4 and three 1 in separate firings.
    // The one 5 in stock starts both, so the deficit is zero.
    private static void lowBudget() {
        var rules = new ArrayList<>(List.of(
                rule("r0", 2, new int[]{-4, -3}, new int[]{4}, new int[]{6}),
                rule("r1", 1, new int[]{-4, 3}),
                rule("r2", 1, new int[]{3, 4}, new int[]{3}),
                rule("r3", 0, new int[]{-4, -1}, new int[]{4, 1, 2}, new int[]{5})));
        var stock = new LinkedHashMap<Integer, Long>();
        for (long amount : new long[]{2, 0, 3, 3, 1, 0}) stock.put(stock.size()+1, amount);
        for (int order = 0; order < 2; order++) {
            var budget = new PlanningBudget(0, 2800, 2800, 8192, 64L << 20, () -> false, System::nanoTime);
            var work = new CapturedCatalog<>(rules).begin(0, 2, stock, true, true, budget);
            var result = PlanRetention.solve(work, budget).plan();
            check(result.status().executable() && result.missingExact().isEmpty(), budget.diagnostics());
            check(budget.reservedBytes() == 0, budget.reservedBytes());
            Collections.reverse(rules);
        }
    }

    public static void main(String[] args) {
        lowBudget();
        var raw = new Candidate<>(new Amount<>("A", 1), null, false);
        var material = new Input<>(1, List.of(raw));
        var h = tool("H");
        var m = tool("M");
        var fixed = new Input<>(1, List.of(h));
        var choice = new Input<>(1, List.of(h, m));
        test(List.of(material, fixed), Map.of("A", 3L, "H", 1L), 3, 0);
        test(List.of(material, choice), Map.of("A", 3L, "M", 1L), 3, 1);
        test(List.of(material, choice), Map.of("A", 3L), 3, -1);
        test(List.of(material, choice, choice), Map.of("A", 3L, "H", 1L, "M", 1L), 3, 1);
        test(List.of(material, fixed, choice), Map.of("A", 3L, "H", 1L), 3, -1);
        test(List.of(material, fixed, fixed), Map.of("A", 3L, "H", 1L), 3, -1);
        test(List.of(material, new Input<>(2, List.of(h, m), InputMode.INDIVISIBLE)),
                Map.of("A", 3L, "H", 1L, "M", 2L), 3, 1);
        test(List.of(new Input<>(1, List.of(h, raw))), Map.of("A", 3L, "H", 1L), 3, 1);
        var changing = new Candidate<>(new Amount<>("H", 1), "M", false);
        var partial = new Candidate<>(new Amount<>("H", 2), "H", false);
        test(List.of(material, new Input<>(1, List.of(changing))), Map.of("A", 2L, "H", 1L), 2, -1);
        test(List.of(material, new Input<>(1, List.of(partial))), Map.of("A", 2L, "H", 2L), 2, -1);
    }
}
