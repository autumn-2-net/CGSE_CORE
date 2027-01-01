// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** In a unit ring every vertex must be covered exactly once. The two
 * neighboring outcomes of a binary edge exhaust the domain. A whole
 * order may be rejected only for odd rings. */
public final class CountSplitStopTest {
    private final GraphCompiler<String> compiler;
    private final Map<String, Long> stock = new LinkedHashMap<>(), goals = new LinkedHashMap<>();
    private final boolean possible;

    private CountSplitStopTest(int length, boolean reversed) {
        possible = length % 2 == 0;
        var rules = new ArrayList<GraphRecipe<String>>();
        for (int i = 0; i < length; i++) {
            int j = (i + 1) % length;
            stock.put("r" + i, 1L);
            if (i != 0) goals.put("p" + i, 1L);
            rules.add(new GraphRecipe<>("make" + i, "make" + i, List.of(
                    new GraphRecipe.Slot<>("r" + i, 1), new GraphRecipe.Slot<>("r" + j, 1)),
                    Map.of("p" + i, 1L, "p" + j, 1L)));
        }
        if (reversed) Collections.reverse(rules);
        compiler = new GraphCompiler<>(rules);
    }

    private static void check(boolean condition, String detail) {
        if (!condition) throw new AssertionError(detail);
    }

    private void split(boolean left) {
        var b = new PlanningBudget(0, 1_000_000, () -> false);
        try (var model = RecipeCountModel.create(compiler, "p0", 1, stock, goals, Set.of(), Set.of(), true, b);
             var execution = CountExecution.deferred(model, b)) {
            int x = 0;
            while (!model.recipes.get(x).id().equals("make0")) x++;
            var guard = new ExactLinearProgram.Constraint(Map.of(x,
                    left ? BigInteger.ONE : BigInteger.ONE.negate()), left ? BigInteger.ZERO : BigInteger.ONE.negate());
            try (var branch = new IntegerCountBranch<>(model, execution, "p0", 1, stock, goals, Set.of(),
                    false, true, b, 0, List.of(guard))) {
                BranchTurns.drive(branch);
                check(!branch.proofContradiction, "Guarded contradiction became an original-domain proof");
                check(branch.assumptionsClosed != possible, "Incorrect complementary bound");
                if (possible) {
                    var word = Objects.requireNonNull(branch.plan);
                    PlanVerifier.verify(word);
                    check(word.patternTimesExact().getOrDefault("make0", BigInteger.ZERO)
                            .equals(left ? BigInteger.ZERO : BigInteger.ONE), "Escaped the child bound");
                }
            }
        } finally { check(b.reservedBytes() == 0, "Split workspace leak"); }
    }

    private long original(long work, long memory, boolean complete) {
        var b = new PlanningBudget(0, work, memory, () -> false, System::nanoTime);
        var channel = new PlanChannel<String>(1);
        try (var search = new IntegerCountSearch<>(compiler, "p0", 1, stock, goals, Set.of(), Set.of(),
                false, true, b, 0)) {
            search.forward(channel, PlanChannel.Scope.EXACT);
            try {
                while (!search.step()) check(!possible || !channel.latest().status().originalInfeasible(), "Premature negative");
            } catch (PlanningBudget.Exhausted stop) {
                if (complete) throw stop;
            }
            var plan = search.confirmedPlan();
            if (plan != null) {
                check(possible, "Odd ring accepted");
                PlanVerifier.verify(plan);
                PlanVerifier.verifyRuntimeInventory(plan);
                check(channel.latest().plan() != null, "Lost published plan at boundary");
            }
            check(!search.confirmedInfeasible() || !possible, "Even ring rejected");
            check(channel.latest().status().originalInfeasible() == search.confirmedInfeasible(), "Lost closure");
            if (complete) check(possible ? plan != null : search.confirmedInfeasible(), "Unresolved unrestricted ring");
        } catch (PlanningBudget.Exhausted stop) {
            if (complete) throw stop;
            check(!possible || !channel.latest().status().originalInfeasible(), "Admission failure became proof");
        } finally { check(b.reservedBytes() == 0, "Owner workspace leak"); }
        return b.searchWork();
    }

    public static void main(String[] args) {
        for (boolean reverse : List.of(false, true)) for (int n : new int[]{3, 4, 7, 8}) {
            var ring = new CountSplitStopTest(n, reverse);
            ring.split(true);
            ring.split(false);
            long memory = 64L << 20;
            long cost = ring.original(1_000_000, memory, true);
            for (long at = 1; at < cost; at *= 2) ring.original(at, memory, false);
            for (long at = Math.max(1, cost - 4); at <= cost + 1; at++) ring.original(at, memory, false);
            for (long room : new long[]{1024, 8192, 65536}) ring.original(1_000_000, room, false);
        }
    }
}
