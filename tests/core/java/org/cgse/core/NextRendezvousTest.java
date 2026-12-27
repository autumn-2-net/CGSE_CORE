// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

/** Synchronized token moves with read arcs, uniform feed and a fixed terminal bill. */
public final class NextRendezvousTest {
    private static final long WORK = 60_000_000;

    public static void main(String[] args) {
        solve(9, true);
        solve(69, false);
        limits();
        collision();
        System.out.println("Rendezvous shortest paths, funding, collision fallback and ownership passed");
    }

    private static PlanningBudget budget(AtomicBoolean stop) {
        return new PlanningBudget(0, WORK, WORK, 8192, 256L << 20, stop::get, System::nanoTime);
    }

    private static void check(boolean ok, String failure) {
        if (!ok) throw new AssertionError(failure);
    }

    private static GraphRecipe<String> rule(String id, Map<String, Long> inputs, Map<String, Long> outputs) {
        return new GraphRecipe<>(id, id, inputs.entrySet().stream().map(e ->
                new GraphRecipe.Slot<>(e.getKey(), e.getValue())).toList(), outputs);
    }

    private static Map<String, Long> state(int i) {
        return Map.of("s" + i, 1L, "x" + (i % 2), 1L, "guard", 1L);
    }

    private static Map<String, Long> bill(int i) {
        var inputs = new LinkedHashMap<>(state(i));
        inputs.put("fuel", 3L);
        inputs.put("water", 2L);
        return inputs;
    }

    private static List<GraphRecipe<String>> chain(int length) {
        var recipes = new ArrayList<GraphRecipe<String>>();
        for (int i = 0; i < length; i++) {
            recipes.add(rule("up" + i, bill(i), state(i + 1)));
            recipes.add(rule("back" + i, bill(i + 1), state(i)));
        }
        // Waste has no consumer and may be absent from the backward closure.
        recipes.add(rule("dead", bill(0), Map.of("guard", 1L, "s" + length, 1L, "waste", 1L)));
        recipes.add(rule("deliver", bill(length), Map.of("goal", 1L)));
        return recipes;
    }

    private static Map<String, Long> stock(int length) {
        var stock = new LinkedHashMap<>(state(0));
        stock.put("fuel", 3L * (length + 1));
        stock.put("water", 2L * (length + 1));
        return stock;
    }

    private static void solve(int length, boolean reverse) {
        var recipes = chain(length);
        if (reverse) Collections.reverse(recipes);
        var b = budget(new AtomicBoolean());
        try (var search = new IntegerCountSearch<>(new GraphCompiler<>(recipes), "goal", 1, stock(length),
                Map.of(), Set.of(), Set.of(), false, true, b, 0)) {
            while (!search.step()) {}
            var plan = search.result();
            check(plan != null && plan.feasible() && plan.missingExact().isEmpty(), "Missing witness");
            check(b.diagnostics().contains("count_rendezvous"), "Exchange skipped");
            PlanVerifier.verify(plan);
            // Only up advances the position without irreversibly losing x.
            // Exact feed covers length moves and one delivery.
            check(plan.patternTimesExact().size() == length + 1, "Used a detour");
            for (int i = 0; i < length; i++)
                check(BigInteger.ONE.equals(plan.patternTimesExact().get("up" + i)), "Missing advance " + i);
            check(BigInteger.ONE.equals(plan.patternTimesExact().get("deliver")), "No delivery");
            plan.initialExact().forEach((key, units) -> check(units.compareTo(
                    BigInteger.valueOf(stock(length).getOrDefault(key, 0L))) <= 0, "Invented " + key));
            System.out.println("moves=" + length + " reverse=" + reverse + " work=" + b.searchWork());
        }
        check(b.reservedBytes() == 0, "Successful search leaked");
    }

    private static void limits() {
        for (int i = 0; i < 5; i++) {
            var stop = new AtomicBoolean();
            var b = budget(stop);
            if (i == 0) b.proofJournal(new CountProof.Journal(1L << 20));
            var stock = stock(9);
            if (i == 2) stock.merge("water", -1L, Long::sum);
            if (i == 3) stock.remove("guard");
            try (var model = RecipeCountModel.forShell(chain(9), Map.of("goal", BigInteger.ONE), stock, Set.of(), b)) {
                if (i == 1) model.graphMode = GraphMode.ACYCLIC;
                try (var shell = CountShellCompilation.create(model, "goal");
                     var search = CountRendezvous.create(model, shell)) {
                    if (i < 2) {
                        if (i == 0) check(shell.targetPeeled() && shell.possibleRendezvous(), "Missing exchange structure");
                        check(search == null, i == 0 ? "Rendezvous entered proof export" : "Rendezvous entered ACYCLIC");
                    } else if (i < 4) {
                        check(search != null, "Missing exchange search for a funding check");
                        while (!search.step(WORK)) {}
                        check(search.witness() == null, "Missing read arc or tail feed");
                    } else {
                        check(search != null, "Missing exchange search for a memory check");
                        long initial = b.reservedBytes();
                        while (b.reservedBytes() == initial) check(!search.step(WORK), "No frontier");
                        long rest = b.availableBytes();
                        check(b.tryReserve(rest), "Cannot reduce workspace");
                        try {
                            while (!search.step(WORK)) {}
                            check(search.witness() == null, "Allocated beyond limit");
                        } finally { b.release(rest); }
                        try (var again = CountRendezvous.create(model, shell)) {
                            check(!again.step(WORK), "No retained setup");
                            stop.set(true);
                            try { again.step(WORK); throw new AssertionError("Ignored cancellation"); }
                            catch (CancellationException expected) { /* expected */ }
                        }
                    }
                }
            }
            check(b.reservedBytes() == 0, "Rejected search leaked");
        }
    }

    private static void collision() {
        // A two-unit intermediate is physically required. A bit-set probe
        // declines it, leaving the full integer search free to use that path.
        var recipes = new ArrayList<GraphRecipe<String>>();
        recipes.add(rule("a", Map.of("a", 1L, "lock", 1L), Map.of("b", 1L, "tag", 1L)));
        recipes.add(rule("c", Map.of("b", 1L, "tag", 1L), Map.of("c", 1L, "seal", 1L)));
        recipes.add(rule("d", Map.of("b", 1L, "seal", 1L), Map.of("d", 1L, "lock", 1L)));
        recipes.add(rule("end", Map.of("c", 1L, "d", 1L, "lock", 1L), Map.of("goal", 1L)));
        for (int i = 0; i < 12; i++)
            recipes.add(rule("swap" + i, Map.of("b", 1L, "seal", 1L), Map.of("seal", 1L, "junk" + i, 1L)));
        var stock = Map.of("a", 1L, "b", 1L, "lock", 1L);
        var b = budget(new AtomicBoolean());
        try (var model = RecipeCountModel.forShell(recipes, Map.of("goal", BigInteger.ONE), stock, Set.of(), b);
             var shell = CountShellCompilation.create(model, "goal");
             var probe = CountRendezvous.create(model, shell)) {
            while (!probe.step(WORK)) {}
            check(probe.witness() == null, "Collision was silently merged");
        }
        try (var search = new IntegerCountSearch<>(new GraphCompiler<>(recipes), "goal", 1, stock,
                Map.of(), Set.of(), Set.of(), false, true, b, 0)) {
            while (!search.step()) {}
            var plan = search.result();
            check(plan != null && plan.feasible() && plan.missingExact().isEmpty(), "Lost original search");
            PlanVerifier.verify(plan);
        }
        check(b.reservedBytes() == 0, "Fallback leaked");
    }
}
