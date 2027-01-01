// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;
import static org.cgse.core.CapturedRecipe.*;

public final class CapturedActiveSlotsTest {
    public static void main(String[] args) {
        upstream(100, false);
        upstream(100, true);
        upstream(130, false);
        quotientCut();
        firstStackWithPreview(64);
        firstStackWithPreview(1024);
        for (int q : new int[]{1, 2, 3}) {
            for (boolean reverse : new boolean[]{false, true}) {
                for (boolean funded : new boolean[]{false, true}) {
                    remainder(q, reverse, funded, false);
                    remainder(q, reverse, funded, true);
                }
            }
        }
        mixedSizes();
        System.out.println("CapturedActiveSlotsTest passed");
    }

    // Both direct and preview-enabled searches must fund a whole stack.
    // All keys have stock. A much wider slot must fit the original work and memory limits.
    private static void firstStackWithPreview(int width) {
        var choices = new ArrayList<Candidate<String>>();
        var stock = new LinkedHashMap<String, Long>();
        for (int i = 0; i < width; i++) {
            choices.add(stack("k" + i, 2));
            stock.put("k" + i, i == width - 1 ? 2L : 1L);
        }
        stock.put("raw", 1L);
        var entries = List.of(
                entry("target", "T", List.of(new Input<>(1, choices), new Input<>(1, List.of(unit("A"))))),
                entry("blocked", "A", List.of(new Input<>(1, List.of(unit("absent"))))),
                entry("funded", "A", List.of(new Input<>(1, List.of(unit("raw"))))));
        var budget = new PlanningBudget(0, 100_000, 100_000, 8192, 8L << 20, () -> false, System::nanoTime);
        try (var flow = new CapturedFlowAllocation<>(GraphMode.FULL, entries, Map.of("T", List.of(0), "A", List.of(1, 2)),
                "T", 1, stock, Set.of(), Map.of(), true, budget)) {
            while (!flow.step()) {}
            var expected = Set.of(new CapturedFlowAllocation.Variant(0, valueOf(width - 1), ONE),
                    new CapturedFlowAllocation.Variant(2, ZERO, ONE));
            check(flow.refill().isEmpty() && flow.results().size() == 2 && flow.results().containsAll(expected),
                    "expected one funded stack and one raw via A " + flow.results());
        }
        check(budget.reservedBytes() == 0, "matching leak");
        budget.closeMemory();
        budget = new PlanningBudget(0, 100_000, 100_000, 8192, 8L << 20, () -> false, System::nanoTime);
        var work = new CapturedCatalog<>(entries).begin("T", 1, stock, false, true, budget).conditionalPreviews(true);
        var plan = PlanRetention.solve(work, budget).plan();
        check(plan.status().executable() && plan.missingExact().isEmpty() &&
                plan.initial().equals(Map.of("raw", 1L, "k" + (width - 1), 2L)), "preview used split stock");
        PlanVerifier.verifyRuntimeInventory(plan);
        check(budget.reservedBytes() == 0, "preview transition leak");
        budget.closeMemory();
    }

    private static void quotientCut() {
        var budget = new PlanningBudget(0, 100_000, () -> false);
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        var resources = Map.of("A", Map.of(1, ONE.negate()));
        var first = new Input<>(1, List.of(stack("A", 2), stack("B", 2)));
        var second = new Input<>(1, List.of(stack("B", 2), stack("C", 2)));
        try (var slots = new CapturedSlotMatching<>(resources, key -> key.equals("C") ? valueOf(4) : ONE,
                rows, budget)) {
            check(CapturedSlotMatching.hardSize(first, false, Set.of(), budget, slots) == 2, "stack size");
            slots.add(0, first, k -> {}, 2, 1);
            slots.add(0, second, k -> {}, 2, 1);
            check(CapturedSlotMatching.hardSize(new Input<>(1, List.of(unit("B"), unit("D"))),
                    false, Set.of(), budget, slots) == 0, "joined incompatible sizes");
            check(slots.prepare(), "quotient prepare");
            while (!slots.prepareStep(() -> 2)) {}
            check(rows.size() == 3, "one dynamic capacity");
            // A has 1+x1 items. Both directions of the quotient constraint
            // are needed, including when the next count changes its parity.
            for (int x = 0; x < 6; x++) for (int t = 0; t < 5; t++) {
                boolean admitted = true;
                for (var row : rows) {
                    var lhs = row.terms().getOrDefault(0, ZERO)
                            .add(row.terms().getOrDefault(1, ZERO).multiply(valueOf(x)))
                            .add(row.terms().getOrDefault(2, ZERO).multiply(valueOf(t)));
                    if (lhs.compareTo(row.upper()) > 0) admitted = false;
                }
                check(admitted == (t == (1 + x) / 2), "wrong quotient");
            }
            point(slots, ONE, ZERO, ZERO);
            check(slots.retry() && !slots.declined() && rows.size() == 4, "no stack cut");
            check(rows.get(3).terms().equals(Map.of(0, ONE, 2, ONE.negate())) &&
                    rows.get(3).upper().equals(ZERO), "lost upstream column");
            point(slots, ONE, ONE, ONE);
            check(!slots.retry() && !slots.declined(), "one upstream item should suffice");
            take(slots, 0, first, 0);
            take(slots, 1, second, 1);
        }
        check(budget.reservedBytes() == 0, "capacity leak");
        budget.closeMemory();
    }

