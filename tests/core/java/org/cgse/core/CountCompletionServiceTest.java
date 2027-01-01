// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;

/** An interrupted allocation must retain its progress across outer worker handoffs. */
public final class CountCompletionServiceTest {
    private record Model(List<ExactLinearProgram.Constraint> rows, BigInteger[] low, BigInteger[] high,
                         BigInteger[] witness) {}

    public static void main(String[] args) throws Exception {
        handoff(false);
        handoff(true);
        System.out.println("Structural completion, worker transfer, cancellation and primitive replay passed");
    }

    private static void handoff(boolean cancel) throws Exception {
        var input = model();
        var embedded = new CountModelReplay.Embedding(input.rows, input.low, input.high);
        var budget = budget();
        var worker = Executors.newSingleThreadExecutor();
        try (var search = new IntegerCountSearch<>(new GraphCompiler<>(embedded.recipes), "target", 1,
                embedded.stock, Map.of(), Set.of(), Set.of(), false, true, budget, System.nanoTime())) {
            var queue = new AnytimeQueue(budget);
            queue.add(search);
            Callable<Boolean> advance = () -> {
                try (var turn = queue.select().begin()) {
                    do {
                        if (search.step()) return true;
                    } while (!turn.yielded());
                    return false;
                }
            };
            check(!advance.call(), "Missing interruptible work");
            long work = budget.nodes();
            boolean finished = worker.submit(advance).get();
            check(budget.nodes() >= work && !search.infeasible(), "Transfer refunded work or invalidated domain");
            if (cancel) {
                check(!finished, "Cancellation was not exercised");
                budget.cancel();
                try { advance.call(); throw new AssertionError("Ignored cancellation"); }
                catch (CancellationException expected) { }
            } else {
                while (!finished) finished = advance.call();
                var plan = search.confirmedPlan();
                check(plan != null && plan.status().executable(), "Continued structural search lost its executable witness");
                var primitives = new HashMap<String, GraphRecipe<String>>();
                embedded.recipes.forEach(recipe -> primitives.put(recipe.id(), recipe));
                var summary = GraphFixtureRegression.summary(plan.steps(), primitives, new IdentityHashMap<>());
                for (var need : summary.need().entrySet()) check(need.getValue().compareTo(
                        BigInteger.valueOf(embedded.stock.getOrDefault(need.getKey(), 0L))) <= 0, "Unfunded primitive prefix");
                check(summary.delta().getOrDefault("target", BigInteger.ZERO).signum() > 0, "Missing target delivery");
                var counts = new BigInteger[input.low.length];
                for (int i = 0; i < counts.length; i++) counts[i] = input.low[i].add(
                        plan.patternTimesExact().getOrDefault("var" + i, BigInteger.ZERO));
                check(valid(input, counts), "Restored count witness violated original rows");
                check(budget.nodes() < 4_000_000, "Structural handoff repeated expensive startup");
            }
        } finally { worker.shutdownNow(); }
        check(budget.reservedBytes() == 0, "Outer completion handoff leaked memory");
    }

    private static Model model() {
        int groups = 22, bins = 3;
        var random = new Random(920176);
        var low = new BigInteger[groups * bins]; var high = low.clone(); var witness = low.clone();
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        for (int g = 0; g < groups; g++) {
            int capacity = 1 + random.nextInt(3), left = capacity;
            var terms = new TreeMap<Integer, BigInteger>();
            for (int b = 0; b < bins; b++) {
                int id = g * bins + b;
                low[id] = BigInteger.valueOf((g + b) % 5 - 2);
                high[id] = low[id].add(BigInteger.valueOf(capacity));
                int units = b == bins - 1 ? left : random.nextInt(left + 1); left -= units;
                witness[id] = low[id].add(BigInteger.valueOf(units));
                terms.put(id, BigInteger.ONE);
            }
            rows.add(new ExactLinearProgram.Constraint(terms, activity(terms, witness)));
        }
        for (int d = 0; d < 2; d++) {
            var weight = new int[groups]; for (int g = 0; g < groups; g++) weight[g] = 1 + random.nextInt(997);
            for (int b = 0; b < bins; b++) {
                var terms = new TreeMap<Integer, BigInteger>();
                for (int g = 0; g < groups; g++) terms.put(g * bins + b, BigInteger.valueOf(-weight[g]));
                rows.add(new ExactLinearProgram.Constraint(terms, activity(terms, witness)));
            }
        }
        var model = new Model(rows, low, high, witness);
        check(valid(model, witness), "Invalid constructive oracle");
        return model;
    }
    private static BigInteger activity(Map<Integer, BigInteger> terms, BigInteger[] point) {
        var sum = BigInteger.ZERO;
        for (var term : terms.entrySet()) sum = sum.add(term.getValue().multiply(point[term.getKey()]));
        return sum;
    }
    private static boolean valid(Model model, BigInteger[] point) {
        for (int i = 0; i < point.length; i++) if (point[i].compareTo(model.low[i]) < 0 || point[i].compareTo(model.high[i]) > 0) return false;
        for (var row : model.rows) if (activity(row.terms(), point).compareTo(row.upper()) > 0) return false;
        return true;
    }
    private static PlanningBudget budget() { return new PlanningBudget(0, 16_000_000, 128L << 20, () -> false, System::nanoTime); }
    private static void check(boolean value, String detail) { if (!value) throw new AssertionError(detail); }
}
