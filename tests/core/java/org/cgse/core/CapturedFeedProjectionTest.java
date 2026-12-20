// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.*;

import static java.math.BigInteger.*;
import static org.cgse.core.CapturedRecipe.*;

/** An independently priced exchange closure, plus checks of the reassembled slots. */
public final class CapturedFeedProjectionTest {
    private static PlanningBudget budget() {
        return new PlanningBudget(0, 1_000_000, 1_000_000, 8192, 32L << 20, () -> false, System::nanoTime, true);
    }

    private static Input<String> slot(long n, String... keys) {
        return new Input<>(1, Arrays.stream(keys).map(k -> new Candidate<>(new Amount<>(k, n), null, false)).toList());
    }

    private static CapturedCatalog.Entry<String> converter(String from, long debit, String to, long gain) {
        String id = from + "-" + to;
        return new CapturedCatalog.Entry<>(id, id,
                new CapturedRecipe<>(List.of(slot(debit, from)), List.of(new Amount<>(to, gain)), false, false));
    }

    private static Map<String, List<Integer>> index(List<CapturedCatalog.Entry<String>> entries) {
        var out = new LinkedHashMap<String, List<Integer>>();
        for (int i = 0; i < entries.size(); i++) {
            for (var a : entries.get(i).recipe().outputs())
                out.computeIfAbsent(a.what(), ignored -> new ArrayList<>()).add(i);
        }
        return out;
    }

    private static CapturedFeedProjection.Payment<String> trial(List<CapturedCatalog.Entry<String>> entries,
                                                               Input<String> input, Map<String, Long> stock) {
        var b = budget();
        try (var reduction = new CapturedFeedProjection<>(entries, index(entries), stock, Set.of(), input, b)) {
            while (!reduction.step()) {}
            return reduction.result();
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("price memory");
        }
    }

    private static void boundaries() {
        var input = slot(2, "A", "B");
        var cheap = converter("R", 3, "B", 2);
        var stock = List.of(converter("R", 4, "A", 2), cheap, converter("B", 1, "A", 1),
                converter("A", 1, "B", 1));
        var direct = trial(stock, input, Map.of());
        if (direct == null || direct.option() != 1 || direct.entry() != 1 ||
                direct.cost() != 3 || direct.runs() != 1) throw new AssertionError("nonfirst supplier");
        if (trial(stock, input, Map.of("A", 1L)) != null || trial(stock, slot(3, "A", "B"), Map.of()) != null)
            throw new AssertionError("held units or partial lots");
        for (var unsafe : List.of(converter("B", 1, "A", 2), converter("free", 1, "A", 2),
                converter("R", 1, "A", 3), converter("C", 1, "B", 1))) {
            var changed = new ArrayList<>(stock);
            changed.add(unsafe);
            if (trial(changed, input, Map.of()) != null) throw new AssertionError(unsafe.id());
        }
        var product = new CapturedCatalog.Entry<>("both", "both", new CapturedRecipe<>(List.of(slot(9, "R")),
                List.of(new Amount<>("A", 1), new Amount<>("B", 2)), false, false));
        if (trial(List.of(cheap, product), input, Map.of()) != null) throw new AssertionError("coupled outputs");
        long max = Long.MAX_VALUE;
        var huge = trial(List.of(converter("R", max, "A", max - 1), converter("R", max - 1, "B", max)),
                slot(max, "A", "B"), Map.of());
        if (huge == null || huge.cost() != max - 1) throw new AssertionError("exact cross product");
    }