    // The first slot has q-1 of each key, and only A can be topped up.
    // With a second slot, C can cover both slots in the component bound,
    // but only the second slot accepts C. The subset cut must retain A's
    // variable capacity, even at a point where A supplies no whole stack.
    private static void remainder(int q, boolean reverse, boolean funded, boolean overlap) {
        var choices = new ArrayList<Candidate<String>>();
        choices.add(stack("A", q));
        choices.add(stack("B", q));
        for (int i = 2; i < 64; i++) choices.add(stack("unused" + i, q));
        if (reverse) Collections.reverse(choices);
        var inputs = new ArrayList<Input<String>>();
        inputs.add(new Input<>(1, choices));
        if (overlap) inputs.add(new Input<>(1, List.of(stack("B", q), stack("C", q))));
        var entries = new ArrayList<>(List.of(
                entry("target", "T", inputs),
                entry("first", "A", List.of(new Input<>(1, List.of(unit("raw1"))))),
                entry("second", "A", List.of(new Input<>(1, List.of(unit("raw2")))))));
        if (reverse) Collections.reverse(entries);
        var stock = Map.of("A", q - 1L, "B", q - 1L, "C", 2L * q,
                "raw1", 0L, "raw2", funded ? 1L : 0L);
        evaluate(entries, stock, funded);
    }

    private static void mixedSizes() {
        // Two indivisible copies of a unit, plus a three-item selection.
        // The second domain overlaps the first and must stay in the joint
        // model. Spending five A is valid, four A and one B cannot be split.
        var choices = new ArrayList<Candidate<String>>();
        choices.add(unit("A"));
        choices.add(unit("B"));
        for (int i = 2; i < 64; i++) choices.add(unit("empty" + i));
        var pair = new Input<>(2, choices, InputMode.INDIVISIBLE);
        var triple = new Input<>(1, List.of(stack("A", 3), stack("B", 3)));
        for (var order : List.of(List.of(pair, triple), List.of(triple, pair))) {
            var entries = List.of(entry("target", "T", order));
            evaluate(entries, Map.of("A", 5L, "B", 0L), true);
            evaluate(entries, Map.of("A", 4L, "B", 1L), false);
        }
        var mixed = new Input<>(2, List.of(stack("A", 2), stack("B", 2)), InputMode.MIXED);
        var many = new ArrayList<>(Collections.nCopies(32, mixed));
        evaluate(List.of(entry("target", "T", many)), Map.of("A", 62L, "B", 66L), true);
    }

    private static CapturedCatalog.Entry<String> entry(String id, String key, List<Input<String>> inputs) {
        return new CapturedCatalog.Entry<>(id, id,
                new CapturedRecipe<>(inputs, List.of(new Amount<>(key, 1)), true, false));
    }

