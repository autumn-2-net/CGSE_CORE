// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
// Maintained from ScheduleReview-25b7c2c87daa. The original is archived in probes/java.
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Independent breadth-first reachability over remaining multiplicities. */
public final class ScheduleReview {
    private static GraphRecipe<String> recipe(String id, Map<String, Long> in, Map<String, Long> out) {
        return new GraphRecipe<>(id, id, in.entrySet().stream()
                .map(e -> new GraphRecipe.Slot<>(e.getKey(), e.getValue())).toList(), out);
    }

    private static boolean possible(List<GraphRecipe<String>> recipes, int[] counts, Map<String, Long> stock) {
        var pending = new ArrayDeque<List<Integer>>();
        var seen = new HashSet<List<Integer>>();
        var initial = Arrays.stream(counts).boxed().toList();
        pending.add(initial);
        seen.add(initial);
        while (!pending.isEmpty()) {
            var left = pending.remove();
            if (left.stream().allMatch(n -> n == 0)) return true;
            var held = new HashMap<>(stock);
            for (int i = 0; i < counts.length; i++) {
                long used = counts[i] - left.get(i);
                recipes.get(i).inputs().forEach((k, v) -> held.merge(k, -used * v, Long::sum));
                recipes.get(i).outputs().forEach((k, v) -> held.merge(k, used * v, Long::sum));
            }
            for (int i = 0; i < counts.length; i++) {
                if (left.get(i) == 0 || recipes.get(i).inputs().entrySet().stream()
                        .anyMatch(e -> held.getOrDefault(e.getKey(), 0L) < e.getValue())) continue;
                var next = new ArrayList<>(left);
                next.set(i, next.get(i) - 1);
                if (seen.add(next)) pending.add(next);
            }
        }
        return false;
    }

    // Also used by the archived ThreadReview and the maintained SupportReview.
    static void replay(PlanStep step, Map<String, GraphRecipe<String>> recipes, Map<String, BigInteger> held) {
        replay(step, recipes, held, new HashMap<>());
    }

    private static void replay(PlanStep step, Map<String, GraphRecipe<String>> recipes,
                               Map<String, BigInteger> held, Map<String, Long> fired) {
        if (step instanceof PlanStep.Sequence seq) {
            for (var child : seq.children()) replay(child, recipes, held, fired);
        } else if (step instanceof PlanStep.Repeat repeat) {
            for (long i = 0; i < repeat.times(); i++) replay(repeat.body(), recipes, held, fired);
        } else {
            var batch = (PlanStep.Batch) step;
            var rule = recipes.get(batch.recipe());
            fired.merge(batch.recipe(), batch.runs(), Math::addExact);
            for (long i = 0; i < batch.runs(); i++) {
                rule.inputs().forEach((k, n) -> {
                    if (held.merge(k, BigInteger.valueOf(-n), BigInteger::add).signum() < 0)
                        throw new AssertionError("Invalid prefix at " + k);
                });
                rule.outputs().forEach((k, n) -> held.merge(k, BigInteger.valueOf(n), BigInteger::add));
            }
        }
    }

    private static boolean exact(List<GraphRecipe<String>> recipes, int[] counts, Map<String, Long> stock) {
        var budget = new PlanningBudget(10000, 2_000_000, 128L << 20, () -> false, System::nanoTime);
        var all = new ArrayList<>(recipes);
        Set<String> keys = new HashSet<>();
        for (var r : recipes) {
            keys.addAll(r.inputs().keySet());
            keys.addAll(r.outputs().keySet());
        }
        for (var key : keys) all.add(recipe("dummy_" + key, Map.of(key, 1L), Map.of(key, 1L)));
        var amounts = new BigInteger[all.size()];
        Arrays.fill(amounts, BigInteger.ZERO);
        for (int i = 0; i < counts.length; i++) amounts[i] = BigInteger.valueOf(counts[i]);
        try (var model = RecipeCountModel.forShell(all, Map.of(), stock, Set.of(), budget);
             var schedule = new CountSchedule<>(model, amounts, budget)) {
            while (!schedule.step()) {}
            if (schedule.result() == CountSchedule.Result.DEAD) return false;
            if (schedule.result() != CountSchedule.Result.WITNESS) throw new AssertionError("Small exact cutoff");
            var map = new HashMap<String, GraphRecipe<String>>();
            all.forEach(r -> map.put(r.id(), r));
            var held = new HashMap<String, BigInteger>();
            var fired = new HashMap<String, Long>();
            stock.forEach((key, n) -> held.put(key, BigInteger.valueOf(n)));
            replay(schedule.witness(), map, held, fired);
            for (int i = 0; i < amounts.length; i++)
                if (fired.getOrDefault(all.get(i).id(), 0L) != amounts[i].longValueExact())
                    throw new AssertionError("Wrong multiplicity of " + all.get(i).id());
            return true;
        } finally {
            if (budget.reservedBytes() != 0) throw new AssertionError("Schedule memory leak");
        }
    }

    public static void main(String[] args) {
        Random r = new Random(192926);
        int pass = 0;
        for (int t = 0; t < 600; t++) {
            int n = 2 + r.nextInt(5);
            var recipes = new ArrayList<GraphRecipe<String>>();
            int[] counts = new int[n];
            Map<String, Long> stock = new LinkedHashMap<>();
            for (int k = 0; k < 4; k++) stock.put("m" + k, (long) r.nextInt(4));
            for (int i = 0; i < n; i++) {
                Map<String, Long> in = new LinkedHashMap<>(), out = new LinkedHashMap<>();
                for (int k = 0; k < 4; k++) {
                    long a = r.nextInt(3), b = r.nextInt(3);
                    if (a > 0) in.put("m" + k, a);
                    if (b > 0) out.put("m" + k, b);
                }
                if (out.isEmpty()) out.put("m0", 1L);
                recipes.add(recipe("r" + i, in, out));
                counts[i] = 1 + r.nextInt(3);
            }
            boolean possible = possible(recipes, counts, stock);
            if (exact(recipes, counts, stock) != possible) throw new AssertionError("Multiset oracle " + t);
            if (possible) pass++;
        }
        List<GraphRecipe<String>> recipes = new ArrayList<>();
        Map<String, Long> stock = new HashMap<>();
        int[] counts = new int[32];
        Arrays.fill(counts, 1);
        for (int i = 0; i < 16; i++) {
            stock.put("a" + i, 1L);
            recipes.add(recipe("out" + i, Map.of("a" + i, 1L), Map.of("b" + i, 1L)));
            recipes.add(recipe("back" + i, Map.of("b" + i, 1L), Map.of("a" + i, 1L)));
        }
        if (!exact(recipes, counts, stock)) throw new AssertionError("Independent component expansion");
        recipes = List.of(recipe("take", Map.of("C", 1L), Map.of("A", 1L)),
                recipe("restore", Map.of("A", 1L), Map.of("C", 1L)),
                recipe("consume", Map.of("C", 1L), Map.of("B", 1L)));
        if (!exact(recipes, new int[] {1, 1, 1}, Map.of("C", 1L)))
            throw new AssertionError("Shared catalyst lost");
        System.out.println("600 exhaustive multiset schedules, " + pass + " feasible, 16 cycles and shared catalyst");
    }
}
