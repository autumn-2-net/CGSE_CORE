// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static org.cgse.core.CapturedRecipe.*;

public final class NextTerminalFlowTest {
    private final List<CapturedCatalog.Entry<String>> entries = new ArrayList<>();
    private final Map<String, List<Integer>> producers = new LinkedHashMap<>();
    private final Map<String, Long> stock = new LinkedHashMap<>();

    private static boolean compare;

    public static void main(String[] args) {
        compare = Arrays.asList(args).contains("compare");
        new NextTerminalFlowTest().tree(391, true, false);
        new NextTerminalFlowTest().tree(391, false, false);
        new NextTerminalFlowTest().tree(360, true, true);
        new NextTerminalFlowTest().mixed();
        new NextTerminalFlowTest().wide();
    }

    private Input<String> options(String... keys) {
        return new Input<>(1, Arrays.stream(keys).map(k ->
                new Candidate<>(new Amount<>(k, 1), null, false)).toList());
    }

    private void add(String key, List<Input<String>> inputs) {
        producers.put(key, List.of(entries.size()));
        entries.add(new CapturedCatalog.Entry<>(key, key,
                new CapturedRecipe<>(inputs, List.of(new Amount<>(key, 1)), true, false)));
    }

    private void tree(int leaves, boolean shared, boolean nine) {
        var layer = new ArrayList<String>();
        for (int i = 0; i < leaves; i++) {
            var inputs = new ArrayList<Input<String>>();
            for (int j = 0; j < 4; j++) {
                if (shared) {
                    inputs.add(options("A", "B", "C", "D"));
                    for (String key : List.of("A", "B", "C", "D")) stock.put(key, (long) leaves);
                } else {
                    String pair = i / 2 + "." + j;
                    inputs.add(options("A" + pair, (i % 2 == 0 ? "B" : "Z") + pair, "X" + i, "Y" + i));
                    stock.put("A" + pair, 1L);
                    if (i % 2 == 0 && i + 1 < leaves) stock.put("B" + pair, 1L);
                }
            }
            if (nine) for (int j = 0; j < 5; j++) {
                inputs.add(options("fixed" + j));
                stock.put("fixed" + j, (long) leaves);
            }
            add("leaf" + i, inputs);
            layer.add("leaf" + i);
        }
        while (layer.size() > 1) {
            var next = new ArrayList<String>();
            for (int i = 0; i < layer.size(); i += 9) {
                String key = "join" + entries.size();
                add(key, layer.subList(i, Math.min(i + 9, layer.size())).stream().map(this::options).toList());
                next.add(key);
            }
            layer = next;
        }
        replay(layer.get(0), 1, shared ? entries.size() + 4 : 2001);
        if (compare) catalog(layer.get(0), false);
        catalog(layer.get(0), true);
    }

    private void catalog(String target, boolean next) {
        var budget = new PlanningBudget(0, 60_000_000, 60_000_000, 60_000_000, 128L << 20,
                () -> false, System::nanoTime, next);
        var result = new CapturedCatalog<>(entries).plan(target, 1, stock, false, true, budget);
        var plan = result.plan();
        System.out.println("NEXT=" + next + " catalog=" + entries.size() + " result=" + plan.result() +
                " nodes=" + budget.nodes() +
                " work=" + budget.searchWork() + " " + budget.diagnostics());
        if (budget.reservedBytes() != 0) throw new AssertionError("Catalog leaked memory");
        // replay() has already checked a funded word for this tree in the original catalog.
        if (plan.result() == GraphPlan.Result.INFEASIBLE)
            throw new AssertionError("Catalog contradicted the funded tree");
        if (!next && !plan.feasible()) return;
        if (!plan.feasible() || !plan.missingExact().isEmpty() || !plan.initial().equals(stock))
            throw new AssertionError("Catalog lost the funded witness");
        PlanVerifier.verify(plan);
        if (!next) return;
        if (result.coverage().complete() ||
                result.coverage().domains().stream().anyMatch(d ->
                        d.expanded().compareTo(BigInteger.ONE) > 0 || d.additional().size() > 1))
            throw new AssertionError("Unexpected coverage or reservations");
    }