    private static void evaluate(List<CapturedCatalog.Entry<String>> entries, Map<String, Long> stock,
                                 boolean funded) {
        var budget = new PlanningBudget(0, 1_000_000, 1_000_000, 8192, 16L << 20,
                () -> false, System::nanoTime);
        var producers = new LinkedHashMap<String, List<Integer>>();
        for (int i = 0; i < entries.size(); i++)
            producers.computeIfAbsent(entries.get(i).recipe().outputs().get(0).what(), k -> new ArrayList<>()).add(i);
        var recipes = new ArrayList<GraphRecipe<String>>();
        var counts = new LinkedHashMap<String, BigInteger>();
        try (var flow = new CapturedFlowAllocation<>(GraphMode.FULL, entries, producers, "T", 1,
                stock, Set.of(), Map.of(), true, budget)) {
            while (!flow.step()) {}
            check(!flow.results().isEmpty() == funded, "unexpected funding " + stock + budget.diagnostics());
            for (var pick : flow.results()) {
                var entry = entries.get(pick.entry());
                try (var domain = entry.recipe().domain(budget)) {
                    var bound = domain.resolve(pick.ordinal());
                    String id = entry.id() + "#" + pick.ordinal();
                    recipes.add(new GraphRecipe<>(id, entry.binding(), bound.slots(), bound.outputs()));
                    counts.put(id, pick.firings());
                }
            }
        }
        if (funded) {
            try (var witness = new CapturedFlowWitness<>(recipes, counts, "T", 1, stock, Set.of(), Map.of(),
                    false, true, budget)) {
                while (!witness.step()) {}
                var plan = witness.result();
                check(plan != null && plan.status().executable(), "missing witness " + stock);
                PlanVerifier.verify(plan);
                PlanVerifier.verifyRuntimeInventory(plan);
                plan.initialExact().forEach((key, n) ->
                        check(n.compareTo(valueOf(stock.getOrDefault(key, 0L))) <= 0, "overdraw " + key));
            }
        }
        check(budget.reservedBytes() == 0, "flow leak");
        budget.closeMemory();
    }

    // x0 uses {a_i,c} once per slot. The alternate x1 uses {c,d1,...,d128}.
    // Only x2 can supply the last a_i. Choose count points explicitly so
    // this test is independent of branching heuristics in the count solver.
    private static void upstream(int size, boolean negative) {
        var budget = new PlanningBudget(0, 1_000_000, 8L << 20, () -> false, System::nanoTime)
                .unitCompatibility((a, b) -> true);
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        var resources = new LinkedHashMap<String, Map<Integer, BigInteger>>();
        resources.put("a" + size, Map.of(2, ONE.negate()));
        if (negative) resources.put("d128", Map.of(0, TWO));
        try (var slots = new CapturedSlotMatching<>(resources,
                key -> key.equals("c") || key.equals("a" + size) ? ZERO : ONE, rows, budget)) {
            var inputs = new ArrayList<Input<String>>();
            for (int i = 1; i <= size; i++) {
                var input = new Input<>(1, List.of(unit("a" + i), unit("c")));
                inputs.add(input);
                check(slots.add(0, input, key -> {}) == i - 1, "active slot");
            }
            var alternatives = new ArrayList<Candidate<String>>();
            alternatives.add(unit("c"));
            for (int i = 1; i <= 128; i++) alternatives.add(unit("d" + i));
            var backup = new Input<>(1, alternatives);
            check(slots.add(1, backup, key -> {}) == size, "alternate slot");
            check(slots.prepare(), "prepare");
            while (!slots.prepareStep(() -> { throw new AssertionError("unexpected unit column"); })) {}
            check(rows.size() == 1, "one connected component");
            point(slots, ONE, ZERO, ZERO);
            if (negative) {
                check(slots.declined() && !slots.retry() && rows.size() == 1, "negative inactive residual");
            } else {
                check(!slots.declined() && slots.retry() && rows.size() == 2, "missing active cut");
                var cut = rows.get(1);
                check(cut.terms().equals(Map.of(0, valueOf(size), 2, ONE.negate())) &&
                        cut.upper().equals(valueOf(size - 1)), "wrong upstream constraint");
                point(slots, ONE, ZERO, ONE);
                // The funded 130 x 130 product exceeds the dense limit.
                // It has only 260 active choices, including empty c.
                check(!slots.declined() && !slots.retry() && rows.size() == 2, "funded active matrix");
                for (int i = 0; i < size; i++) take(slots, i, inputs.get(i), 0);
                point(slots, ZERO, ONE, ZERO);
                check(!slots.declined() && !slots.retry(), "alternate count point");
                take(slots, size, backup, 1);
            }
        }
        check(budget.reservedBytes() == 0, "leaked reservation");
        budget.closeMemory();
    }

    private static Candidate<String> unit(String key) {
        return stack(key, 1);
    }

    private static Candidate<String> stack(String key, long amount) {
        return new Candidate<>(new Amount<>(key, amount), null, false);
    }

    private static void point(CapturedSlotMatching<String> slots, BigInteger... counts) {
        slots.begin(counts);
        while (!slots.step()) {}
    }

    private static void take(CapturedSlotMatching<String> slots, int id, Input<String> input, int ordinal) {
        var picks = new LinkedHashMap<Integer, BigInteger>();
        check(slots.take(id, input, ONE, picks) && picks.equals(Map.of(ordinal, ONE)), "pick " + id);
    }

    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
}
