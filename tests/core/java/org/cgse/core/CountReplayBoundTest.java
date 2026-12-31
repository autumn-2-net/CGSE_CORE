// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import static java.math.BigInteger.*;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

/** A price may retire a physical replay. It cannot close an arithmetic branch. */
public final class CountReplayBoundTest {
    private static final String PRICE = "count_improvement";
    private enum Mode { EQUAL, OFF, CHEAPER, DEARER, INCOMPARABLE, SWITCH, CANCEL, LIMIT, FIRST }

    public static void main(String[] args) {
        for (var mode : Mode.values()) run(mode);
        objectives();
        System.out.println("CountReplayBoundTest PASS");
    }

    private static GraphRecipe<String> rule(String name, Map<String, Long> costs) {
        var slots = costs.entrySet().stream().map(e -> new GraphRecipe.Slot<>(e.getKey(), e.getValue())).toList();
        return new GraphRecipe<>(name, name, slots, Map.of("T", 1L));
    }

    private static PlanPreference<String> verified(GraphRecipe<String> recipe) {
        var plan = new GraphPlan<>("T", 1, false, new PlanStep.Batch(recipe.id(), 1), Map.of(recipe.id(), recipe),
                recipe.inputs(), Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        PlanVerifier.verify(plan);
        return PlanPreference.of(plan, SequenceSummary.recipe(recipe), ONE);
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private record Order(GraphPlan<String> plan, SummaryComputation.Fold<String> fold,
                         PlanPreference<String> price) {}

    private static Order order(Map<String, Long> products, boolean extraRun, boolean seed) {
        var slots = List.of(new GraphRecipe.Slot<>("R", 1));
        var finish = new GraphRecipe<>("final", "final", slots, products);
        var returned = new GraphRecipe<>("return", "return", slots, Map.of("R", 1L));
        PlanStep body = new PlanStep.Batch("final", 1);
        if (extraRun) body = new PlanStep.Sequence(List.of(new PlanStep.Batch("return", 1), body));
        var recipes = Map.of("final", finish, "return", returned);
        var plan = new GraphPlan<>("T", 1, false, body, recipes, Map.of("R", 1L),
                seed ? Map.of("R", 1L) : Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        PlanVerifier.verify(plan);
        var summary = SequenceSummary.of(body, recipes);
        var runs = plan.patternTimesExact().values().stream().reduce(ZERO, BigInteger::add);
        return new Order(plan, new SummaryComputation.Fold<>(summary, runs), PlanPreference.of(plan, summary, runs));
    }

    private static void objectives() {
        var b = new PlanningBudget(0, 10_000, 1L << 20, () -> false, System::nanoTime);
        var paid = Map.of("T", 1L);
        var returned = Map.of("T", 1L, "R", 1L);
        var orders = List.of(order(paid, false, false), order(paid, true, false),
                order(returned, false, false), order(returned, false, true),
                order(Map.of("T", 1L, "A", 1L), false, false),
                order(Map.of("T", 1L, "B", 1L), false, false));
        for (var saved : orders) for (var next : orders) {
            var bound = saved.price.new ReplayBound(next.fold, next.plan.seeds());
            CountFrontierChecks.finish(b, 1, () -> {
                bound.advance(b);
                return bound.complete();
            });
            // In these words the mandatory prefix is the exact opening.
            // A and B in the last pair are incomparable peak coordinates.
            check(bound.dominated() == (saved == next || saved.price.preferredTo(next.price)),
                    "price disagrees with independently verified order");
        }
        check(b.reservedBytes() == 0, "comparison leak");
    }

    private static void run(Mode mode) {
        int n = mode == Mode.EQUAL || mode == Mode.OFF ? 1031 : 9;
        var costs = new LinkedHashMap<String, Long>();
        for (int i = 0; i < n; i++) costs.put("r" + i, 1L);
        var saved = new LinkedHashMap<>(costs);
        var revised = new LinkedHashMap<>(costs);
        if (mode == Mode.DEARER || mode == Mode.INCOMPARABLE) costs.put("extra", 1L);
        if (mode == Mode.CHEAPER || mode == Mode.INCOMPARABLE) saved.put("other", 1L);
        if (mode == Mode.SWITCH) revised.put("r0", 2L);
        var candidate = rule("candidate", costs);
        var base = rule("saved", saved);
        var replacement = rule("changed", revised);
        var stock = new LinkedHashMap<>(costs);
        stock.putAll(saved);
        stock.putAll(revised);
        var before = mode == Mode.FIRST ? null : verified(base);
        var after = mode == Mode.SWITCH ? verified(replacement) : before;
        var compiler = new GraphCompiler<>(List.of(candidate, base, replacement));
        var cancel = new AtomicBoolean();
        var b = new PlanningBudget(0, 1_000_000, 1_000_000, 0, 64L << 20, cancel::get, System::nanoTime);
        if (mode == Mode.OFF) b.disableAlgorithms(Set.of(PRICE));
        b.enableAlgorithmMetrics();
        try (var m = RecipeCountModel.create(compiler, "T", 1, stock, Map.of(), Set.of(), Set.of(), true, b);
             var execution = CountExecution.deferred(m, b);
             var branch = new IntegerCountBranch<>(m, execution, "T", 1, stock, Map.of(),
                     Set.of(), false, true, b, 0, List.of())) {
            var vector = m.recipes.stream().map(r -> r == candidate ? ONE : ZERO).toArray(BigInteger[]::new);
            branch.compiledCandidate(vector, new PlanStep.Batch(candidate.id(), 1));
            int visits = 0;
            boolean stopped = false;
            while (branch.state == IntegerCountBranch.State.OPEN) {
                boolean folded = branch.replay.priceBasis() != null;
                if (folded && visits == 2) {
                    if (mode == Mode.CANCEL) cancel.set(true);
                    if (mode == Mode.LIMIT) b.charge(b.remainingWork());
                }
                var incumbent = visits < 2 ? before : after;
                long mark = b.threadTicks();
                try {
                    CountFrontierChecks.visit(b, 1, () -> {
                        branch.run(List.of(), List.of(), List.of(), incumbent, () -> false);
                        return true;
                    });
                } catch (CancellationException stop) {
                    if (mode != Mode.CANCEL) throw stop;
                    stopped = true;
                    break;
                }
                if (folded) {
                    visits++;
                    if (mode == Mode.EQUAL)
                        check(b.threadTicks() - mark == PlanningBudget.WORK_SCALE, "unbounded or idle comparison");
                }
            }
            check(!branch.assumptionsClosed && !branch.proofContradiction &&
                    branch.learnedChoices.isEmpty(), "cost escaped its replay");
            var usage = b.algorithmMetrics().algorithms().get(PRICE);
            if (mode == Mode.OFF || mode == Mode.FIRST) check(usage == null, "unsolicited pricing");
            else check(usage != null && usage.searchTicks() > 0, "uncharged pricing");
            switch (mode) {
                case EQUAL, DEARER -> {
                    check(branch.state == IntegerCountBranch.State.PRUNED && branch.plan == null, "lost dominance");
                    if (mode == Mode.EQUAL) check(visits == n + 1, "repeated fold traversal");
                }
                case CANCEL -> check(stopped && branch.plan == null, "cancellation turned into a result");
                case LIMIT -> check(branch.state == IntegerCountBranch.State.UNRESOLVED && branch.limit != null &&
                        branch.limit.limit() == PlanningBudget.Limit.SEARCH_LIMIT, "partial price used");
                default -> {
                    check(branch.state == IntegerCountBranch.State.FOUND, mode + " lost executable word");
                    PlanVerifier.verify(branch.plan);
                    if (mode == Mode.CHEAPER || mode == Mode.SWITCH)
                        check(branch.preference.preferredTo(after), mode + " better opening lost");
                    if (mode == Mode.INCOMPARABLE)
                        check(!branch.preference.preferredTo(after) && !after.preferredTo(branch.preference),
                                "unlike resources were compared");
                }
            }
        }
        check(b.reservedBytes() == 0, mode + " replay leak");
    }
}
