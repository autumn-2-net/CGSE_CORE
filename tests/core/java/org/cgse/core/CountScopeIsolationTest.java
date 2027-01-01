// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.function.LongSupplier;

/** Press and roll compete for the first blank. Stamp returns one too late.
 * A second blank, a stocked die or a smelter changes the feasible domain.
 * The optional independent lot block is solvable only as 6+10+15=31. */
public final class CountScopeIsolationTest {
    private static final Map<String, Long> LOW = Map.of("blank", 1L, "flux", 1L,
            "ore", 1L, "slag", 1L, "bulk", 31L, "cap6", 2L, "cap10", 2L, "cap15", 2L);

    private static GraphCompiler<String> mills(boolean smelt, boolean lots, boolean reverse, boolean setup) {
        var in = new ArrayList<GraphRecipe.Slot<String>>();
        for (String key : List.of("die", "strip", "flux")) in.add(new GraphRecipe.Slot<>(key, 1));
        if (setup) in.add(new GraphRecipe.Slot<>("setup", 1, 3, true, false));
        var rules = new ArrayList<GraphRecipe<String>>();
        rules.add(new GraphRecipe<>("press", "press", List.of(new GraphRecipe.Slot<>("blank", 1)), Map.of("die", 1L)));
        rules.add(new GraphRecipe<>("roll", "roll", List.of(new GraphRecipe.Slot<>("blank", 1)), Map.of("strip", 1L)));
        rules.add(new GraphRecipe<>("stamp", "stamp", in, smelt && !lots ?
                Map.of("die", 1L, "blank", 1L, "plate", 1L, "ore", 1L, "slag", 1L) :
                Map.of("die", 1L, "blank", 1L, "plate", 1L)));
        if (lots) for (int n : new int[] { 6, 10, 15 }) {
            String id = "lot" + n;
            rules.add(new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>("bulk", n),
                    new GraphRecipe.Slot<>("cap" + n, 1)), Map.of("batch", (long) n)));
        }
        if (smelt) rules.add(new GraphRecipe<>("smelt", "smelt", lots ?
                List.of(new GraphRecipe.Slot<>("ore", 1)) :
                List.of(new GraphRecipe.Slot<>("ore", 1), new GraphRecipe.Slot<>("slag", 1)), Map.of("blank", 1L)));
        if (reverse) Collections.reverse(rules);
        return new GraphCompiler<>(rules);
    }

    private static void check(boolean ok, String detail) { if (!ok) throw new AssertionError(detail); }
    private static Map<String, Long> reserve(boolean lots) {
        return lots ? Map.of("die", 1L, "batch", 31L) : Map.of("die", 1L);
    }

    // Expire a request on a clock read. Do not choose the interruption by
    // inspecting a call site, an algorithm or unpublished workspace.
    private static final class Clock implements LongSupplier {
        final int allowance;
        int calls;
        Clock(int allowance) { this.allowance = allowance; }
        @Override public long getAsLong() { return ++calls > allowance ? 2_000_000_000L : 1L; }
    }

    private static int order(GraphCompiler<String> compiler, boolean lots, Map<String, Long> stock,
                             Set<String> emitted, boolean sat, PlanChannel.Scope scope, int stop) {
        var clock = new Clock(stop);
        var b = new PlanningBudget(50, 1_000_000, 64L << 20, () -> false, clock);
        var channel = new PlanChannel<String>(1);
        Set<String> excluded = scope == PlanChannel.Scope.SUBSET && !sat ? Set.of("smelt") : Set.of();
        try (var search = new IntegerCountSearch<>(compiler, "plate", 1, stock, reserve(lots), emitted, excluded,
                false, false, b, 0)) {
            search.forward(channel, scope);
            try { while (!search.step()) {} }
            catch (PlanningBudget.Exhausted stopSignal) {
                if (clock.calls <= stop) throw stopSignal;
            }
            var negative = search.confirmedInfeasible();
            var plan = search.confirmedPlan();
            check(!negative || !sat && plan == null, "A failed multiset closed the full order");
            check(channel.latest().status().originalInfeasible() == (scope == PlanChannel.Scope.EXACT && negative),
                    "Local certificate escaped or completed certificate lost");
            if (plan != null) {
                check(sat && plan.status().executable() && plan.missingExact().isEmpty(), "Unfunded solution");
                PlanVerifier.verify(plan);
                PlanVerifier.verifyRuntimeInventory(plan);
                check(channel.latest().plan() != null, "Lost verified original-stock delivery");
                if (lots) for (int n : new int[] { 6, 10, 15 })
                    check(BigInteger.ONE.equals(plan.patternTimesExact().get("lot" + n)), "Incomplete restored tuple");
            }
            if (clock.calls <= stop)
                check(sat ? plan != null : negative, "Unresolved original order " + lots + " " + sat + " " + b.diagnostics());
        } catch (PlanningBudget.Exhausted stopSignal) {
            if (clock.calls <= stop) throw stopSignal;
        } finally { check(b.reservedBytes() == 0, "Order leak " + b.reservedBytes()); }
        return clock.calls;
    }

    private static void local(boolean restricted, boolean lots, boolean setup, boolean reverse) {
        var stock = new HashMap<>(LOW);
        if (setup) stock.put("setup", 1L);
        var b = new PlanningBudget(0, 1_000_000, () -> false);
        var compiler = mills(restricted, lots, reverse, setup);
        try (var model = RecipeCountModel.create(compiler, "plate", 1, stock, reserve(lots), Set.of(), Set.of(), false, b);
             var execution = CountExecution.deferred(model, b)) {
            var guards = new ArrayList<ExactLinearProgram.Constraint>();
            if (restricted) {
                int spare = 0;
                while (!model.recipes.get(spare).id().equals("smelt")) spare++;
                guards.add(new ExactLinearProgram.Constraint(Map.of(spare, BigInteger.ONE), BigInteger.ZERO));
            }
            try (var branch = new IntegerCountBranch<>(model, execution, "plate", 1, stock, reserve(lots), Set.of(),
                    false, false, b, 0, guards)) {
                if (!restricted) {
                    var counts = new BigInteger[model.recipes.size()];
                    Arrays.fill(counts, BigInteger.ONE);
                    branch.scheduledCandidate(new CountSchedule<>(model, counts, b));
                }
                BranchTurns.drive(branch);
                check(!branch.proofContradiction && branch.plan == null, "Subset closed original stock");
                if (restricted && !branch.assumptionsClosed)
                    check(branch.state == IntegerCountBranch.State.SPLIT && !branch.children.isEmpty(),
                            "Dropped guarded alternatives " + branch.state);
                if (!restricted) check(!branch.assumptionsClosed, "A proposal cannot close any partition");
                if (!restricted) check(branch.learnedChoices.isEmpty(), "Proposal published negative evidence");
            }
        } finally { check(b.reservedBytes() == 0, "Branch leak " + b.reservedBytes()); }
        if (restricted)
            order(compiler, lots, stock, Set.of(), false, PlanChannel.Scope.SUBSET, Integer.MAX_VALUE);
    }

    public static void main(String[] args) {
        var exact = PlanChannel.Scope.EXACT;
        for (boolean reverse : List.of(false, true)) for (boolean lots : List.of(false, true)) {
            local(true, lots, false, reverse);
            local(false, lots, false, reverse);
            if (!lots) local(false, false, true, reverse);
            for (boolean extra : List.of(true, false)) {
                var compiler = mills(extra, lots, reverse, false);
                int calls = order(compiler, lots, LOW, Set.of(), extra, exact, Integer.MAX_VALUE);
                for (int stop = 4; stop <= calls; stop += Math.max(1, calls / 19))
                    order(compiler, lots, LOW, Set.of(), extra, exact, stop);
                order(compiler, lots, LOW, Set.of(), extra, PlanChannel.Scope.SUBSET, Integer.MAX_VALUE);
                var funded = new HashMap<>(LOW);
                funded.put("blank", 2L);
                order(compiler, lots, funded, Set.of(), true, exact, Integer.MAX_VALUE);
                order(compiler, lots, LOW, Set.of("blank"), true, exact, Integer.MAX_VALUE);
                funded.put("blank", 1L);
                funded.put("die", 1L);
                order(compiler, lots, funded, Set.of(), true, exact, Integer.MAX_VALUE);
                order(compiler, lots, LOW, Set.of(), extra, exact, Integer.MAX_VALUE);
            }
        }
    }
}
