// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.*;
import java.util.concurrent.CancellationException;

/** Check just the lower bound. Execution and feasibility have separate checks. */
public final class TerminalPriceProofTest {
    private static boolean proof(List<GraphRecipe<String>> all, Map<String, Long> stock,
                                 int amount, int reserve, int bill, Set<String> free,
                                 boolean cancel, long memory) {
        var request = new GraphPlan<>("T", amount, false, new PlanStep.Sequence(List.of()),
                Map.of(), Map.of(), Map.of(), Map.of("R", bill), GraphPlan.Result.MISSING_INPUT, 0, 0);
        var budget = new PlanningBudget(0, 50000, 50000, 8192, memory, () -> cancel, System::nanoTime, true);
        try (var bound = new TerminalPriceProof<>(new GraphCompiler<>(all), request, stock,
                Map.of("R", (long) reserve), free, budget)) {
            while (!bound.step()) {}
            return bound.minimum();
        } finally {
            if (budget.reservedBytes() != 0) throw new AssertionError("leaked price workspace");
        }
    }

    private static boolean test(List<GraphRecipe<String>> all, Map<String, Long> stock,
                                int amount, int reserve, int bill) {
        return proof(all, stock, amount, reserve, bill, Set.of(), false, 16L << 20);
    }

    private record Job(int cost, int back, int a, int b) {
        GraphRecipe<String> recipe(String id) {
            var out = new LinkedHashMap<String, Long>();
            if (a > 0) out.put("A", (long) a);
            if (b > 0) out.put("B", (long) b);
            if (back > 0) out.put("R", (long) back);
            return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>("R", cost)), out);
        }
    }

    private record State(int raw, int a, int b) {}

    // Every job strictly decreases R. Extra A and B are never consumed
    // except for one each on delivery, so cap them at the order amount.
    private static boolean replay(List<Job> jobs, int opening, int a, int b, int target, int reserve) {
        var queue = new ArrayDeque<State>();
        var seen = new HashSet<State>();
        queue.add(new State(opening, a, b));
        while (!queue.isEmpty()) {
            var state = queue.removeFirst();
            if (state.raw < reserve || !seen.add(state)) continue;
            if (state.a >= target && state.b >= target) return true;
            for (var j : jobs) if (state.raw >= j.cost)
                queue.add(new State(state.raw - j.cost + j.back, Math.min(state.a + j.a, target),
                        Math.min(state.b + j.b, target)));
        }
        return false;
    }

    private static void enumerate() {
        var rnd = new Random(99194);
        int proved = 0;
        for (int i = 0; i < 1024; i++) {
            int a = rnd.nextInt(3), b = rnd.nextInt(3), raw = rnd.nextInt(8), reserve = rnd.nextInt(4);
            var stock = Map.of("R", (long) raw, "A", (long) a, "B", (long) b);
            int target = 1 + rnd.nextInt(4);
            var jobs = new ArrayList<Job>();
            var recipes = new ArrayList<GraphRecipe<String>>();
            recipes.add(new GraphRecipe<>("end", "end", List.of(new GraphRecipe.Slot<>("A", 1),
                    new GraphRecipe.Slot<>("B", 1)), Map.of("T", 1L)));
            int n = 2 + rnd.nextInt(4);
            for (int j = 0; j < n; j++) {
                int back = rnd.nextInt(4);
                int extra = j < 2 ? 0 : rnd.nextInt(3);
                var job = new Job(back + 1 + rnd.nextInt(3), back,
                        j == 1 ? 0 : 1 + rnd.nextInt(2), j == 1 ? 1 + rnd.nextInt(2) : extra);
                jobs.add(job);
                recipes.add(job.recipe("j" + j));
            }
            Collections.shuffle(recipes, rnd);
            int bill = 0;
            while (!replay(jobs, raw + bill, a, b, target, reserve)) bill++;
            if (test(recipes, stock, target, reserve, bill + 1))
                throw new AssertionError(i + " proved a larger bill than " + bill + " with " + jobs);
            if (bill > 0 && test(recipes, stock, target, reserve, bill)) proved++;
        }
        if (proved == 0) throw new AssertionError("never certified any price");
        System.out.println("1024 physical optima checked, tight prices=" + proved);
    }

    private static void guards() {
        var stock = Map.of("R", 1L);
        var base = new GraphRecipe<>("main", "main", List.of(new GraphRecipe.Slot<>("R", 5)),
                Map.of("T", 1L, "R", 3L));
        if (!test(List.of(base), stock, 3, 0, 8) || test(List.of(base), stock, 3, 0, 9) ||
                test(List.of(base), stock, 3, 4, 10))
            throw new AssertionError("opening and explicit final quantity");
        var sink = new GraphRecipe<>("sink", "sink", List.of(new GraphRecipe.Slot<>("R", 1)), Map.of("Z", 1L));
        var cheaper = new GraphRecipe<>("other", "other", List.of(new GraphRecipe.Slot<>("R", 1)), Map.of("T", 1L));
        var supplier = new GraphRecipe<>("inc", "inc", List.of(new GraphRecipe.Slot<>("A", 1)), Map.of("R", 1L));
        var perPush = new GraphRecipe<>("cfg", "cfg", List.of(new GraphRecipe.Slot<>("R", 1, 0, true)), Map.of("T", 1L));
        var reusable = new GraphRecipe<>("read", "read", List.of(new GraphRecipe.Slot<>("R", 1, 0, true, true)),
                Map.of("R", 1L, "T", 1L));
        for (var other : List.of(sink, cheaper, supplier, perPush, reusable))
            if (test(List.of(base, other), stock, 3, 0, 8)) throw new AssertionError(other.id());
        if (proof(List.of(base), stock, 3, 0, 8, Set.of("R"), false, 1L << 20) ||
                proof(List.of(base), stock, 3, 0, 8, Set.of(), false, 128))
            throw new AssertionError("free or memory");
        try {
            proof(List.of(base), stock, 3, 0, 8, Set.of(), true, 1L << 20);
            throw new AssertionError("ignored cancellation");
        } catch (CancellationException expected) {}
    }

    private static long boundary(long limit, boolean sliced) {
        var request = new GraphPlan<>("T", 3, false, new PlanStep.Sequence(List.of()),
                Map.of(), Map.of(), Map.of(), Map.of("R", 8L), GraphPlan.Result.MISSING_INPUT, 0, 0);
        var base = new GraphRecipe<>("main", "main", List.of(new GraphRecipe.Slot<>("R", 5)),
                Map.of("T", 1L, "R", 3L));
        var b = new PlanningBudget(0, limit, 16L << 20, () -> false, System::nanoTime);
        try (var price = new TerminalPriceProof<>(new GraphCompiler<>(List.of(base)), request,
                Map.of("R", 1L), Map.of(), Set.of(), b)) {
            try {
                if (sliced) while (!CountFrontierChecks.visit(b, 1, price::step)) {}
                else while (!price.step()) {}
            } catch (PlanningBudget.Exhausted stop) {
                if (price.minimum()) throw new AssertionError("Unpaid terminal price");
                throw stop;
            }
            if (!price.minimum()) throw new AssertionError("Incomplete at paid boundary");
            return b.searchWork();
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("Price lease leaked");
        }
    }

    public static void main(String[] args) {
        long paid = boundary(100_000, false);
        if (boundary(paid, true) != paid) throw new AssertionError("Revisited terminal price");
        try {
            boundary(paid - 1, true);
            throw new AssertionError("Ignored global cutoff");
        } catch (PlanningBudget.Exhausted stop) {
            if (stop.limit() != PlanningBudget.Limit.SEARCH_LIMIT) throw stop;
        }
        enumerate();
        guards();
        System.out.println("TerminalPriceProofTest PASS");
    }
}
