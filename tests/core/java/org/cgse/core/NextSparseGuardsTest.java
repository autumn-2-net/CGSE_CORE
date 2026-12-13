// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import static org.cgse.core.CapturedRecipe.*;

/** Auxiliary publication and repair must not depend on a variant prefix. */
public final class NextSparseGuardsTest {
    private static int checks;

    public static void main(String[] args) {
        for (boolean reverse : List.of(false, true)) {
            startup(reverse, false);
            startup(reverse, true);
            repair(reverse);
        }
        returnedSeeds();
        mixed();
        System.out.println("NextSparseGuardsTest PASS checks=" + checks);
    }

    private static PlanningBudget budget() {
        return new PlanningBudget(0, 1_000_000, 1_000_000, 0, 4L << 20, () -> false, System::nanoTime, true);
    }

    private static Candidate<String> candidate(String key) {
        return new Candidate<>(new Amount<>(key, 1), null, false);
    }

    private static CapturedCatalog.Entry<String> entry(String id, List<Input<String>> inputs, String key, long amount) {
        return new CapturedCatalog.Entry<>(id, id, new CapturedRecipe<>(inputs, List.of(new Amount<>(key, amount)), false, false));
    }

    private static void startup(boolean reverse, boolean closed) {
        // Each of 32 slots offers the spent A or a separate raw key. A
        // hidden return path from every raw key closes the whole component.
        var rows = new ArrayList<Input<String>>();
        var entries = new ArrayList<CapturedCatalog.Entry<String>>();
        var producers = new LinkedHashMap<String, List<Integer>>();
        for (int i = 0; i < 32; i++) {
            String raw = "raw:" + i;
            var candidates = new ArrayList<>(List.of(candidate("A"), candidate(raw)));
            if (reverse) Collections.reverse(candidates);
            rows.add(new Input<>(1, candidates));
            if (closed) {
                producers.put(raw, List.of(entries.size()));
                entries.add(entry(raw, List.of(new Input<>(1, List.of(candidate("A")))), raw, 1));
            }
        }
        producers.put("A", List.of(entries.size()));
        entries.add(entry("grow", rows, "A", 33));
        var finish = new GraphRecipe<>("finish#0", "finish", List.of(new GraphRecipe.Slot<>("A", 1)), Map.of("G", 1L));
        var plan = new GraphPlan<>("G", 1, true, new PlanStep.Batch("finish#0", 1), Map.of("finish#0", finish),
                Map.of("A", 1L), Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        var b = budget();
        try (var guard = new CapturedStartupVerification<>(entries, producers, plan, plan.initial(), Set.of(), b, false)) {
            while (!guard.step()) {}
            check(guard.accepted() == !closed, guard.reason());
            check(guard.reason().equals(closed ? "unresolved_slot_startup" : "checked_slot_producers"), guard.reason());
        }
        check(b.reservedBytes() == 0, "startup storage");
    }

    private static void repair(boolean reverse) {
        var options = new ArrayList<>(List.of(candidate("tool{damage:1}"), candidate("tool{damage:2}")));
        if (reverse) Collections.reverse(options);
        var rows = Collections.nCopies(72, new Input<>(1, options));
        var entry = entry("recipe#7", rows, "out", 1);
        var chosen = reverse ? BigInteger.ZERO : BigInteger.ONE.shiftLeft(72).subtract(BigInteger.ONE);
        String id = entry.id() + "#" + chosen;
        var old = Map.of(id, BigInteger.ONE);
        for (String key : List.of("tool{damage:1}", "tool{damage:2}")) {
            var b = budget();
            try (var repair = CapturedProposalRepair.create(List.of(entry), old, "out", 1, Map.of(key, 72L),
                    Set.of(), Map.of(), false, true, b)) {
                check(repair != null, "repair admission");
                while (!repair.step()) {}
                var plan = repair.result();
                check((plan != null) == key.equals("tool{damage:2}"), "hint reused the wrong state");
                if (plan != null) {
                    PlanVerifier.verify(plan);
                    check(plan.patternTimesExact().equals(old), "ordinal changed");
                    check(plan.initial().equals(Map.of(key, 72L)), "inventory mismatch");
                }
            }
            check(b.reservedBytes() == 0, "repair storage");
        }
    }

    private static void mixed() {
        var b = budget();
        var tool = new Candidate<>(new Amount<>("read", 1), null, true, true);
        var read = new Input<>(1, List.of(tool));
        var split = new Input<>(3, List.of(candidate("A"), candidate("B")), InputMode.MIXED);
        var recipe = entry("mixed", List.of(read, read, split), "out", 1).recipe();
        try (var domain = recipe.domain(b)) {
            long memory = domain.markResolved();
            check(domain.payable(key -> BigInteger.ONE) == null, "same read entity spent twice");
            var amounts = Map.of("A", BigInteger.TWO, "B", BigInteger.ONE, "read", BigInteger.TWO);
            var ordinal = domain.payable(amounts::get);
            var firing = domain.resolve(ordinal);
            var graph = new GraphRecipe<>("mixed", "mixed", firing.slots(), firing.outputs());
            check(graph.inputs().equals(Map.of("A", 2L, "B", 1L, "read", 2L)), "mixed demand");
            check(graph.reusableInputs().equals(Map.of("read", 2L)), "read balance");
            check(domain.coveredPrefix().signum() == 0, "claimed prefix");
            long before = b.reservedBytes();
            long transferred = domain.transferResolved(memory);
            check(transferred > 0 && b.reservedBytes() == before, "non-atomic transfer");
            b.release(transferred);
            check(b.reservedBytes() == memory, "temporary resolution storage");
        }
        check(b.reservedBytes() == 0, "mixed storage");
    }

    private static void returnedSeeds() {
        var finish = new GraphRecipe<>("deliver", "deliver", List.of(new GraphRecipe.Slot<>("A", 1)), Map.of("G", 1L));
        var plan = new GraphPlan<>("G", 1, true, new PlanStep.Batch("deliver", 1), Map.of("deliver", finish),
                Map.of("A", 1L), Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        for (boolean extra : List.of(true, false)) {
            // Every firing spends A. A single A output is only a return.
            // Consuming one container can yield an additional A, which makes
            // A a genuine growth seed even though that edge is optional.
            var container = new Candidate<>(new Amount<>("container", 1), extra ? "A" : "empty", false);
            var rows = List.of(new Input<>(1, List.of(candidate("A"))),
                    new Input<>(1, List.of(candidate("raw"), container)));
            var source = entry("source", rows, "A", 1);
            var b = budget();
            try (var guard = new CapturedStartupVerification<>(List.of(source), Map.of("A", List.of(0)),
                    plan, plan.initial(), Set.of(), b, false)) {
                while (!guard.step()) {}
                check(guard.accepted() == !extra, "net return " + guard.reason());
            }
            check(b.reservedBytes() == 0, "return storage");
        }
    }

    private static void check(boolean ok, String message) {
        checks++;
        if (!ok) throw new AssertionError(message);
    }
}