    private void wide() {
        // Both occurrences need Long.MAX_VALUE copies. No expanded replay.
        add("target", List.of(options("a", "b"), options("a", "b")));
        for (long b : new long[]{Long.MAX_VALUE, Long.MAX_VALUE - 1}) {
            var budget = new PlanningBudget(0, 60_000_000, 60_000_000, 60_000_000, 128L << 20,
                    () -> false, System::nanoTime, true);
            var available = Map.of("a", Long.MAX_VALUE, "b", b);
            try (var flow = new CapturedFlowAllocation<>(entries, producers, "target", Long.MAX_VALUE,
                    available, Set.of(), Map.of(), true, budget)) {
                while (!flow.step()) {}
                if (b < Long.MAX_VALUE) {
                    if (!flow.results().isEmpty()) throw new AssertionError("Overdraw");
                } else {
                    var paid = new HashMap<String, BigInteger>();
                    try (var domain = entries.get(0).recipe().domain(budget)) {
                        for (var variant : flow.results())
                            for (var slot : domain.resolve(variant.ordinal()).slots())
                                paid.merge(slot.key(), variant.firings().multiply(BigInteger.valueOf(slot.amount())), BigInteger::add);
                    }
                    available.forEach((key, n) -> {
                        if (!BigInteger.valueOf(n).equals(paid.get(key))) throw new AssertionError(paid);
                    });
                }
            }
            if (budget.reservedBytes() != 0) throw new AssertionError("Reservation leak");
        }
        System.out.println("Verified 2 * Long.MAX_VALUE terminal demand and one-unit shortage");
    }

    private void mixed() {
        var candidates = List.of(new Candidate<>(new Amount<>("a", 2L), null, false),
                new Candidate<>(new Amount<>("b", 3L), null, false));
        var mixed = new Input<>(3, candidates, InputMode.MIXED);
        var whole = new Input<>(3, candidates, InputMode.INDIVISIBLE);
        add("target", List.of(mixed, whole, mixed));
        stock.put("a", 8L);
        stock.put("b", 15L);
        replay("target", 1, 5);
    }

    private void replay(String target, long amount, int variables) {
        var budget = new PlanningBudget(0, 60_000_000, 60_000_000, 60_000_000, 128L << 20,
                () -> false, System::nanoTime, true);
        var byPattern = new TreeMap<Integer, CapturedFlowAllocation.Variant>();
        try (var flow = new CapturedFlowAllocation<>(entries, producers, target, amount, stock, Set.of(), Map.of(), true, budget)) {
            while (!flow.step()) {}
            for (var v : flow.results()) {
                if (byPattern.put(v.entry(), v) != null || !v.firings().equals(BigInteger.ONE)) throw new AssertionError(v);
            }
        }
        System.out.println("patterns=" + entries.size() + " restored=" + byPattern.size() + " " + budget.diagnostics());
        if (byPattern.size() != entries.size() || !budget.diagnostics().contains("variables=" + variables + ";"))
            throw new AssertionError("Wrong flow shape");
        var inventory = new HashMap<>(stock);
        for (var variant : byPattern.values()) {
            try (var domain = entries.get(variant.entry()).recipe().domain(budget)) {
                var resolved = domain.resolve(variant.ordinal());
                for (var slot : resolved.slots()) {
                    if (inventory.merge(slot.key(), -slot.amount(), Math::addExact) < 0)
                        throw new AssertionError("Unfunded input " + slot);
                }
                resolved.outputs().forEach((k, v) -> inventory.merge(k, v, Math::addExact));
            }
        }
        inventory.values().removeIf(v -> v == 0);
        if (!inventory.equals(Map.of(target, amount)) || budget.reservedBytes() != 0) throw new AssertionError(inventory);
    }
}
