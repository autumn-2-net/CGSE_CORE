// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.cgse.core.CountPeriodPipelineTest.*;

/** The feedback coordinate may appear after a product leaving the cycle. */
public final class TerminalCoproductTest {
    public static void main(String[] args) throws Exception {
        exercise("ratio-tight-128", true);
        exercise("extra-256-a", false);
        for (int ash : new int[] {0, 13}) forced(ash);
        refusal();
        lifecycle();
        System.out.println("Terminal coproducts passed fixed and FULL replay, demand, ownership and refusal checks");
    }

    private static PlanningBudget budget() {
        return new PlanningBudget(0, WORK, WORK, 8192, 256L << 20, () -> false, System::nanoTime);
    }

    private static void exercise(String name, boolean tail) throws Exception {
        var original = read(name);
        var recipes = new ArrayList<>(original.recipes());
        var first = recipes.get(0);
        var outputs = new LinkedHashMap<String, Long>();
        outputs.put("slag", 1L);
        outputs.putAll(first.outputs());
        recipes.set(0, recipe(first.id(), first.inputs(), outputs));
        if (tail) {
            var finish = recipes.get(recipes.size() - 1);
            var inputs = new LinkedHashMap<>(finish.inputs());
            inputs.put("slag", original.counts().get(first.id()).longValueExact());
            recipes.set(recipes.size() - 1, recipe(finish.id(), inputs, finish.outputs()));
        } else Collections.reverse(recipes);
        var f = new Fixture(recipes, original.stock(), original.counts());
        var fixed = budget();
        try (var model = RecipeCountModel.forShell(recipes, Map.of("target", BigInteger.ONE), f.stock(), Set.of(), fixed)) {
            var counts = model.recipes.stream().map(r -> f.counts().get(r.id())).toArray(BigInteger[]::new);
            try (var work = new CountSchedule<>(model, counts, fixed)) {
                while (!work.step()) {}
                check(work.result() == CountSchedule.Result.WITNESS, "No fixed witness " + name);
                verify(f, work.witness(), f.stock(), f.counts(), false);
            }
            // The general scheduler may finish with grouped batches first.
            // Independently require the periodic search to recover a reusable
            // cycle with the same exact counts and no new stock.
            try (var cycle = new CountPeriodSchedule<>(model, counts, fixed)) {
                while (!cycle.step()) {}
                check(cycle.witness() != null, "No period " + name);
                verify(f, cycle.witness(), f.stock(), f.counts(), true);
            }
        }
        check(fixed.reservedBytes() == 0, "Fixed search leaked");

        // No fixed counts or reference execution order enter the planner.
        var full = budget();
        var plan = new GraphPlanner<>(new GraphCompiler<>(recipes)).plan("target", 1, f.stock(), false, true, full);
        check(plan != null && plan.status().executable() && plan.missingExact().isEmpty(), "No funded FULL plan " + name);
        PlanVerifier.verify(plan);
        var initial = new LinkedHashMap<String, Long>();
        plan.initialExact().forEach((key, count) -> {
            check(count.compareTo(BigInteger.valueOf(f.stock().getOrDefault(key, 0L))) <= 0, "Invented stock");
            initial.put(key, count.longValueExact());
        });
        verify(f, plan.steps(), initial, plan.patternTimesExact(), true);
        check(full.reservedBytes() == 0, "FULL search leaked");
        System.out.println(name + " fixed=" + fixed.searchWork() + " full=" + full.searchWork());
    }

    private static List<GraphRecipe<String>> ring() {
        var recipes = new ArrayList<GraphRecipe<String>>();
        recipes.add(recipe("r0", Map.of("x6", 1L), Map.of("slag", 2L, "x0", 1L, "ash", 3L)));
        for (int i = 1; i < 7; i++) recipes.add(recipe("r" + i, Map.of("x" + (i - 1), 1L), Map.of("x" + i, 1L)));
        return recipes;
    }

    private static void forced(int ash) {
        // Even with enough held slag, forced production requires four turns.
        // A second output can raise that to five, with the same turns serving both.
        var recipes = ring();
        var stock = Map.of("x6", 1L, "slag", 99L);
        var demand = Map.of("slag", BigInteger.valueOf(7), "ash", BigInteger.valueOf(ash));
        var b = budget();
        try (var selection = new RegionSelection<>(new GraphCompiler.Region<>(recipes, true), demand,
                stock, "slag", 7, true, true, b)) {
            while (!selection.step()) {}
            var choice = selection.result();
            var turns = BigInteger.valueOf(ash == 0 ? 4 : 5);
            check(choice != null && choice.runs().equals(turns), "Incorrect joint terminal floor");
            check(choice.seeds().equals(Map.of("x6", 1L)), "Starting token was lost");
            var counts = new LinkedHashMap<String, BigInteger>();
            recipes.forEach(r -> counts.put(r.id(), turns));
            CountPeriodBoundaryTest.replay(PlanStep.repeat(choice.body(), choice.runs()), recipes, stock, counts);
        }
        check(b.reservedBytes() == 0, "Demand propagation leaked");
    }

