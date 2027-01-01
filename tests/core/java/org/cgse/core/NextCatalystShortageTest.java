// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static org.cgse.core.CapturedRecipe.*;

/** Competing purchases, substitutes and a decoy X/Y return loop. */
public final class NextCatalystShortageTest {
    private static List<Amount<String>> keys(String text) {
        var result = new ArrayList<Amount<String>>();
        for (String item : text.split(",")) {
            var parts = item.split("=");
            result.add(new Amount<>(parts[0], parts.length == 1 ? 1L : Long.parseLong(parts[1])));
        }
        return result;
    }

    private static void add(List<CapturedRecipe<String>> rows, String outputs, String... ports) {
        var inputs = new ArrayList<Input<String>>();
        for (String port : ports) {
            var items = keys(port).stream().map(a -> new Candidate<>(a, null, false)).toList();
            inputs.add(new Input<>(1, items));
        }
        rows.add(new CapturedRecipe<>(inputs, keys(outputs), false, false));
    }

    public static void main(String[] args) {
        var rows = new ArrayList<CapturedRecipe<String>>();
        add(rows, "E", "S=2");
        add(rows, "D", "S");
        add(rows, "B,Y", "A,C", "X");
        add(rows, "C", "C=3,A,R=3");
        add(rows, "C", "C=2,R=3,A=3");
        add(rows, "E", "D", "X,Y");
        add(rows, "D", "S=3,E=2");
        add(rows, "T", "C,B", "E", "A,D");
        add(rows, "A", "R");
        add(rows, "D", "S=3,D");
        add(rows, "T", "A,B,C", "E,D");
        add(rows, "A", "C=3,B=2");
        add(rows, "E", "E,D=3,S=2");
        add(rows, "B", "A=2");
        add(rows, "C", "A,B");
        add(rows, "A,X", "B", "Y");
        // Every T costs at least one unit each from {R,A,B,C} and
        // {S,D,E}. Seven R -> A, seven S -> D, then seven (A,D) -> T
        // attain both lower bounds without borrowing a catalyst.
        for (int k = 0; k < 24; k++) {
            if (k > 0) Collections.shuffle(rows, new Random(12039 + k));
            var entries = new ArrayList<CapturedCatalog.Entry<String>>();
            for (var row : rows) {
                String id = "r" + (4 + entries.size());
                entries.add(new CapturedCatalog.Entry<>(id, id, row));
            }
            var catalog = new CapturedCatalog<>(entries);
            check(catalog, 4, 7);
            check(catalog, 6, 6);
            check(catalog, 7, 7);
        }
        System.out.println("NextCatalystShortageTest passed 72 stock and recipe orderings");
    }

    private static void check(CapturedCatalog<String> catalog, int r, int s) {
        var budget = new PlanningBudget(0, 30_000, 30_000, 8192, 32L << 20, () -> false, System::nanoTime);
        var stock = Map.of("R", (long) r, "S", (long) s, "X", 1L);
        var expected = new HashMap<String, BigInteger>();
        if (r < 7) expected.put("R", BigInteger.valueOf(7 - r));
        if (s < 7) expected.put("S", BigInteger.valueOf(7 - s));
        try (var w = catalog.begin("T", 7, stock, false, true, budget).graphMode(GraphMode.FULL).conditionalPreviews(true)) {
            while (!w.step()) {}
            var plan = w.result().plan();
            if (plan.status().executable() != expected.isEmpty() || !plan.missingExact().equals(expected))
                throw new AssertionError("Expected " + expected + ", got " + plan.missingExact());
            var initial = PlanVerifier.initialExact(plan.steps(), plan.recipes(), "T", 7, plan.seeds());
            if (!initial.equals(plan.initialExact())) throw new AssertionError("Inconsistent initial stock");
            for (var entry : initial.entrySet()) {
                var key = entry.getKey();
                var available = BigInteger.valueOf(stock.getOrDefault(key, 0L)).add(expected.getOrDefault(key, BigInteger.ZERO));
                if (entry.getValue().compareTo(available) > 0) throw new AssertionError("Unexpected loan of " + key);
            }
            var funded = new GraphPlan<>("T", 7, false, plan.steps(), plan.recipes(), initial,
                    plan.seeds(), Map.of(), PlanningStatus.funded(), 0, 0);
            PlanVerifier.verify(funded);
            PlanVerifier.verifyRuntimeInventory(funded);
        }
    }
}
