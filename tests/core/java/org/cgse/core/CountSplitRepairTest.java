// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.math.BigInteger.*;

/** A paid plan is tight at every active output. Only activating a
 * previously unused sibling can reduce its bill. */
public final class CountSplitRepairTest {
    private static final Map<String, Long> STOCK = Map.of("p", 1L, "q", 1L, "r", 1L);
    private record Result(int debit, long work, long peak) {}

    private static void check(boolean ok) {
        if (!ok) throw new AssertionError("stock split");
    }

    private static GraphRecipe<String> alternative(String name, Map<String, Long> outputs) {
        return new GraphRecipe<>(name, name, List.of(new GraphRecipe.Slot<>(name.substring(0, 1), 1)), outputs);
    }

    private static GraphPlan<String> incumbent(boolean both) {
        var recipes = new LinkedHashMap<String, GraphRecipe<String>>();
        for (var r : List.of(
                alternative("pA", Map.of("P", 1L, "A", 1L)),
                alternative("pB", Map.of("P", 1L, "B", 1L)),
                alternative("qA", Map.of("Q", 1L, "A", 1L)),
                alternative("qB", Map.of("Q", 1L, "B", 1L)),
                alternative("r0", Map.of("R", 1L)),
                alternative("r1", both ? Map.of("R", 1L, "A", 1L, "B", 1L) : Map.of("R", 1L, "A", 1L)),
                new GraphRecipe<>("finish", "finish", List.of(new GraphRecipe.Slot<>("P", 1),
                        new GraphRecipe.Slot<>("Q", 1), new GraphRecipe.Slot<>("R", 1),
                        new GraphRecipe.Slot<>("A", 2), new GraphRecipe.Slot<>("B", 2)), Map.of("T", 1L))))
            recipes.put(r.id(), r);
        var word = new PlanStep.Sequence(List.of(new PlanStep.Batch("pA", 2), new PlanStep.Batch("qB", 2),
                new PlanStep.Batch("r0", 1), new PlanStep.Batch("finish", 1)));
        var plan = new GraphPlan<>("T", 1, false, word, recipes, Map.of("p", TWO, "q", TWO, "r", ONE),
                Map.of(), Map.of("p", ONE, "q", ONE), GraphPlan.Result.MISSING_INPUT, 0, 0);
        PlanVerifier.verify(plan.fundedForVerification());
        return plan;
    }

    private static Result run(GraphPlan<String> plan, List<String> order, long cap, boolean enable,
                              ExecutorService pool, int cancelAt) throws Exception {
        var stop = new AtomicBoolean();
        var b = new PlanningBudget(0, 100000, cap, stop::get, System::nanoTime);
        var rows = new ArrayList<BalancedFlow.Material<String>>();
        for (String key : List.of("T", "A", "P", "R", "p", "r", "q", "B", "Q")) {
            var m = new BalancedFlow.Material<>(key);
            m.raw = plan.missingExact().containsKey(key);
            m.index = rows.size();
            for (int j = 0; j < order.size(); j++) {
                var r = plan.recipes().get(order.get(j));
                long net = r.outputs().getOrDefault(key, 0L) - r.inputs().getOrDefault(key, 0L);
                if (net != 0 || key.equals("q") && order.get(j).equals("r0"))
                    m.term(j, valueOf(net));
            }
            rows.add(m);
        }
        var before = PlanCountComputation.of(plan.steps());
        try (var descent = new CountBillDescent<>(rows, STOCK, ONE, order.size(), order::get, plan, b)) {
            if (enable) descent.priceRawInputs();
            for (int i = 1; ; i++) {
                if (i == cancelAt) stop.set(true);
                boolean done = pool == null || i % 2 == 0 ? descent.step() : pool.submit(descent::step).get();
                if (done) break;
            }
            check(cancelAt < 0);
            var count = descent.result();
            if (count == null) {
                check(enable && cap < (1 << 20));
                count = new BigInteger[order.size()];
                for (int i = 0; i < count.length; i++)
                    count[i] = plan.patternTimesExact().getOrDefault(order.get(i), ZERO);
            }
            var seen = new BitSet();
            for (int i = 0; i < descent.active(); i++) {
                int j = descent.column(i);
                check(!seen.get(j));
                seen.set(j);
            }
            // Replay in physical units, independent of the search balances.
            var word = new ArrayList<PlanStep>();
            for (int j = 0; j < order.size(); j++) {
                check(count[j].signum() >= 0);
                if (count[j].signum() == 0) continue;
                check(seen.get(j));
                if (!order.get(j).equals("finish"))
                    word.add(new PlanStep.Batch(order.get(j), count[j].longValueExact()));
            }
            check(count[order.indexOf("finish")].equals(ONE));
            word.add(new PlanStep.Batch("finish", 1));
            var required = PlanVerifier.initialExact(new PlanStep.Sequence(word), plan.recipes(), "T", 1, Map.of());
            int extra = 0;
            for (var e : required.entrySet()) {
                check(STOCK.containsKey(e.getKey()));
                var missing = e.getValue().subtract(valueOf(STOCK.get(e.getKey()))).max(ZERO);
                check(missing.compareTo(plan.missingExact().getOrDefault(e.getKey(), ZERO)) <= 0);
                extra += missing.intValueExact();
            }
            return new Result(extra, b.searchWork(), b.peakBytes());
        } catch (CancellationException failure) {
            check(cancelAt > 0 && stop.get());
            return null;
        } finally {
            check(b.reservedBytes() == 0 && before.equals(plan.patternTimesExact()));
            PlanVerifier.verify(plan.fundedForVerification());
        }
    }

    public static void main(String[] args) throws Exception {
        var pool = Executors.newSingleThreadExecutor();
        try {
            var rng = new Random(84898);
            for (boolean both : new boolean[] {false, true}) {
                var plan = incumbent(both);
                // Use the same count cache for the unlimited and tight memory runs.
                var counts = new PlanCountComputation(plan.steps());
                while (!counts.step(null)) {}
                plan.retainCounts(counts);
                var order = new ArrayList<>(plan.recipes().keySet());
                int best = 2;
                for (int seed = 0; seed < 20; seed++) {
                    Collections.shuffle(order, rng);
                    var paid = run(plan, order, 1 << 20, false, null, -1);
                    var trial = run(plan, order, 1 << 20, true, null, -1);
                    // Four units of A+B needed, at most two from free p,q
                    // and at most one (or two in the second case) from r.
                    check(paid.debit == 2 && trial.debit >= (both ? 0 : 1));
                    best = Math.min(best, trial.debit);
                    if (seed == 0) {
                        check(run(plan, order, 1 << 20, true, pool, -1).equals(trial));
                        check(run(plan, order, paid.peak, true, null, -1).debit == 2);
                        check(run(plan, order, 1 << 20, true, null, 10) == null);
                    }
                }
                check(best == (both ? 0 : 1));
            }
        } finally {
            pool.shutdownNow();
        }
    }
}
