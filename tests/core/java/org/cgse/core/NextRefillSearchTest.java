// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

/** Preferences that never affect the backward word must not hide the last useful pair. */
public final class NextRefillSearchTest {
    private static int checks;
    private static void check(boolean valid, Object detail) {
        checks++;
        if (!valid) throw new AssertionError(detail);
    }

    private static PlanningBudget budget(long work, AtomicBoolean stop) {
        return new PlanningBudget(0, work, work, 0, 64L << 20, stop::get, System::nanoTime, true);
    }

    private static GraphRecipe<String> recipe(String id, Map<String, Long> in, Map<String, Long> out) {
        return MissingMaterialExpansionTest.recipe(id, in, out);
    }

    private static void pair(int length, long scale, long held, boolean reverse, boolean preserve) {
        var recipes = new ArrayList<GraphRecipe<String>>();
        var steps = new ArrayList<PlanStep>();
        // These retained bindings can be selected in the catalog. No actual
        // firing in this order cares which supplier would have made D.
        for (int i = 0; i < 6; i++) {
            recipes.add(recipe("spare" + i, Map.of("input", 1L), Map.of("D", 1L, "offcut" + i, 2L)));
        }
        String last = "raw";
        for (int i = 0; i < length; i++) {
            var id = "chain" + i;
            recipes.add(recipe(id, Map.of(last, 1L), Map.of(id, 1L)));
            steps.add(PlanStep.batch(id, BigInteger.valueOf(4 * scale)));
            last = id;
        }
        var x = recipe("x", Map.of(last, 1L), Map.of("A", 3L, "B", 1L));
        var y = recipe("y", Map.of(last, 1L), Map.of("A", 1L, "B", 3L));
        recipes.add(reverse ? y : x);
        recipes.add(reverse ? x : y);
        recipes.add(recipe("end", Map.of("A", 4 * scale, "B", 4 * scale), Map.of("G", 1L)));
        steps.add(new PlanStep.Batch("x", 4 * scale));
        steps.add(new PlanStep.Batch("end", 1));
        var stock = Map.of("raw", held);
        var old = RefillWordPruningTest.preservation(RefillWordPruningTest.literalPlan(recipes,
                new PlanStep.Sequence(steps), Map.of(), stock, Set.of()), preserve);
        RefillWordPruningTest.literalVerify(old, stock, Set.of());
        old.markNetProductionVerified();
        var b = budget(300_000, new AtomicBoolean());
        GraphPlan<String> result;
        try (var work = new CountSourceMoves<>(new GraphCompiler<>(recipes), old, stock, Set.of(), Set.of(),
                true, false, b, null)) {
            while (!work.step()) {}
            result = work.result();
        }
        check(b.reservedBytes() == 0, "unreleased");
        RefillWordPruningTest.literalVerify(result, stock, Set.of());
        // 8s outputs, four per firing. Exactly s of each attains this bound.
        long needed = 2 * scale - held;
        check(result.missing().equals(needed == 0 ? Map.of() : Map.of("raw", needed)),
                length + "/" + scale + "/" + held + "/" + reverse + " " + result.missing() + " " + b.diagnostics());
        check(result.patternTimes().get("x") == scale && result.patternTimes().get("y") == scale, result.patternTimes());
    }

