// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static org.cgse.core.CapturedRecipe.*;

public final class CapturedEdgeCountsTest {
    private static Candidate<String> item(String key, long quantity) {
        return new Candidate<>(new Amount<>(key, quantity), null, false);
    }

    // Independent exhaustive oracle for two choices per row, including
    // repeated exact keys, overlapping inventory and indivisible stacks.
    private static long minimum(List<Input<String>> rows, int at, long runs, Map<String, Long> balance) {
        if (at == rows.size()) return balance.values().stream().mapToLong(n -> Math.max(0, -n)).sum();
        var row = rows.get(at);
        long copies = row.multiplier();
        long stride = row.mode() == InputMode.INDIVISIBLE ? copies : 1;
        var a = row.candidates().get(0).stack();
        var b = row.candidates().get(1).stack();
        long best = Long.MAX_VALUE;
        for (long i = 0; i <= runs * copies; i += stride) {
            var next = new HashMap<>(balance);
            next.merge(a.what(), -a.amount() * i, Long::sum);
            next.merge(b.what(), -b.amount() * (runs * copies - i), Long::sum);
            best = Math.min(best, minimum(rows, at + 1, runs, next));
        }
        return best;
    }

    private static void check(List<Input<String>> rows, long runs, Map<String, Long> stock, long expected, GraphMode mode) {
        var budget = new PlanningBudget(0, 60_000_000, 60_000_000, 8192, 128L << 20,
                () -> false, System::nanoTime, true);
        var recipe = new CapturedRecipe<>(rows, List.of(new Amount<>("T", 1)), false, false);
        try (var domain = new CapturedRecipeDomain<>(recipe, budget);
             var matcher = new CapturedTerminalMatching<>(stock, Map.of(), Map.of("T", List.of(0)),
                     Set.of(), "T", runs, false, mode, budget)) {
            matcher.addSource(0, recipe, domain);
            while (!matcher.step()) {}
            if (matcher.declined() != null) throw new AssertionError(matcher.declined());
            var left = new HashMap<>(stock);
            long fired = 0;
            for (var variant : matcher.results()) {
                long n = variant.firings().longValueExact();
                fired += n;
                for (var slot : domain.resolve(variant.ordinal()).slots()) left.merge(slot.key(), -slot.amount() * n, Long::sum);
            }
            var bill = new HashMap<String, BigInteger>();
            left.forEach((key, n) -> { if (n < 0) bill.put(key, BigInteger.valueOf(-n)); });
            long gap = bill.values().stream().mapToLong(BigInteger::longValueExact).sum();
            if (fired != runs || !matcher.missing().equals(bill) || gap != expected ||
                    runs > 1000 && matcher.results().size() != 1)
                throw new AssertionError(rows + " runs=" + runs + " stock=" + stock + " expected=" +
                        expected + " bill=" + bill + " solver=" + matcher.missing() + " fired=" + fired);
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("workspace leak");
    }

    private static void unrelatedProducer() {
        var budget = new PlanningBudget(0, 60_000_000, 60_000_000, 8192, 128L << 20,
                () -> false, System::nanoTime, true);
        var unrelated = new CapturedRecipe<>(List.of(new Input<>(1, List.of(item("x", 500)))),
                List.of(new Amount<>("U", 1)), false, false);
        var root = new CapturedRecipe<>(List.of(new Input<>(1, List.of(item("P", 1))),
                new Input<>(1, List.of(item("x", 2), item("y", 2)))), List.of(new Amount<>("T", 1)), false, false);
        var upstream = new CapturedRecipe<>(List.of(new Input<>(1, List.of(item("x", 3), item("y", 3)))),
                List.of(new Amount<>("P", 1)), false, false);
        var producers = Map.of("U", List.of(0), "P", List.of(1), "T", List.of(2));
        try (var a = new CapturedRecipeDomain<>(unrelated, budget);
             var b = new CapturedRecipeDomain<>(upstream, budget);
             var c = new CapturedRecipeDomain<>(root, budget);
             var m = new CapturedTerminalMatching<>(Map.of("x", 3L, "y", 2L), Map.of("x", 1L), producers,
                     Set.of(), "T", 1, false, GraphMode.FULL, budget)) {
            m.addSource(0, unrelated, a);
            m.addSource(1, upstream, b);
            m.addSource(2, root, c);
            while (!m.step()) {}
            if (m.declined() != null || m.results().size() != 2 || m.results().stream().anyMatch(v -> v.entry() == 0) ||
                    !m.missing().values().stream().reduce(BigInteger.ZERO, BigInteger::add).equals(BigInteger.ONE))
                throw new AssertionError(m.declined() + " " + m.results() + " " + m.missing());
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("unrelated source leak");
    }

    private static void differentUnits(boolean cancel, long work) {
        var budget = new PlanningBudget(0, work, work, 8192, 128L << 20, () -> false, System::nanoTime, true)
                .unitCompatibility(Objects::equals);
        var left = new LinkedHashMap<>(Map.of("fluid", BigInteger.ZERO, "item", BigInteger.ZERO));
        var selected = new LinkedHashMap<String, BigInteger>();
        try (var m = new CapturedStackMatching<>(left, budget)) {
            var quantities = new LinkedHashMap<String, BigInteger>();
            quantities.put("fluid", BigInteger.TEN);
            quantities.put("item", BigInteger.ONE);
            m.add(List.of("fluid", "item"), BigInteger.TEN, BigInteger.ONE, selected, quantities);
            if (cancel) budget.cancel();
            while (!m.step()) {}
            if (cancel || m.declined() != null || !selected.equals(Map.of("fluid", BigInteger.ONE)) ||
                    !left.get("fluid").equals(BigInteger.TEN.negate())) throw new AssertionError(selected);
        } catch (java.util.concurrent.CancellationException expected) {
            if (!cancel) throw expected;
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("unit workspace leak");
    }

    public static void main(String[] args) {
        unrelatedProducer();
        differentUnits(false, 60_000_000);
        differentUnits(false, 1024);
        differentUnits(true, 60_000_000);
        var random = new Random(20261213L);
        var keys = List.of("a", "b", "c", "d");
        for (int test = 0; test < 512; test++) {
            var rows = new ArrayList<Input<String>>();
            var stock = new LinkedHashMap<String, Long>();
            long n = random.nextInt(3) + 1;
            for (var key : keys) stock.put(key, (long) random.nextInt(12));
            for (int i = 0; i < 3; i++) {
                var a = item(keys.get(random.nextInt(4)), random.nextInt(5) + 1);
                var b = item(keys.get(random.nextInt(4)), random.nextInt(5) + 1);
                rows.add(new Input<>(random.nextInt(2) + 1, List.of(a, b), InputMode.values()[random.nextInt(3)]));
            }
            check(rows, n, stock, minimum(rows, 0, n, stock), test % 2 == 0 ? GraphMode.FULL : GraphMode.ACYCLIC);
        }
        var rows = new ArrayList<Input<String>>();
        for (int i = 0; i < 9; i++) {
            var options = new ArrayList<Candidate<String>>();
            for (int j = 0; j < 64; j++) options.add(item("k" + j, i == 8 ? 3 : 2));
            rows.add(new Input<>(1, options));
        }
        for (var mode : List.of(GraphMode.FULL, GraphMode.ACYCLIC))
            check(rows, 1_000_000_000L, Map.of("k0", 16_000_000_000L, "k1", 3_000_000_000L), 0, mode);
        System.out.println("CapturedEdgeCountsTest passed (512 exhaustive comparisons, 2 billion-run requests)");
    }
}
