// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.CancellationException;

/** The graph coordinator may prepare explanation rows before the tree
 * starts, or between two tree visits. Only that exact order may use them. */
public final class CountOrderModelTest {
    private static final CapturedBounds.Order<String> ORDER =
            new CapturedBounds.Order<>("T", 1, Map.of("p0", 1L), Set.of(), Map.of(), true);

    public static void main(String[] args) {
        long direct = run(0);
        for (int mode = 1; mode <= 3; mode++)
            check(run(mode) == direct, "A second owner compiled or priced the same matrix");
        interrupted(false);
        interrupted(true);
        distinct();
    }

    private static GraphCompiler<String> graph() {
        var recipes = new ArrayList<GraphRecipe<String>>();
        for (int i = 0; i < 40; i++)
            recipes.add(new GraphRecipe<>("r"+i, "r"+i, List.of(new GraphRecipe.Slot<>("p"+i, 1)),
                    Map.of(i == 39 ? "T" : "p"+(i+1), 1L)));
        return new GraphCompiler<>(recipes);
    }

    private static PlanningBudget budget() {
        return new PlanningBudget(0, 8192, 8192, 0, 1L << 20, () -> false, System::nanoTime);
    }

    private static long run(int mode) {
        var b = budget();
        try (var proofs = new OrderProofs<String>(null, b);
             var model = new CountOrderModel<>(graph(), ORDER, b, proofs)) {
            if (mode == 1) CountFrontierChecks.finish(b, 1, model::step);
            if (mode == 2) {
                try (var retired = IntegerCountSearch.forOrder(model, false, 0)) {
                    check(!CountFrontierChecks.visit(b, 1, retired::prepare), "Unexpected complete admission");
                }
                check(proofs.model == null && b.reservedBytes() > 0, "Lost coordinator state");
            }
            try (var search = IntegerCountSearch.forOrder(model, false, 0)) {
                if (mode == 3) {
                    while (!CountFrontierChecks.visit(b, 1, search::prepare)) {
                        if (!CountFrontierChecks.visit(b, 1, model::step))
                            check(proofs.model == null, "Incomplete proof escaped");
                    }
                } else CountFrontierChecks.finish(b, 1, search::prepare);
                check(search.admitted() && model.model() == proofs.model && model.model() != null, "No shared matrix");
            }
            long paid = b.threadTicks();
            check(model.step() && b.threadTicks() == paid && b.reservedBytes() > 0, "Premature release or duplicate work");
        }
        check(b.reservedBytes() == 0, "Owner leaked rows");
        return b.threadTicks();
    }

    private static void interrupted(boolean cancel) {
        var b = budget();
        try (var proofs = new OrderProofs<String>(null, b);
             var model = new CountOrderModel<>(graph(), ORDER, b, proofs)) {
            check(!CountFrontierChecks.visit(b, 1, model::step), "Missing partial closure");
            long spare = cancel ? 0 : b.availableBytes();
            b.reserve(spare);
            if (cancel) b.cancel();
            try {
                CountFrontierChecks.finish(b, 1, model::step);
                check(!cancel && !model.canRetry() && model.model() == null, "Memory decline reused");
            } catch (CancellationException expected) { check(cancel, "Unexpected cancellation"); }
            finally { b.release(spare); }
            check(proofs.model == null && (cancel || model.canRetry()), "Partial rows or lost wakeup");
        }
        check(b.reservedBytes() == 0, "Partial owner leaked");
    }

    private static void distinct() {
        var b = budget();
        var graph = graph();
        var other = RecipeCountModel.forProofs(graph, "T", 2, Map.of(), Map.of(), Set.of(), Set.of(), true, b);
        try (var proofs = new OrderProofs<>(other, b);
             var model = new CountOrderModel<>(graph, ORDER, b, proofs)) {
            proofs.publish(other, List.of(new CountConflict(List.of())));
            try (var tree = IntegerCountSearch.forOrder(model, false, 0)) {
                while (!tree.step()) {}
                check(model.model() != other && proofs.model == other && !tree.infeasible() &&
                        tree.result() != null, "Different quantity or stock attached");
                PlanVerifier.verify(tree.result());
            }
        }
        check(b.reservedBytes() == 0, "Distinct rows leaked");
    }

    private static void check(boolean value, String message) { if (!value) throw new AssertionError(message); }
}
