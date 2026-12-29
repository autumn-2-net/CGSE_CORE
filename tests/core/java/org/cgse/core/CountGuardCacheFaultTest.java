// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.function.LongSupplier;

/** The material row shared with siblings is optional, the exact guarded LP proof is complete. */
public final class CountGuardCacheFaultTest {
    private static final class ErrorMarker extends Error {}
    private static final class Clock implements LongSupplier {
        final String mode;
        IntegerCountBranch<String> owner;
        boolean fired;
        Clock(String mode) { this.mode = mode; }
        @Override public long getAsLong() {
            if (!fired && owner != null && owner.linear != null && owner.linear.result() == ExactLinearProgram.Result.INFEASIBLE) {
                fired = true;
                switch (mode) {
                    case "fault" -> throw new IllegalStateException("clock unavailable for secondary material cache");
                    case "cancel" -> throw new CompletionException(new CancellationException());
                    case "fatal" -> throw new CompletionException(new ErrorMarker());
                    case "timeout" -> { return 2_000_001L; }
                }
            }
            return 1L;
        }
    }

    public static void main(String[] args) {
        for (String mode : args.length == 0 ? new String[]{"fault", "timeout", "cancel", "fatal", "control"} : args)
            run(mode);
    }

    private static ExactLinearProgram.Constraint atMostOne(int column) {
        return new ExactLinearProgram.Constraint(Map.of(column, BigInteger.ONE), BigInteger.ONE);
    }

    private static void run(String mode) {
        // x_i uses alternating 2 or 3 of v_i and one v_(i+1). Weighting the
        // five resource inequalities by (29,15,28,17,22) gives
        // 73 * sum(x_i) <= 9 * 111 < 73 * 14. The guard allows only one
        // direct production. Without that guard all 15 can be made directly.
        var direct = new GraphRecipe<>("raw", "raw", List.of(new GraphRecipe.Slot<>("raw", 1)), Map.of("part", 1L));
        var recipes = new ArrayList<GraphRecipe<String>>();
        recipes.add(direct);
        Map<String, Long> stock = new LinkedHashMap<>();
        stock.put("raw", 15L);
        for (int i = 0; i < 5; i++) {
            stock.put("v" + i, 9L);
            String id = "pair" + i;
            recipes.add(new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>("v" + i, 2 + i % 2),
                    new GraphRecipe.Slot<>("v" + ((i + 1) % 5), 1)), Map.of("part", 1L)));
        }
        var compiler = new GraphCompiler<>(recipes);
        var clock = new Clock(mode);
        var b = new PlanningBudget(1, 1_000_000, 1_000_000, 0, 64L << 20, () -> false, clock);
        b.start();
        try (var model = RecipeCountModel.create(compiler, "part", 15, stock, Map.of(), Set.of(), Set.of(), true, b);
             var execution = CountExecution.deferred(model, b);
             var branch = new IntegerCountBranch<>(model, execution, "part", 15, stock, Map.of(), Set.of(),
                     false, true, b, 1L, List.of(atMostOne(model.recipes.indexOf(direct))))) {
            var cap = atMostOne(model.recipes.indexOf(direct));
            clock.owner = branch;
            Throwable hard = null;
            try { BranchTurns.drive(branch); }
            catch (CompletionException wrapped) { hard = wrapped.getCause(); }
            catch (ErrorMarker | CancellationException termination) { hard = termination; }
            System.out.println(mode + " state=" + branch.state + " fired=" + clock.fired + " hard=" + hard +
                    " work=" + b.nodes() + " " + b.diagnostics());
            if (!clock.fired)
                throw new AssertionError("Failed to reach original guarded proof");
            if (hard instanceof CancellationException != mode.equals("cancel") ||
                    hard instanceof ErrorMarker != mode.equals("fatal")) throw new AssertionError("Swallowed cancellation or fatal failure");
            if (mode.equals("control") && branch.learnedMaterials.isEmpty())
                throw new AssertionError("missing guarded material feedback");
            if (hard == null && (branch.state!=IntegerCountBranch.State.DEAD || branch.proofContradiction ||
                    !branch.learnedChoices.contains(new CountConflict(List.of(cap)))))
                throw new AssertionError("Lost or over-promoted the guarded negative");
        }
        if (b.reservedBytes()!=0) throw new AssertionError("Leak "+b.reservedBytes());
    }
}
