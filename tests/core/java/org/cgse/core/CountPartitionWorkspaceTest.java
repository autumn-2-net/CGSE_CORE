// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;

import static java.math.BigInteger.*;

/** A suspended, dead vector leaves many admissible complements, including a physical alternative. */
public final class CountPartitionWorkspaceTest {
    private static final class Pressure implements BooleanSupplier {
        IntegerCountBranch<String> owner;
        long held;
        boolean cancel, refuse, interrupted;

        @Override public boolean getAsBoolean() {
            if (owner == null || !owner.partitioned) return false;
            if (refuse) {
                refuse = false;
                held = owner.budget.availableBytes();
                owner.budget.reserve(held);
            }
            if (cancel && !owner.children.isEmpty()) interrupted = true;
            return interrupted;
        }
    }

    private static GraphRecipe<String> press(String id, Map<String, Long> products) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>("blank", 1)), products);
    }

    private static void covered(IntegerCountBranch<String> branch, BigInteger[] point, int expected) {
        int owners = 0;
        outer: for (var guards : branch.children) {
            for (var guard : guards) {
                BigInteger sum = ZERO;
                for (var term : guard.terms().entrySet())
                    sum = sum.add(term.getValue().multiply(point[term.getKey()]));
                if (sum.compareTo(guard.upper()) > 0) continue outer;
            }
            owners++;
        }
        if (owners != expected) throw new AssertionError("Sibling coverage " + owners + " vs " + expected);
    }

    private static void run(int count, boolean refuse, boolean cancel) {
        var rules = new ArrayList<GraphRecipe<String>>();
        rules.add(press("strip", Map.of("strip", 1L)));
        rules.add(new GraphRecipe<>("stamp", "stamp", List.of(new GraphRecipe.Slot<>("die", 1),
                new GraphRecipe.Slot<>("strip", 1), new GraphRecipe.Slot<>("flux", 1)),
                Map.of("die", 1L, "blank", 1L, "plate", 1L)));
        for (int i = 0; i < count; i++) rules.add(press("die" + i, Map.of("die", 1L)));
        rules.add(press("both", Map.of("strip", 1L, "die", 1L)));
        var stock = Map.of("blank", 1L, "flux", 1L);
        var pressure = new Pressure();
        var budget = new PlanningBudget(0, 2_000_000, 16L << 20, pressure, System::nanoTime);
        try (var model = RecipeCountModel.create(new GraphCompiler<>(rules), "plate", 1, stock, Map.of(),
                Set.of(), Set.of(), false, budget);
             var execution = CountExecution.deferred(model, budget);
             var branch = new IntegerCountBranch<>(model, execution, "plate", 1, stock, Map.of(), Set.of(),
                     false, false, budget, 0, List.of())) {
            branch.initialized = true;
            branch.counts = model.recipes.stream().map(r ->
                    Set.of("die0", "strip", "stamp").contains(r.id()) ? ONE : ZERO).toArray(BigInteger[]::new);
            branch.lower = model.recipes.stream().map(r -> r.id().equals("stamp") ? ONE : ZERO).toArray(BigInteger[]::new);
            branch.upper = model.recipes.stream().map(r -> ONE).toArray(BigInteger[]::new);
            if (model.recipes.size() != rules.size()) throw new AssertionError("Missing original columns");
            branch.scheduling = new CountSchedule<>(model, branch.counts, budget);
            pressure.owner = branch;
            pressure.refuse = refuse;
            pressure.cancel = cancel;
            try {
                CountFrontierChecks.finish(budget, 1, () -> {
                    branch.run(List.of(), List.of(), List.of(), null, () -> false);
                    return branch.partitioned || branch.state != IntegerCountBranch.State.OPEN;
                });
                if (cancel) throw new AssertionError("Missed cancellation");
            } catch (CancellationException expected) {
                if (!cancel || !pressure.interrupted) throw expected;
            } finally {
                pressure.owner = null;
                budget.release(pressure.held);
            }
            if (branch.cursorClosed || branch.proofContradiction || !branch.owesCoverage())
                throw new AssertionError("Unverified vector closed the branch");
            if (cancel || refuse) {
                if (!branch.children.isEmpty() || refuse && pressure.held == 0)
                    throw new AssertionError("Incomplete siblings escaped");
                if (refuse) {
                    while (branch.state == IntegerCountBranch.State.OPEN)
                        branch.run(List.of(), List.of(), List.of(), null, () -> false);
                    if (branch.cursorClosed || branch.assumptionsClosed || branch.state == IntegerCountBranch.State.DEAD)
                        throw new AssertionError("Declined complement counted as closed");
                }
                return;
            }
            if (branch.children.size() != count + 2) throw new AssertionError("Missing siblings " + branch.children.size() +
                    " state=" + branch.state + " " + budget.diagnostics());
            covered(branch, branch.counts, 0);
            // The press producing both parts followed by the stamp is physically executable.
            var good = model.recipes.stream().map(r ->
                    r.id().equals("both") || r.id().equals("stamp") ? ONE : ZERO).toArray(BigInteger[]::new);
            covered(branch, good, 1);
            for (int k = 0; k < branch.counts.length; k++) {
                if (branch.lower[k].equals(branch.upper[k])) continue;
                var changed = branch.counts.clone();
                changed[k] = ONE.subtract(changed[k]);
                covered(branch, changed, 1);
            }
            long before = budget.reservedBytes();
            branch.clearChildren();
            if (budget.reservedBytes() >= before) throw new AssertionError("Parked outbox retained guards");
        } finally {
            if (budget.reservedBytes() != 0) throw new AssertionError("Workspace leak");
        }
    }

    public static void main(String[] args) {
        run(3, false, false);
        run(73, false, false);
        run(73, true, false);
        run(73, false, true);
    }
}
