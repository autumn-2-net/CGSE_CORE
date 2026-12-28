// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** A unit bill excludes strict descent only after a proof on the same stock. */
public final class ScopedUnitRefillTest {
    private static final Map<String, Long> END = Map.of("A", 1L);

    private static void check(boolean ok, String why) {
        if (!ok) throw new AssertionError(why);
    }

    private static PlanningBudget budget() {
        return new PlanningBudget(0, 2_000_000, 2_000_000, 8192, 128L << 20, () -> false, System::nanoTime);
    }

    private static void add(List<GraphRecipe<String>> recipes, String type, int index, long units) {
        String name = type + index;
        var out = new LinkedHashMap<String, Long>();
        out.put("p" + index, 1L);
        out.put("L", units);
        out.put("R", 9 - units);
        recipes.add(new GraphRecipe<>(name, name,
                List.of(new GraphRecipe.Slot<>("w" + index, 1, 0), new GraphRecipe.Slot<>(type, 1, 1)), out));
    }

    private record Replay(GraphPlan<String> answer, long work) {}

    private static Replay replay(GraphCompiler<String> compiler, GraphPlan<String> plan,
                                 Map<String, Long> stock, boolean proved) {
        GraphPlan<String> answer;
        var budget = budget();
        try (var expansion = new MissingMaterialExpansion<>(compiler, plan, stock, Set.of(), Set.of(),
                true, false, budget).refineCycles(true).refineSources(true).requestedSeeds(END)) {
            expansion.retainUnchanged(proved);
            while (!expansion.step()) { }
            answer = expansion.result();
        }
        check(budget.reservedBytes() == 0, "expansion charge");
        return new Replay(answer, budget.searchWork());
    }

    // Keep the physical word fixed even if another search gets to a
    // different, equally cheap bill first. Pairs of positions symmetric
    // about the center give L=R=9 for either input.
    private static GraphPlan<String> balanced(GraphCompiler<String> compiler, List<GraphRecipe<String>> recipes,
                                               Map<String, Long> stock) {
        var word = new ArrayList<PlanStep>();
        var bindings = new LinkedHashMap<String, GraphRecipe<String>>();
        for (var recipe : recipes) bindings.put(recipe.id(), recipe);
        for (int i = 0; i < 8; i++) {
            String feed = stock.get("B") < 4 || i < 2 || i >= 6 ? "A" : "B";
            word.add(new PlanStep.Batch(feed + i, 1));
        }
        word.add(new PlanStep.Batch("finish", 1));
        var budget = budget();
        try (var candidate = new AllocationSearch.Candidate<>(new PlanStep.Sequence(word), bindings, "T", 1,
                stock, END, Set.of(), false, true, true, budget, System.nanoTime())
                .startupCatalog(compiler.verificationCatalog(), Set.of())) {
            while (!candidate.step()) { }
            check(candidate.plan != null && candidate.plan.netProductionVerified(), "invalid starting witness");
            return candidate.plan;
        } finally {
            check(budget.reservedBytes() == 0, "initial witness charge");
        }
    }

    private static void run(int b) {
        var recipes = new ArrayList<GraphRecipe<String>>();
        var finish = new ArrayList<GraphRecipe.Slot<String>>();
        var stock = new LinkedHashMap<String, Long>();
        stock.put("A", 4L);
        stock.put("B", (long) b);
        for (int i = 0; i < 8; i++) {
            stock.put("w" + i, 1L);
            add(recipes, "A", i, i + 1);
            add(recipes, "B", i, 8 - i);
            finish.add(new GraphRecipe.Slot<>("p" + i, 1, i));
        }
        finish.add(new GraphRecipe.Slot<>("L", 36, 8));
        finish.add(new GraphRecipe.Slot<>("R", 36, 9));
        recipes.add(new GraphRecipe<>("finish", "finish", finish, Map.of("T", 1L)));
        var compiler = new GraphCompiler<>(recipes);
        var budget = budget();
        var work = new GraphPlanningWork<>(compiler, "T", 1, stock, Set.of(), END, false, true, budget);
        GraphPlan<String> plan;
        try {
            while (!work.step()) { }
            plan = work.result();
            // Eight workpieces each require a feed, with one A retained.
            check(work.latest().originalInfeasible(), "missing inventory proof");
            check(plan.netProductionVerified() && plan.seeds().equals(END), "production or final A");
        } finally {
            work.close();
        }
        check(budget.reservedBytes() == 0, "planning charge");

        plan = balanced(compiler, recipes, stock);
        var reference = replay(compiler, plan, stock, false);
        var bounded = replay(compiler, plan, stock, true);
        check(Objects.equals(bounded.answer.refillOptimality(), reference.answer.refillOptimality()),
                "scheduling granted a proof");
        if (b == 4) {
            check(plan.missingExact().equals(Map.of("A", BigInteger.ONE)), "wrong unit payment");
            check(bounded.work < reference.work && PlanRetention.sameWitness(plan, bounded.answer),
                    "dominated balance search reopened");
        } else {
            // With three B available and even A usage, six A runs are
            // required to pay only A. Three of those must be purchased.
            check(plan.missingExact().equals(Map.of("A", BigInteger.valueOf(5))), "wrong opening invoice");
            for (var trial : List.of(reference, bounded)) {
                check(trial.answer.missingExact().equals(Map.of("A", BigInteger.valueOf(3))),
                        "one-key bill still needs descent");
            }
        }
    }

    public static void main(String[] args) {
        run(4);
        run(3);
        System.out.println("ScopedUnitRefillTest PASS");
    }
}