    private static void coupled(GraphRecipe<String> variant, int turns) {
        var recipes = ring();
        recipes.set(2, variant);
        var stock = Map.of("x6", 1L);
        var b = budget();
        try (var direct = trial(recipes, b)) {
            while (!direct.step()) {}
            var plan = direct.result();
            // The single-producer shortcut may decline. If it takes this
            // graph it must account for internal consumption and coproducts.
            if (plan != null) {
                var held = new LinkedHashMap<>(Map.of("x6", BigInteger.ONE));
                var byId = new LinkedHashMap<String, GraphRecipe<String>>();
                for (var r : recipes) byId.put(r.id(), r);
                replay(PlanStep.repeat(plan.body(), plan.runs()), byId, held, new HashMap<>(), new boolean[1]);
                check(held.getOrDefault("slag", BigInteger.ZERO).compareTo(BigInteger.TEN) >= 0, "Underpaid slag");
            }
        }
        check(b.reservedBytes() == 0, "Shortcut leaked");
        recipes.add(recipe("finish", Map.of("slag", 10L), Map.of("target", 1L)));
        var expected = new LinkedHashMap<String, BigInteger>();
        for (var r : recipes) expected.put(r.id(), r.id().equals("finish") ? BigInteger.ONE : BigInteger.valueOf(turns));
        try (var model = RecipeCountModel.forShell(recipes, Map.of("target", BigInteger.ONE), stock, Set.of(), b)) {
            var counts = model.recipes.stream().map(r -> expected.get(r.id())).toArray(BigInteger[]::new);
            try (var work = new CountSchedule<>(model, counts, b)) {
                while (!work.step()) {}
                check(work.result() == CountSchedule.Result.WITNESS, "Lost a coupled cycle");
                verify(new Fixture(recipes, stock, expected), work.witness(), stock, expected, false);
            }
        }
        check(b.reservedBytes() == 0, "Coupled schedule leaked");
    }

    private static void refusal() {
        // A turn yields either 2 - 1 or 2 + 1 units of slag.
        coupled(recipe("r2", Map.of("x1", 1L, "slag", 1L), Map.of("x2", 1L)), 10);
        coupled(recipe("r2", Map.of("x1", 1L), Map.of("x2", 1L, "slag", 1L)), 4);

        // The fixed repeat produces eight slag. Its suffix needs nine.
        var recipes = ring();
        recipes.add(recipe("finish", Map.of("slag", 9L), Map.of("target", 1L)));
        var b = budget();
        try (var model = RecipeCountModel.forShell(recipes, Map.of("target", BigInteger.ONE), Map.of("x6", 1L), Set.of(), b)) {
            var counts = model.recipes.stream().map(r -> r.id().equals("finish") ? BigInteger.ONE : BigInteger.valueOf(4))
                    .toArray(BigInteger[]::new);
            try (var work = new CountPeriodSchedule<>(model, counts, b)) {
                while (!work.step()) {}
                check(work.witness() == null, "Unfunded tail");
            }
            model.graphMode = GraphMode.ACYCLIC;
            try (var work = new CountPeriodSchedule<>(model, counts, b)) {
                check(work.step() && work.witness() == null && !work.blockedEndpoint(), "Cyclic fallback");
            }
        }
        check(b.reservedBytes() == 0, "Rejected suffix leaked");
    }

    private static UniqueRegionPeriod<String> trial(List<GraphRecipe<String>> recipes, PlanningBudget b) {
        var bindings = new LinkedHashMap<String, GraphRecipe<String>>();
        recipes.forEach(r -> bindings.put(r.id(), r));
        return new UniqueRegionPeriod<>(recipes, bindings, Map.of("slag", BigInteger.TEN),
                Map.of("x6", 1L), Set.of(), "slag", 10, false, true, b).cyclicComponent();
    }

    private static void lifecycle() {
        var stop = new AtomicBoolean();
        var b = new PlanningBudget(0, WORK, WORK, 8192, 256L << 20, stop::get, System::nanoTime);
        try (var trial = trial(ring(), b)) {
            check(!trial.step(), "Expected a retained proposal");
            stop.set(true);
            try { trial.step(); throw new AssertionError("Cancellation ignored"); }
            catch (CancellationException expected) { /* expected */ }
        }
        check(b.reservedBytes() == 0, "Cancelled trial leaked");
        b = budget();
        try (var trial = trial(ring(), b)) {
            long held = b.availableBytes();
            check(b.tryReserve(held), "Cannot reduce workspace");
            try {
                while (!trial.step()) {}
                check(trial.result() == null && b.availableBytes() == 0, "Refused index produced a plan");
            } finally { b.release(held); }
        }
        check(b.reservedBytes() == 0, "Failed allocation leaked");
    }
}
