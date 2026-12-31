// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** A dormant template still names its recipes. A later live use may share that template. */
public final class ZeroRepeatBindingTest {
    private static PlanningBudget budget() {
        return new PlanningBudget(0, 100_000, 100_000, 0, 4L << 20, () -> false, () -> 0L);
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static GraphRecipe<String> make(String id, String input) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(input, 1)), Map.of("T", 1L));
    }

    private static void proposal(boolean excluded) {
        var recipes = List.of(make("idle", "ore"), make("go", "raw"));
        var compiler = new GraphCompiler<>(recipes);
        var word = new PlanStep.Sequence(List.of(new PlanStep.Repeat(new PlanStep.Batch("idle", 1), 0),
                new PlanStep.Batch("go", 1)));
        var skip = excluded ? Set.of("idle") : Set.<String>of();
        var b = budget();
        var counts = compiler.countClosure("T", Set.of(), skip, b).recipes().stream()
                .map(r -> r.id().equals("go") ? BigInteger.ONE : BigInteger.ZERO).toArray(BigInteger[]::new);
        try (var search = new IntegerCountSearch<>(compiler, "T", 1, Map.of("raw", 1L), Map.of(), Set.of(), skip,
                true, true, b, 0);
             var branch = search.proposal(counts, word)) {
            BranchTurns.drive(branch);
            var p = search.confirmedPlan();
            check(!search.confirmedInfeasible(), "proposal decided the full domain");
            if (excluded) check(p == null, "an excluded template escaped its domain");
            else {
                check(p != null && p.steps() == word && p.recipes().get("idle") == recipes.get(0), "lost template");
                check(p.patternTimes().equals(Map.of("go", 1L)), "charged a dormant batch");
                check(p.initial().equals(Map.of("raw", 1L)) && p.seeds().isEmpty(), "unnecessary opening");
                PlanVerifier.verify(p);
            }
        }
        check(b.reservedBytes() == 0, "proposal memory");
    }

    private static void shared(boolean live, boolean reverse) {
        var outputs = Map.of("A", 1L, "T", 1L);
        var physical = new GraphRecipe<>("return", "return", List.of(new GraphRecipe.Slot<>("A", 1)), outputs);
        var read = new GraphRecipe<>("read", "read", List.of(new GraphRecipe.Slot<>("A", 1, 0, true, true)), outputs);
        var shared = new PlanStep.Sequence(List.of(new PlanStep.Batch("return", 1)));
        var asleep = new PlanStep.Repeat(new PlanStep.Repeat(shared, Long.MAX_VALUE), 0);
        var steps = new ArrayList<PlanStep>(List.of(asleep, new PlanStep.Batch("read", 1)));
        if (live) steps.add(shared);
        if (reverse) Collections.reverse(steps);
        var word = new PlanStep.Sequence(steps);
        var b = budget();
        var stock = Map.of("A", 1L);
        try (var assembly = new AllocationSearch.Candidate<>(word, Map.of("return", physical, "read", read),
                "T", live ? 2 : 1, stock, Map.of(), Set.of(), true, true, false, b, 0)) {
            while (!assembly.step()) {}
            var p = assembly.plan;
            check(p != null && p.steps() == word && p.recipes().size() == 2, "lost structural binding");
            check(p.seeds().equals(live ? stock : Map.of()), "wrong physical return obligation");
            var active = p.activeBindings();
            check(active == null || active.contains("return") == live, "wrong active index");
            check(p.patternTimes().equals(live ? Map.of("read", 1L, "return", 1L) : Map.of("read", 1L)),
                    "wrong multiplicity");
            PlanVerifier.verify(p);
        }
        check(b.reservedBytes() == 0, "shared template memory");
    }

    private static void domain(GraphMode mode, boolean missing) {
        var word = new PlanStep.Sequence(List.of(new PlanStep.Repeat(new PlanStep.Batch("idle", 1), 0),
                new PlanStep.Batch("go", 1)));
        var go = make("go", "raw");
        var rows = missing ? Map.of("go", go) : Map.of("idle", make("idle", "ore"), "go", go);
        var b = budget();
        try (var assembly = new AllocationSearch.Candidate<>(word, rows, "T", 1, Map.of(), Map.of("raw", 1L),
                Set.of(), true, true, true, b, 0, mode)) {
            while (!assembly.step()) {}
            var p = assembly.plan;
            if (missing) check(p == null, "accepted a binding outside the current domain");
            else {
                check(p != null && p.missing().equals(Map.of("raw", 2L)), "mispriced coverage");
                check(p.seeds().equals(Map.of("raw", 1L)), "dropped explicit seed");
                PlanVerifier.verify(p.fundedForVerification());
            }
        }
        check(b.reservedBytes() == 0, "preview memory");
    }

    public static void main(String[] args) {
        for (boolean flag : List.of(false, true)) {
            proposal(flag);
            for (boolean reverse : List.of(false, true)) shared(flag, reverse);
            for (var mode : GraphMode.values()) domain(mode, flag);
        }
    }
}
