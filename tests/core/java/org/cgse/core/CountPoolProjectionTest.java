// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

/** First and last firing cuts must include optional suppliers, even far from the component. */
public final class CountPoolProjectionTest {
    public static void main(String[] args) {
        for (int n : new int[]{2, 62, 400}) for (int order : new int[]{0, 1, 2}) disjoint(n, order);
        fractional();
        cancelled();
        System.out.println("Disjoint startup pools, implicit normalized cuts and deferred cancellation passed");
    }

    private static GraphRecipe<String> recipe(String id, Map<String, Long> in, Map<String, Long> out) {
        return new GraphRecipe<>(id, id, in.entrySet().stream()
                .map(t -> new GraphRecipe.Slot<>(t.getKey(), t.getValue())).toList(), out);
    }

    private static void disjoint(int n, int order) {
        // One token per pair cannot occupy both places. The net balance alone
        // is identical on both sides of use. Adding a feed makes it executable.
        var recipes = new ArrayList<GraphRecipe<String>>();
        var stock = new LinkedHashMap<String, Long>();
        long amount = order == 1 ? 1L << 62 : 1;
        for (int i = 0; i < n; i++) {
            String a = "a" + i, b = "b" + i, r = "r" + i;
            stock.put(a, amount);
            stock.put(r, amount);
            recipes.add(recipe("feed" + i, Map.of(r, amount), Map.of(b, amount)));
            recipes.add(recipe("use" + i, Map.of(a, amount, b, amount), Map.of(a, amount, b, amount, "goal", 1L)));
            recipes.add(recipe("ab" + i, Map.of(a, amount), Map.of(b, amount)));
            recipes.add(recipe("ba" + i, Map.of(b, amount), Map.of(a, amount)));
        }
        var balance = new HashMap<String, BigInteger>();
        stock.forEach((k, v) -> balance.put(k, BigInteger.valueOf(v)));
        for (var r : recipes) {
            r.inputs().forEach((k, v) -> check(balance.merge(k, BigInteger.valueOf(-v), BigInteger::add).signum() >= 0,
                    "Reference sequence overdraw at " + r.id()));
            r.outputs().forEach((k, v) -> balance.merge(k, BigInteger.valueOf(v), BigInteger::add));
        }
        check(balance.get("goal").intValueExact() == n, "Bad reference delivery");
        if (order == 1) Collections.reverse(recipes);
        if (order == 2) Collections.shuffle(recipes, new Random(1251));
        var budget = new PlanningBudget(0, 1_000_000, 64L << 20, () -> false, System::nanoTime);
        try (var model = RecipeCountModel.forShell(recipes, Map.of("goal", BigInteger.valueOf(n)), stock, Set.of(), budget);
             var execution = CountExecution.deferred(model, budget)) {
            var funded = new ExactRational[recipes.size()];
            Arrays.fill(funded, ExactRational.ONE);
            var dead = funded.clone();
            for (int i = 0; i < dead.length; i++) if (recipes.get(i).id().startsWith("feed")) dead[i] = ExactRational.ZERO;
            check(execution.violated(funded) == null, "Skipped an optional producer");
            check(execution.violated(dead) != null, "Missing startup cut");
            Set<String> guarded = new HashSet<>();
            for (var p : execution.proofs()) {
                check(!p.guard().violated(funded, budget), "Executable vector excluded");
                String id = recipes.get(p.recipe()).id();
                if (id.startsWith("use") && p.guard().violated(dead, budget)) guarded.add(id);
            }
            check(guarded.size() == n, "Only " + guarded.size() + " of " + n + " startup cuts found");
        }
        check(budget.reservedBytes() == 0, "Retained startup state");
    }

    private static void fractional() {
        // Excluding one's own growth changes the unit of the other sources.
        // Compare every lazy decision with independently normalized row tests.
        var recipes = List.of(
                recipe("a", Map.of("k", 3L), Map.of("k", 7L, "goal", 1L)),
                recipe("b", Map.of("k", 4L), Map.of("k", 10L)),
                recipe("c", Map.of("k", 1L), Map.of("k", 13L)),
                recipe("d", Map.of("k", 5L), Map.of("k", 1L)));
        var budget = new PlanningBudget(0, 2_000_000, 64L << 20, () -> false, System::nanoTime);
        try (var model = RecipeCountModel.forShell(recipes, Map.of("goal", BigInteger.ONE), Map.of("k", 1L),
                Set.of(), budget); var execution = new CountExecution<>(model, budget)) {
            var point = new ExactRational[recipes.size()];
            var guards = new ArrayList<CountGuard>();
            var gains = Map.of(0, BigInteger.valueOf(4), 1, BigInteger.valueOf(6), 2, BigInteger.valueOf(12));
            for (int i = 0; i < recipes.size(); i++) {
                var r = recipes.get(i);
                long in = r.inputs().get("k"), out = r.outputs().get("k");
                if (out > in && in == 1) continue;
                guards.add(CountExecution.firingGuard(i, BigInteger.valueOf(out - in),
                        BigInteger.valueOf(Math.min(in, out)), BigInteger.ONE, gains));
            }
            for (int mask = 0; mask < 4096; mask++) {
                for (int i = 0; i < point.length; i++)
                    point[i] = new ExactRational(BigInteger.valueOf((mask >> (3 * i)) & 7), BigInteger.valueOf(6));
                CountGuard expected = guards.stream().filter(g -> g.violated(point, budget)).findFirst().orElse(null);
                check(Objects.equals(expected, execution.violated(point)), "Incorrect rounding at point " + mask);
            }
        }
        check(budget.reservedBytes() == 0, "Retained normalized rows");
    }

    private static void cancelled() {
        var stop = new AtomicBoolean();
        var budget = new PlanningBudget(0, 1_000_000, 64L << 20, stop::get, System::nanoTime);
        var r = recipe("a", Map.of("k", 2L), Map.of("k", 4L, "goal", 1L));
        try (var model = RecipeCountModel.forShell(List.of(r), Map.of("goal", BigInteger.ONE), Map.of(), Set.of(), budget)) {
            long work = budget.threadWork(), held = budget.reservedBytes();
            try (var execution = CountExecution.deferred(model, budget)) {
                check(budget.threadWork() == work && budget.reservedBytes() == held, "Unused pools compiled eagerly");
                stop.set(true);
                execution.violated(new ExactRational[]{ExactRational.ONE});
                throw new AssertionError("Cancelled first query completed");
            } catch (CancellationException expected) {
                stop.set(false);
                check(budget.reservedBytes() == held, "Cancelled pool query leaked memory");
            }
        }
    }

    private static void check(boolean valid, String message) {
        if (!valid) throw new AssertionError(message);
    }
}
