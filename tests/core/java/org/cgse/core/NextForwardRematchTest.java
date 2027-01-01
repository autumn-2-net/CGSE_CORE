// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.cgse.core.CapturedRecipe.*;

/** Check physical payments independently of the order of substitute slots. */
public final class NextForwardRematchTest {
    public static void main(String[] args) {
        for (boolean preserve : List.of(false, true))
            for (boolean preview : List.of(false, true)) shared(preserve, preview);
        oneFiring(List.of(slot("A", "B"), slot("B", "C"), slot("A")), Map.of("A", 1L, "B", 1L, "C", 1L), true);
        oneFiring(List.of(slot("A", "B"), slot("A")), Map.of("A", 1L), false);
        oneFiring(List.of(input(2, InputMode.MIXED, "A", "B"), slot("A")), Map.of("A", 2L, "B", 1L), true);
        oneFiring(List.of(input(2, InputMode.INDIVISIBLE, "A", "B"), slot("A")), Map.of("A", 2L, "B", 1L), false);
        oneFiring(List.of(input(2, InputMode.INDIVISIBLE, "A", "B"), slot("A")), Map.of("A", 2L, "B", 2L), true);
        var three = input(3, InputMode.MIXED, "A", "B");
        var whole = input(2, InputMode.INDIVISIBLE, "A");
        oneFiring(List.of(three, whole), Map.of("A", 3L, "B", 2L), true);
        oneFiring(List.of(three, whole), Map.of("A", 3L, "B", 1L), false);
        oneFiring(List.of(three, slot("C"), three, slot("A")), Map.of("A", 4L, "B", 3L, "C", 1L), true);
        var costly = new Input<>(1, List.of(new Candidate<>(new Amount<>("A", 3), null, false),
                new Candidate<>(new Amount<>("B", 1), null, false)));
        oneFiring(List.of(costly, whole), Map.of("A", 4L, "B", 1L), true);
        oneFiring(List.of(costly, whole), Map.of("A", 4L), false);
        oneFiring(List.of(input(1_000_000_000, InputMode.MIXED, "A", "B"), slot("A")),
                Map.of("A", 999_999_999L, "B", 2L), true);
        var returned = new Input<>(1, List.of(new Candidate<>(new Amount<>("A", 1), "A", false)));
        oneFiring(List.of(returned, slot("A")), Map.of("A", 1L), false);
        oneFiring(List.of(slot("A", "B"), returned), Map.of("A", 1L, "B", 1L), true);
        repeat();
        wideAndDeep();
        repeatedInputs();
        externalAndCancellation();
    }

