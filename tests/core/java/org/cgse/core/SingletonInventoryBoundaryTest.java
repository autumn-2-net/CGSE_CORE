// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.atomic.AtomicReference;

/** Each entry iterator sees one complete immutable revision, even when size() is stale. */
public final class SingletonInventoryBoundaryTest {
    private static final Map<String, Long> BEFORE = Map.of("X", 1L);
    private static final Map<String, Long> AFTER = Collections.unmodifiableMap(new TreeMap<>(Map.of("A", 1L, "B", 1L)));

    private static final class Stock extends AbstractMap<String, Long> {
        private final AtomicReference<Map<String, Long>> current = new AtomicReference<>(BEFORE);
        private final Map<String, Long> next;
        private Stock(Map<String, Long> next) { this.next = next; }
        @Override public int size() { return current.getAndSet(next).size(); }
        @Override public boolean isEmpty() { return current.get().isEmpty(); }
        @Override public Set<Entry<String, Long>> entrySet() { return current.get().entrySet(); }
    }

    private static void singleton(Map<String, Long> after) {
        var actual = GraphRecipe.amounts(new Stock(after));
        System.out.println("snapshot=" + actual);
        if (!actual.equals(BEFORE) && !actual.equals(after))
            throw new AssertionError("no inventory revision has " + actual);
    }

    private static CapturedRecipe.Candidate<String> material(String key) {
        return new CapturedRecipe.Candidate<>(new CapturedRecipe.Amount<>(key, 1), null, false);
    }

    private static void catalog() {
        var input = new CapturedRecipe.Input<>(1, List.of(material("X"), material("B")), CapturedRecipe.InputMode.INDIVISIBLE);
        var rule = new CapturedRecipe<>(List.of(input), List.of(new CapturedRecipe.Amount<>("T", 1)), false, false);
        var table = new CapturedCatalog<>(List.of(new CapturedCatalog.Entry<>("t", "t", rule)));
        for (var stock : List.of(BEFORE, AFTER, new Stock(AFTER))) {
            var budget = new PlanningBudget(0, 1_000_000, 1_000_000, 8192, 64L << 20, () -> false, System::nanoTime);
            var plan = table.plan("T", 1, stock, false, true, budget).plan();
            System.out.println("result=" + plan.status() + " stock=" + plan.initialExact() + " missing=" + plan.missingExact());
            if (!plan.status().executable() || !plan.missingExact().isEmpty())
                throw new AssertionError("both coherent revisions can craft T");
        }
    }

    public static void main(String[] args) {
        if (args.length == 0) args = new String[]{"grow", "empty", "catalog"};
        for (String sample : args) switch (sample) {
            case "grow" -> singleton(AFTER);
            case "empty" -> singleton(Map.of());
            case "catalog" -> catalog();
            default -> throw new IllegalArgumentException(sample);
        }
    }
}
