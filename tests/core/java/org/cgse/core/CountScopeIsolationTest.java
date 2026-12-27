// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** A dead press/roll count tuple is specific to its request and stock. */
public final class CountScopeIsolationTest {
    private static final Map<String, Long> RESERVE = Map.of("die", 1L);

    private static List<GraphRecipe<String>> mills(boolean chargedPerPush) {
        var in = new ArrayList<GraphRecipe.Slot<String>>();
        in.add(new GraphRecipe.Slot<>("die", 1));
        in.add(new GraphRecipe.Slot<>("strip", 1));
        in.add(new GraphRecipe.Slot<>("flux", 1));
        if (chargedPerPush) in.add(new GraphRecipe.Slot<>("setup", 1, 3, true, false));
        return List.of(
                new GraphRecipe<>("press", "press", List.of(new GraphRecipe.Slot<>("blank", 1)), Map.of("die", 1L)),
                new GraphRecipe<>("roll", "roll", List.of(new GraphRecipe.Slot<>("blank", 1)), Map.of("strip", 1L)),
                new GraphRecipe<>("stamp", "stamp", in, Map.of("die", 1L, "blank", 1L, "plate", 1L)));
    }

    private static PlanningBudget budget(boolean next) {
        return new PlanningBudget(0, 1_000_000, 1_000_000, 0, 64L << 20, () -> false, System::nanoTime, next);
    }

    private static void order(GraphCompiler<String> compiler, Map<String, Long> stock,
                              Set<String> emitted, boolean next, boolean feasible) {
        var b = budget(next);
        try (var owner = new IntegerCountSearch<>(compiler, "plate", 1, stock, RESERVE, emitted, Set.of(),
                false, false, b, 0)) {
            while (!owner.step()) {}
            if (feasible && (owner.infeasible() || owner.result() == null || !owner.result().feasible()))
                throw new AssertionError("a previously dead count tuple escaped into the next order");
            if (!feasible && (!owner.infeasible() || owner.result() != null))
                throw new AssertionError("the one-blank order did not close");
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("leak " + b.reservedBytes());
        }
    }

    public static void main(String[] args) {
        for (String mode : args.length == 0 ? "orders ordersold autonomous autonomousold setup setupold".split(" ") : args)
            sample(mode);
    }

    private static void sample(String mode) {
        boolean next = !mode.contains("old");
        var low = Map.of("blank", 1L, "flux", 1L);
        if (mode.contains("orders")) {
            var compiler = new GraphCompiler<>(mills(false));
            order(compiler, low, Set.of(), next, false);
            // One additional blank or an outside supply funds both opening operations.
            order(compiler, Map.of("blank", 2L, "flux", 1L), Set.of(), next, true);
            order(compiler, low, Set.of("blank"), next, true);
            // The die on hand permits roll + stamp and remains available at the end.
            order(compiler, Map.of("blank", 1L, "flux", 1L, "die", 1L), Set.of(), next, true);
            order(compiler, low, Set.of(), next, false);
            return;
        }
        boolean perPush = mode.contains("setup");
        var compiler = new GraphCompiler<>(mills(perPush));
        var stock = perPush ? Map.of("blank", 1L, "flux", 1L, "setup", 1L) : low;
        var b = budget(next);
        try (var model = RecipeCountModel.create(compiler, "plate", 1, stock, RESERVE, Set.of(), Set.of(), false, b);
             var execution = CountExecution.deferred(model, b);
             var branch = new IntegerCountBranch<>(model, execution, "plate", 1, stock, RESERVE, Set.of(),
                     false, false, b, 0, List.of())) {
            var counts = new BigInteger[]{BigInteger.ONE, BigInteger.ONE, BigInteger.ONE};
            var schedule = new CountSchedule<>(model, counts, b);
            branch.scheduledCandidate(schedule);
            branch.run(1_000_000, List.of(), List.of(), List.of(), null, () -> false);
            if (schedule.result() != (perPush ? CountSchedule.Result.UNKNOWN : CountSchedule.Result.DEAD))
                throw new AssertionError("unexpected scheduling diagnostic");
            if (branch.assumptionsClosed || branch.proofContradiction || !branch.learnedChoices.isEmpty()
                    || branch.state != IntegerCountBranch.State.UNRESOLVED)
                throw new AssertionError("a candidate-only lease published a negative result");
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("leak " + b.reservedBytes());
        }
    }
}