    private static void guards() {
        var tool = new StateFamily<String>() {
            public String id() { return "spent"; }
            public boolean accepts(String k) { return k.equals("A"); }
            public long capacity(String k) { return 1; }
            public String nominalAfterOne(String k) { return null; }
        };
        var sources = List.of(converter("R", 1, "A", 1), converter("R", 1, "B", 1));
        var a = new Amount<>("A", 1);
        var b = new Candidate<>(new Amount<>("B", 1), null, false);
        for (var c : List.of(new Candidate<>(a, null, true), new Candidate<>(a, null, false, true),
                new Candidate<>(a, "returned", false), new Candidate<>(a, null, false, false, tool))) {
            if (trial(sources, new Input<>(1, List.of(c, b)), Map.of()) != null)
                throw new AssertionError("nonconsumed slot " + c);
            var provider = new CapturedCatalog.Entry<>("other", "other", new CapturedRecipe<>(
                    List.of(new Input<>(1, List.of(c))), List.of(new Amount<>("B", 1)), false, false));
            if (trial(List.of(sources.get(0), sources.get(1), provider), slot(1, "A", "B"), Map.of()) != null)
                throw new AssertionError("nonconsumed upstream " + c);
        }
        var bounded = new CapturedCatalog.Entry<>("open", "open", new CapturedRecipe<>(List.of(slot(1, "R")),
                List.of(new Amount<>("B", 1)), false, true));
        if (trial(List.of(sources.get(0), sources.get(1), bounded), slot(1, "A", "B"), Map.of()) != null)
            throw new AssertionError("incomplete supplier domain");
        for (var outside : List.of(Set.of("R"), Set.of("A"), Set.<String>of())) {
            var budget = new PlanningBudget(0, 1_000_000, outside.isEmpty() ? 1024 : 1 << 20,
                    () -> false, System::nanoTime);
            try (var projection = new CapturedFeedProjection<>(sources, index(sources), Map.of(), outside,
                    slot(1, "A", "B"), budget)) {
                while (!projection.step()) {}
                if (projection.result() != null) throw new AssertionError("guard " + outside);
            }
            if (budget.reservedBytes() != 0) throw new AssertionError("retained after decline");
        }
    }

    private static void recover(boolean shared, boolean reversed) {
        var p = slot(2, "A", "B");
        var q = slot(1, "C", "D");
        var inputs = new ArrayList<>(List.of(p, q));
        if (shared) inputs.add(reversed ? 0 : 2, slot(2, "A"));
        var order = new CapturedCatalog.Entry<>("order", "order", new CapturedRecipe<>(inputs,
                List.of(new Amount<>("T", 1), new Amount<>("extra", 1)), false, false));
        var entries = List.of(order, converter("R", 4, "A", 2), converter("R", 3, "B", 2),
                converter("B", 1, "A", 1), converter("A", 1, "B", 1));
        // Both choices of the second slot must be used. The first slot
        // is constant only when there is no ordinary demand for A.
        var stock = Map.of("C", 2L, "D", 3L, "R", shared ? 29L : 14L);
        var b = budget();
        try (var flow = new BalancedFlow<>(null, entries, index(entries), "T", 5, stock, Set.of(), true, b)) {
            while (!flow.step()) {}
            if (!flow.success() || !flow.gaps().equals(Map.of("R", ONE))) throw new AssertionError(flow.gaps());
            var buys = ZERO;
            var used = new long[2];
            for (var variant : flow.variants()) {
                if (variant.entry() == 2) buys = buys.add(variant.firings());
                if (variant.entry() == 0) {
                    int rank = variant.ordinal().intValueExact();
                    if (!shared && rank < 2) throw new AssertionError("lost radix");
                    used[rank % 2] += variant.firings().longValueExact();
                }
            }
            if (!buys.equals(valueOf(shared ? 10 : 5)) || !Arrays.equals(used, new long[]{2, 3}))
                throw new AssertionError("supplier charged once " + flow.variants());
        }
        if (b.reservedBytes() != 0) throw new AssertionError("projection memory");
    }

    public static void main(String[] args) {
        boundaries();
        guards();
        recover(false, false);
        recover(true, false);
        recover(true, true);
        System.out.println("CapturedFeedProjectionTest PASS");
    }
}