    private static void checkedFold() {
        var source = recipe("press", Map.of("sheet", 2L), Map.of("G", 1L));
        var step = new PlanStep.Batch("press", 3);
        var b = budget(60_000, new AtomicBoolean());
        try (var candidate = new AllocationSearch.Candidate<>(step, Map.of("press", source), "G", 3L, Map.of(),
                Map.of(), Set.of(), false, true, true, b, System.nanoTime())) {
            while (!candidate.step()) {}
            var plan = candidate.plan;
            check(plan != null && plan.missing().equals(Map.of("sheet", 6L)), "sheet bill");
            var replay = new RefillWitnessCheck<>(new GraphCompiler<>(List.of(source)), Map.of(), Set.of(),
                    Map.of(), Set.of(), true, b);
            replay.fromAssembly(candidate);
            while (!replay.step(plan)) {}
            var fold = replay.takeFold();
            check(fold != null && replay.takeFold() == null, "one owner");
            replay.reset();
            try (var valid = fold.verify(plan.fundedForVerification(), b)) {
                while (!valid.step()) {}
                check(valid.checkedFold(plan) == fold.summary(), "same physical plan");
            }
            // The same recipe id can resolve to another ingredient and the
            // same step can be presented with insufficient inventory.
            var rebound = recipe("press", Map.of("ore", 1L), Map.of("G", 1L));
            for (int mode = 0; mode < 3; mode++) {
                var invalid = GraphPlan.ownedRefill(plan, mode == 0 ? new PlanStep.Batch("press", 4) : plan.steps(),
                        mode == 1 ? Map.of("press", rebound) : plan.recipes(),
                        mode == 2 ? Map.of("sheet", BigInteger.valueOf(5)) : plan.initialExact(),
                        Map.of(), GraphPlan.Result.FEASIBLE, 0);
                try (var verify = fold.verify(invalid, b)) {
                    while (!verify.step()) {}
                    throw new AssertionError("accepted changed contract " + mode);
                } catch (IllegalArgumentException expected) {
                    check(expected.getMessage().contains("Unfunded prefix"), expected);
                }
            }
            b.release(fold.bytes());
        }
        check(b.reservedBytes() == 0, "fold lease");
    }

    private static void growth() {
        for (int a = 1; a <= 8; a++) for (int b = 1; b <= 9; b++) {
            var slots = List.of(new GraphRecipe.Slot<>("catalyst", (long) a, 0),
                    new GraphRecipe.Slot<>("catalyst", 1L, 1), new GraphRecipe.Slot<>("ore", 1L, 2));
            var recipe = new GraphRecipe<>("r", "r", slots, Map.of("side", 1L, "catalyst", (long) b));
            check(recipe.productiveReturn() == (b > a + 1), "aggregate return");
        }
    }

    private static void cancellation() {
        var a = recipe("a", Map.of("ingot", 5L), Map.of("G", 1L));
        var recipes = new ArrayList<GraphRecipe<String>>();
        recipes.add(a);
        recipes.add(recipe("b", Map.of("q0", 1L), Map.of("G", 1L)));
        for (int i = 0; i < 128; i++)
            recipes.add(recipe("q" + i, Map.of(i == 127 ? "ingot" : "q" + (i+1), 1L), Map.of("q" + i, 1L)));
        var compiler = new GraphCompiler<>(recipes);
        var original = MissingMaterialExpansionTest.partial(a, Map.of());
        int interrupted = 0;
        boolean complete = false;
        for (int at = 0; !complete; at = Math.max(at + 1, at + at / 4)) {
            var stop = new AtomicBoolean();
            var b = budget(60_000, stop);
            try (var search = new CountSourceMoves<>(compiler, original, Map.of(), Set.of(), Set.of(), true, false, b, null)) {
                int n = 0;
                while (n < at && !search.step()) n++;
                if (n < at) {
                    check(search.result().missing().equals(Map.of("ingot", 1L)), search.result().missing());
                    complete = true;
                } else {
                    stop.set(true);
                    try {
                        search.step();
                        throw new AssertionError("lost cancellation");
                    } catch (CancellationException expected) {
                        interrupted++;
                    }
                }
            }
            check(b.reservedBytes() == 0, "cancelled trial " + at);
        }
        check(complete && interrupted > 0, "suspended work");
    }

    public static void main(String[] args) {
        growth();
        checkedFold();
        cancellation();
        for (int length : new int[]{2, 12, 25, 42}) for (long scale : new long[]{1, 5, 21})
            for (long held : new long[]{0L, 2 * scale - 1, 2 * scale})
                for (boolean reverse : new boolean[]{true, false})
                    for (boolean preserve : new boolean[]{false, true}) pair(length, scale, held, reverse, preserve);
        System.out.println("NextRefillSearchTest checks=" + checks);
    }
}
