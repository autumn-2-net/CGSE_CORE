// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.function.LongSupplier;

/** A physically dead multiset is a complete branch proof only on an already singleton count box. */
public final class CountFixedScopeTest {
    private static final class Deadline implements LongSupplier {
        PlanningBudget b;
        boolean stop, fired;
        @Override public long getAsLong() {
            if (stop && b != null && b.diagnostics().contains("count_schedule_por@") &&
                    b.diagnostics().contains("result=DEAD")) fired = true;
            return fired ? 2_000_000_000L : 1L;
        }
    }
    public static void main(String[] args) {
        for (String mode : args.length == 0 ? "root rootold control owner ownerold child childold positive positiveold".split(" ") : args)
            sample(mode);
    }

    private static void sample(String mode) {
        boolean child = mode.contains("child"), alternative = mode.contains("positive");
        var clock = new Deadline();
        var b = new PlanningBudget(50, 1_000_000, 1_000_000, 0, 64L << 20, () -> false, clock, !mode.contains("old"));
        clock.b = b;
        clock.stop = !mode.contains("control") && !alternative;
        var recipes = new ArrayList<GraphRecipe<String>>();
        recipes.add(new GraphRecipe<>("press", "press", List.of(new GraphRecipe.Slot<>("blank", 1)), Map.of("die", 1L)));
        recipes.add(new GraphRecipe<>("roll", "roll", List.of(new GraphRecipe.Slot<>("blank", 1)), Map.of("strip", 1L)));
        // Two unused residues remain in this component even when smelt is fixed off.
        // The material sum cannot prove a startup cut. The individual blank is still unique.
        recipes.add(new GraphRecipe<>("stamp", "stamp", List.of(new GraphRecipe.Slot<>("die", 1),
                new GraphRecipe.Slot<>("strip", 1), new GraphRecipe.Slot<>("flux", 1)),
                child || alternative ? Map.of("die", 1L, "blank", 1L, "plate", 1L, "ore", 1L, "slag", 1L) :
                        Map.of("die", 1L, "blank", 1L, "plate", 1L)));
        if (child || alternative) recipes.add(new GraphRecipe<>("smelt", "smelt",
                List.of(new GraphRecipe.Slot<>("ore", 1), new GraphRecipe.Slot<>("slag", 1)), Map.of("blank", 1L)));
        var compiler = new GraphCompiler<>(recipes);
        var stock = Map.of("blank", 1L, "flux", 1L, "ore", 1L, "slag", 1L);
        var seeds = Map.of("die", 1L);
        try {
            if (mode.contains("owner") || alternative) {
                try (var search = new IntegerCountSearch<>(compiler, "plate", 1, stock, seeds, Set.of(), Set.of(),
                        false, false, b, 0)) {
                    try { while (!search.step()) {} }
                    catch (PlanningBudget.Exhausted limit) { if (!clock.fired) throw limit; }
                    if (alternative) {
                        if (search.infeasible() || search.result() == null || !search.result().feasible())
                            throw new AssertionError("smelt a second blank and run both opening mills");
                    } else if (!b.diagnostics().contains("count_schedule_por@") || !search.infeasible())
                        throw new AssertionError("singleton physical closure did not reach count owner");
                }
                return;
            }
            try (var model = RecipeCountModel.create(compiler, "plate", 1, stock, seeds, Set.of(), Set.of(), false, b);
                 var execution = CountExecution.deferred(model, b)) {
                List<ExactLinearProgram.Constraint> current = List.of();
                if (child) {
                    int spare = 0;
                    while (!model.recipes.get(spare).id().equals("smelt")) spare++;
                    current = List.of(new ExactLinearProgram.Constraint(Map.of(spare, BigInteger.ONE), BigInteger.ZERO));
                }
                try (var branch = new IntegerCountBranch<>(model, execution, "plate", 1, stock, seeds, Set.of(),
                        false, false, b, 0, current)) {
                    branch.run(1_000_000, List.of(), List.of(), List.of(), null, () -> false);
                    System.out.println("scope=" + current + " low=" + Arrays.toString(branch.lower) +
                            " high=" + Arrays.toString(branch.upper) + " counts=" + Arrays.toString(branch.counts) +
                            " state=" + branch.state + " root=" + branch.proofContradiction +
                            " closed=" + branch.assumptionsClosed + " " + b.diagnostics());
                    if (!b.diagnostics().contains("count_schedule_por@") || branch.lower == null ||
                            !Arrays.equals(branch.lower, branch.upper)) throw new AssertionError("missed singleton fixture");
                    if (clock.stop && (!branch.assumptionsClosed || branch.proofContradiction == child ||
                            branch.state != IntegerCountBranch.State.DEAD))
                        throw new AssertionError("dead singleton did not close exactly its own scope");
                }
            }
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("leak " + b.reservedBytes());
        }
    }
}
