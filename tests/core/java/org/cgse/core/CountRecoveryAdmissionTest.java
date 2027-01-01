// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicLong;

/** Replay lifted results at the original boundary, including unfunded and interrupted trials. */
public final class CountRecoveryAdmissionTest {
    public static void main(String[] args) {
        for (int order = 0; order < 8; order++) {
            var recipes = chains(8, 32, 3, false);
            Collections.shuffle(recipes, new Random(9307 + order));
            check(recover(recipes, inventory(8, 2), Set.of(), false, Long.MAX_VALUE), "finite private chains missed");
            check(recover(recipes, inventory(8, Long.MAX_VALUE), Set.of(), false, Long.MAX_VALUE), "large finite domains missed");
            check(recover(recipes, inventory(8, 0), Set.of("F0"), false, Long.MAX_VALUE), "external supply missed");
            check(!recover(recipes, inventory(8, 2), Set.of(), true, Long.MAX_VALUE), "optional workspace refusal ignored");

            var compiler = new GraphCompiler<>(recipes);
            for (long available : new long[] {2, 0, 2}) {
                var budget = budget(() -> false);
                var plan = new GraphPlanner<>(compiler).plan("G", 1, inventory(8, available), true, true, budget);
                check(plan.status().executable() == (available != 0), "stock update changed the oracle: " + plan.status());
                if (plan.status().executable()) {
                    PlanVerifier.verify(plan);
                    PlanVerifier.verifyRuntimeInventory(plan);
                }
                check(budget.reservedBytes() == 0, "planning workspace leaked");
            }
        }
        check(recover(chains(1, 256, 1, false), inventory(1, 2), Set.of(), false, Long.MAX_VALUE), "single chain lost");
        check(!recover(chains(8, 32, 1, true), inventory(8, 2), Set.of(), false, Long.MAX_VALUE), "per-dispatch inputs contracted as ordinary seams");
        var exits = new ArrayList<GraphRecipe<String>>();
        exits.add(CountChainScheduleTest.recipe("start", Map.of("F0", 1L), Map.of("pending", 1L)));
        for (int i = 0; i < 37; i++)
            exits.add(CountChainScheduleTest.recipe("exit" + i, Map.of("pending",1L), Map.of("G",1L,"waste" + i,1L)));
        check(recover(exits, inventory(1, 1), Set.of(), false, Long.MAX_VALUE), "private fanout was skipped");
        cancellation();
        System.out.println("Recovery admission: finite domains, aliases, boundary byproducts, stock updates, long chains, configuration, memory and cancellation passed");
    }

    private static boolean recover(List<GraphRecipe<String>> recipes, Map<String, Long> stock,
                                   Set<String> external, boolean denyWorkspace, long cancelAfter) {
        var cut = new AtomicLong(Long.MAX_VALUE);
        var ref = new PlanningBudget[1];
        var budget = budget(() -> ref[0].searchWork() >= cut.get());
        ref[0] = budget;
        budget.enableAlgorithmMetrics();
        try (var model = RecipeCountModel.create(new GraphCompiler<>(recipes), "G", 1, stock, Map.of(), external, Set.of(), false, budget);
             var execution = CountExecution.deferred(model, budget);
             var branch = new IntegerCountBranch<>(model, execution, "G", 1, stock, Map.of(), external,
                     false, false, budget, 0, List.of())) {
            long retained = budget.reservedBytes();
            long pressure = denyWorkspace ? budget.availableBytes() : 0;
            budget.reserve(pressure);
            if (cancelAfter != Long.MAX_VALUE) cut.set(budget.searchWork() + cancelAfter);
            try (var recovery = new CountRecovery<>(branch)) {
                while (!recovery.step()) {}
                var plan = recovery.witness();
                if (plan == null) return false;
                check(budget.sourceOf(plan) != null, "lost count producer at lifted execution");
                var bindings = new LinkedHashMap<String, GraphRecipe<String>>();
                for (var recipe : recipes) bindings.put(recipe.id(), recipe);
                var proof = GraphFixtureRegression.summary(plan, bindings, new IdentityHashMap<>());
                for (var term : proof.need().entrySet()) if (!external.contains(term.getKey()))
                    check(term.getValue().compareTo(BigInteger.valueOf(stock.getOrDefault(term.getKey(), 0L))) <= 0, "unfunded macro");
                var delivered = proof.delta().get("G");
                check(delivered.signum() > 0, "delivery mismatch");
                if (!delivered.equals(BigInteger.ONE)) {
                    var b = budget(() -> false);
                    var result = new GraphPlanner<>(new GraphCompiler<>(recipes)).plan("G", 1, stock, true, true, b);
                    PlanVerifier.verify(result);
                    var precise = GraphFixtureRegression.summary(result.steps(), bindings, new IdentityHashMap<>());
                    check(BigInteger.ONE.equals(precise.delta().get("G")), "extra production in final delivery");
                    check(b.reservedBytes() == 0, "planning leak");
                }
                var waste = proof.delta().entrySet().stream().filter(e -> e.getKey().startsWith("waste"))
                        .map(Map.Entry::getValue).reduce(BigInteger.ZERO, BigInteger::add);
                check(waste.equals(delivered), "lost unmodeled boundary port");
                return true;
            } finally {
                budget.release(pressure);
                check(budget.reservedBytes() == retained, "recovery leaked");
            }
        } finally { check(budget.reservedBytes() == 0, "model lifetime leaked"); }
    }

    private static void cancellation() {
        var recipes = chains(8, 32, 3, false);
        for (long offset : new long[] {0, 300, 1600, 3300, 7000}) {
            try {
                recover(recipes, inventory(8, 2), Set.of(), false, offset);
                check(offset != 0, "pre-cancelled discovery ran");
            } catch (CancellationException expected) { /* checked cleanup on both sides of the workspace */ }
        }
    }

    private static List<GraphRecipe<String>> chains(int routes, int depth, int aliases, boolean configuration) {
        var recipes = new ArrayList<GraphRecipe<String>>();
        for (int route = 0; route < routes; route++) for (int stage = 0; stage < depth; stage++) {
            String from = stage == 0 ? "F" + route : "p" + route + "/" + (stage - 1);
            Map<String, Long> to = stage + 1 == depth ? Map.of("G", 1L, "waste" + route, 1L) : Map.of("p" + route + "/" + stage, 1L);
            for (int alias = 0; alias < aliases; alias++) {
                String id = route + "/" + stage + "/" + alias;
                recipes.add(new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(from, 1, 0, configuration)), to));
            }
        }
        return recipes;
    }

    private static Map<String, Long> inventory(int routes, long amount) {
        var result = new LinkedHashMap<String, Long>();
        for (int route = 0; route < routes; route++) if (amount != 0) result.put("F" + route, amount);
        return result;
    }

    private static PlanningBudget budget(java.util.function.BooleanSupplier cancelled) {
        return new PlanningBudget(0, 4_000_000, 128L << 20, cancelled, System::nanoTime);
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