    private static void repeatedInputs() {
        var keys = new String[128];
        for (int i = 0; i < keys.length; i++) keys[i] = "k" + i;
        var inputs = new ArrayList<Input<String>>();
        for (int i = 1; i < keys.length; i++) inputs.add(slot(keys));
        inputs.add(slot(keys[0]));
        var recipe = rule("P", inputs, "T").recipe();
        var b = new PlanningBudget(0, 60_000_000, 60_000_000, 8192, 1L << 20, () -> false, System::nanoTime);
        try (var domain = recipe.domain(b)) {
            var id = domain.payable(k -> BigInteger.ONE);
            if (id == null || domain.coveredPrefix().signum() != 0) throw new AssertionError("Repeated inputs");
            var seen = new HashSet<String>();
            for (var s : domain.resolve(id).slots()) {
                if (!seen.add(s.key()) || s.inputSlot() == 127 && !s.key().equals(keys[0]))
                    throw new AssertionError("Incorrect physical assignment " + s);
            }
            if (seen.size() != keys.length) throw new AssertionError("Lost a slot");
            if (domain.payable(k -> k.equals(keys[1]) ? BigInteger.ZERO : BigInteger.ONE) != null)
                throw new AssertionError("Missing inventory accepted");
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Repeated inputs leak");
    }

    private static PlanningBudget budget() {
        return new PlanningBudget(0, 60_000_000, 60_000_000, 8192, 128L << 20, () -> false, System::nanoTime);
    }

    private static Input<String> input(long n, InputMode mode, String... keys) {
        return new Input<>(n, Arrays.stream(keys).map(k -> new Candidate<>(new Amount<>(k, 1), null, false)).toList(), mode);
    }

    private static Input<String> slot(String... keys) {
        return input(1, InputMode.INDIVISIBLE, keys);
    }

    private static CapturedCatalog.Entry<String> rule(String id, List<Input<String>> inputs, String... outputs) {
        return new CapturedCatalog.Entry<>(id, id, new CapturedRecipe<>(inputs,
                Arrays.stream(outputs).map(k -> new Amount<>(k, 1)).toList(), false, false));
    }

    private static void shared(boolean preserve, boolean preview) {
        // Q and R both produce B. After Q, spending B in the first slot
        // strands the second. The second P must bind C+B, the third B+E.
        var rules = List.of(rule("P", List.of(slot("A", "B", "C"), slot("D", "B", "E")), "T", "U"),
                rule("Q", List.of(slot("U"), slot("S")), "B", "C", "V"),
                rule("R", List.of(slot("U"), slot("V")), "B", "E"));
        var stock = Map.of("A", 1L, "D", 1L, "S", 1L);
        var b = budget();
        try (var w = new CapturedCatalog<>(rules).begin("T", 3, stock, preserve, true, b)
                .graphMode(GraphMode.FULL).conditionalPreviews(preview)) {
            while (!w.step()) {}
            verify(w.result().plan(), stock);
            for (var d : w.result().coverage().domains())
                if (d.total().compareTo(BigInteger.ONE) > 0 && d.expanded().signum() != 0)
                    throw new AssertionError("Expanded Cartesian prefix " + d);
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Catalog leak");
    }

    private static void oneFiring(List<Input<String>> inputs, Map<String, Long> stock, boolean possible) {
        var entry = rule("P", inputs, "T");
        var b = budget();
        try (var domain = entry.recipe().domain(b)) {
            var id = domain.payable(k -> BigInteger.valueOf(stock.getOrDefault(k, 0L)));
            if ((id != null) != possible) throw new AssertionError("Wrong payable for " + inputs + " with " + stock);
            if (id != null) {
                var left = new HashMap<>(stock);
                for (var s : domain.resolve(id).slots())
                    if (left.merge(s.key(), -s.amount(), Long::sum) < 0) throw new AssertionError("Overdrawn " + s);
            }
        }
        forward(List.of(entry), Map.of("T", List.of(0)), stock, possible, b);
    }

    private static void repeat() {
        // An exchange remains necessary during a billion intermediate
        // firings. The alternate final provider must take over at fuel exhaustion.
        var finish = new Input<>(1, List.of(new Candidate<>(new Amount<>("dust", 1_000_000_000), null, false)));
        var rules = List.of(rule("finish", List.of(finish), "T"),
                rule("exchange", List.of(slot("A", "B"), slot("A"), slot("fuel")), "A", "B", "dust"),
                rule("last", List.of(slot("C")), "dust"));
        forward(rules, Map.of("T", List.of(0), "dust", List.of(1, 2), "A", List.of(1), "B", List.of(1)),
                Map.of("A", 1L, "B", 1L, "C", 1L, "fuel", 999_999_999L), true, budget());
    }

    private static void wideAndDeep() {
        var inputs = new ArrayList<Input<String>>();
        var stock = new LinkedHashMap<String, Long>();
        stock.put("shared", 1L);
        for (int i = 0; i < 96; i++) {
            inputs.add(slot("shared", "k" + i));
            stock.put("k" + i, 1L);
        }
        inputs.add(slot("shared"));
        oneFiring(inputs, stock, true); // 2^96 variants, 193 edges.

        var rules = new ArrayList<CapturedCatalog.Entry<String>>();
        var producers = new HashMap<String, List<Integer>>();
        for (int i = 0; i < 1536; i++) {
            String output = i == 1535 ? "T" : "link" + (i + 1);
            rules.add(rule("p" + i, List.of(slot("link" + i)), output));
            producers.put(output, List.of(i));
        }
        var b = budget();
        forward(rules, producers, Map.of("link0", 1L), true, b);
        if (b.nodes() >= 200_000) throw new AssertionError("Repeated unchanged prefix " + b.nodes());
    }

    private static void forward(List<CapturedCatalog.Entry<String>> rules, Map<String, List<Integer>> producers,
                                Map<String, Long> stock, boolean possible, PlanningBudget b) {
        try (var w = new CapturedReachableWitness<>(rules, producers, "T", 1, stock,
                Set.of(), Map.of(), false, true, b)) {
            while (!w.step()) {}
            if ((w.result() != null) != possible) throw new AssertionError(b.diagnostics());
            if (possible) verify(w.result(), stock);
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Forward leak");
    }

    private static void verify(GraphPlan<String> plan, Map<String, Long> stock) {
        if (!plan.status().executable() || plan.status().conditionalPreview() || !plan.missingExact().isEmpty())
            throw new AssertionError(plan.status() + " " + plan.missingExact());
        PlanVerifier.verify(plan);
        PlanVerifier.verifyRuntimeInventory(plan);
        plan.initialExact().forEach((k, n) -> {
            if (n.compareTo(BigInteger.valueOf(stock.getOrDefault(k, 0L))) > 0) throw new AssertionError(k);
        });
    }

    private static void externalAndCancellation() {
        var recipe = rule("P", List.of(slot("A", "external"), slot("A")), "T").recipe();
        var cancelled = new AtomicBoolean();
        var b = new PlanningBudget(0, 60_000_000, 60_000_000, 8192, 128L << 20,
                cancelled::get, System::nanoTime);
        try (var domain = recipe.domain(b)) {
            var id = domain.payable(k -> k.equals("external") ? null : BigInteger.ONE);
            if (!BigInteger.ONE.equals(id)) throw new AssertionError("External rematch");
            try {
                domain.payable(k -> { if (k.equals("external")) cancelled.set(true); return BigInteger.ONE; });
                throw new AssertionError("Cancellation lost");
            } catch (CancellationException expected) {
                if (!cancelled.get()) throw expected;
            }
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Cancelled rematch leak");
    }
}
