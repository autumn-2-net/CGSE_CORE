// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import org.cgse.core.CapturedRecipe.*;

/** Exact equal-unit oracle: four A plus three B and two C require nine units. */
public final class DualModeRefillTest {
    private static int failures, lost, checked, requests;

    private static GraphRecipe<String> make(String id, String out, String in) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(in, 1)), Map.of(out, 1L));
    }

    private static List<GraphRecipe<String>> recipes(int d, int b, int c, boolean reverse) {
        var goal = new GraphRecipe<>("goal", "goal", List.of(new GraphRecipe.Slot<>("A", d),
                new GraphRecipe.Slot<>("B", b), new GraphRecipe.Slot<>("C", c)), Map.of("P", 1L));
        var first = make("b2a", "A", "B");
        var second = make("c2a", "A", "C");
        return reverse ? List.of(goal, second, first) : List.of(goal, first, second);
    }

    private static CapturedCatalog.Entry<String> capture(GraphRecipe<String> recipe) {
        var inputs = recipe.slots().stream().map(s -> new Input<>(1L,
                List.of(new Candidate<>(new Amount<>(s.key(), s.amount()), null, false)))).toList();
        var outputs = recipe.outputs().entrySet().stream().map(e -> new Amount<>(e.getKey(), e.getValue())).toList();
        return new CapturedCatalog.Entry<>(recipe.id(), recipe.binding(), new CapturedRecipe<>(inputs, outputs, false, false));
    }

    private static PlanningBudget budget(boolean next) {
        return new PlanningBudget(0, 6_000_000, 6_000_000, 8192, 128L << 20, () -> false, System::nanoTime, next);
    }

    private static void replay(GraphPlan<String> p, Map<String, Long> stock) {
        var need = PlanVerifier.initialExact(p.steps(), p.recipes(), "P", 1, p.seeds());
        var gap = new HashMap<String, BigInteger>();
        need.forEach((key, required) -> {
            var extra = required.subtract(BigInteger.valueOf(stock.getOrDefault(key, 0L)));
            if (extra.signum() > 0) gap.put(key, extra);
        });
        if (p.feasible() || !p.missingExact().equals(gap) || gap.isEmpty() || !p.initialExact().equals(need)
                || !Set.of("A", "B", "C").containsAll(need.keySet()) || !p.target().equals("P") || p.amount() != 1)
            throw new AssertionError("wrong scope or bill " + p.result() + " " + p.missingExact() + " " + need);
        PlanVerifier.verify(new GraphPlan<>(p.target(), p.amount(), p.preserveSeeds(), p.steps(), p.recipes(),
                need, p.seeds(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0));
    }

    private static void check(GraphPlan<String> plan, Map<String, Long> stock, boolean restricted) {
        replay(plan, stock);
        checked++;
        if (restricted && !plan.conditionalPreview()) throw new AssertionError("restricted proof leakage");
        if (plan.missingExact().size() != 1 || !plan.missingExact().containsValue(BigInteger.ONE)) failures++;
        if (plan.alternatives().size() > 4) throw new AssertionError("oversized archive");
        var seen = new HashSet<Object>();
        seen.add(List.of(plan.initialExact(), plan.missingExact(), plan.seeds()));
        for (var choice : plan.alternatives()) {
            replay(choice, stock);
            if (!choice.alternatives().isEmpty() || restricted && (!choice.conditionalPreview() || choice.seedOptimality() != null)
                    || !seen.add(List.of(choice.initialExact(), choice.missingExact(), choice.seeds())))
                throw new AssertionError("nested, duplicate or unscoped bill");
        }
    }

    // Interrupt every yield, including the old route's physical replay. Once
    // the one-unit bill exists, collecting options must never invalidate it.
    private static void interruptArchive(boolean reverse) {
        var stock = Map.of("B", 5L, "C", 3L);
        var alternative = reverse ? Map.of("C", 3L) : Map.of("B", 2L);
        boolean minimum = false;
        for (int cut = 1; ; cut++) {
            var budget = budget(true);
            var work = new GraphPlanningWork<>(new GraphCompiler<>(recipes(4, 3, 2, reverse)), "P", 1,
                    stock, Set.of(), Map.of(), false, true, budget, GraphMode.FULL);
            boolean complete = false;
            try {
                for (int n = 0; n < cut && !complete; n++) complete = work.step();
                var plan = complete ? work.result() : work.limited(new PlanningBudget.Exhausted(PlanningBudget.Limit.SEARCH_LIMIT));
                if (plan.feasible()) throw new AssertionError("nine units cannot come from eight");
                if (!plan.missingExact().isEmpty()) replay(plan, stock);
                boolean unit = plan.missingExact().values().stream().reduce(BigInteger.ZERO, BigInteger::add).equals(BigInteger.ONE);
                if (minimum && !unit) throw new AssertionError("lost primary during replay at " + cut);
                minimum |= unit;
                for (var option : plan.alternatives()) {
                    replay(option, stock);
                    if (!option.missing().equals(alternative)) throw new AssertionError("incorrect source trade");
                }
                if (complete && (!unit || plan.alternatives().size() != 1))
                    throw new AssertionError("missing primary or alternative");
            } finally { work.close(); }
            if (budget.reservedBytes() != 0) throw new AssertionError("interrupted publication leak");
            if (complete) return;
        }
    }

    public static void main(String[] args) throws Exception {
        interruptArchive(false);
        interruptArchive(true);
        for (boolean next : List.of(false, true)) {
            for (var mode : GraphMode.values()) for (var policy : List.of(CatalystPolicy.MINIMAL, CatalystPolicy.STOCK)) {
                if (mode == GraphMode.ACYCLIC && policy != CatalystPolicy.MINIMAL) continue;
                int before = failures;
                for (int d = 1; d <= 12; d++) for (int i = 0; i < d; i++) for (boolean reverse : List.of(false, true)) {
                    var stock = Map.of("B", i + 1L, "C", (long) d - i);
                    var budget = budget(next);
                    var work = new GraphPlanningWork<>(new GraphCompiler<>(recipes(d, 1, 1, reverse)), "P", 1,
                            stock, Set.of(), Map.of(), false, true, budget, mode).catalysts(policy);
                    try {
                        while (!work.step()) {}
                        check(work.result(), stock, mode == GraphMode.ACYCLIC);
                    } finally { work.close(); }
                    if (budget.reservedBytes() != 0) throw new AssertionError("unreleased work");
                }
                System.out.println("next=" + next + " " + mode + " " + policy + " lowerBound=" + (156 - failures + before) + "/156");
            }

            int before = failures;
            try (var scheduler = new PlanningScheduler(1, 12, 4096, 2_000_000)) {
                for (boolean reverse : List.of(false, true)) for (boolean captured : List.of(false, true))
                    for (boolean trigger : List.of(false, true)) {
                        var catalog = recipes(4, 3, 2, reverse);
                        var stock = Map.of("B", 5L, "C", 3L);
                        var budget = budget(next);
                        var work = new RequestPlanningWork<>(new GraphCompiler<>(catalog), "P", 1, stock, Set.of(),
                                null, true, false, "REPORT_MISSING_ITEMS", CatalystPolicy.MINIMAL, true, false,
                                budget, () -> false, report -> {});
                        try {
                            if (captured) work.capturedCatalog(new CapturedCatalog<>(catalog.stream().map(DualModeRefillTest::capture).toList()));
                            var plan = trigger ? work.limited(new PlanningBudget.Exhausted(PlanningBudget.Limit.SEARCH_LIMIT))
                                    : scheduler.submit(work, budget).get();
                            if (work.fallbackMode() != trigger) throw new AssertionError("incorrect fallback");
                            requests++;
                            check(plan, stock, trigger);
                            var old = reverse ? Map.of("C", 3L) : Map.of("B", 2L);
                            if (plan.alternatives().stream().noneMatch(p -> p.missing().equals(old))) lost++;
                        } finally { work.close(); }
                        if (budget.reservedBytes() != 0) throw new AssertionError("request leak");
                    }
            }
            System.out.println("next=" + next + " requests lowerBound=" + (8 - failures + before) + "/8");
        }
        System.out.println("checked=" + checked + " failures=" + failures + " lostTradeoffs=" + lost + "/" + requests);
        if (failures != 0 || lost != 0) throw new AssertionError("lost verified refill choices");
    }
}
