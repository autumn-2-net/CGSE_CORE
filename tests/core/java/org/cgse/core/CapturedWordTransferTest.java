// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;
import java.math.BigInteger;
import java.util.*;

/** Finite state expansion can finish its physical word before ancillary
 * work on this or a nested solver. Interrupt at each handoff. Preserve mode
 * still requires an independent startup check against the original catalog. */
public final class CapturedWordTransferTest {
    private static final class Wear implements StateFamily<String> {
        public String id(){return "material-wear";}
        public boolean accepts(String key){return key.startsWith("tool:");}
        public long capacity(String key){return Long.parseLong(key.substring(5));}
        public String nominalAfterOne(String key){return "tool:"+(capacity(key)-1);}
    }
    private static CapturedRecipe.Input<String> ordinary(String key) {
        return new CapturedRecipe.Input<>(1,List.of(new CapturedRecipe.Candidate<>(
            new CapturedRecipe.Amount<>(key,1),null,false,false)),CapturedRecipe.InputMode.INDIVISIBLE);
    }
    private static CapturedCatalog.Entry<String> entry(String id,List<CapturedRecipe.Input<String>> inputs,String out) {
        return new CapturedCatalog.Entry<>(id,id,new CapturedRecipe<>(inputs,List.of(new CapturedRecipe.Amount<>(out,1)),false,false));
    }

    private record Order(List<CapturedCatalog.Entry<String>> entries, Map<String, Long> stock) {}

    private static Order order(boolean fixed) {
        var state = new CapturedRecipe.Input<>(1, List.of(new CapturedRecipe.Candidate<>(
                new CapturedRecipe.Amount<>("tool:8", 1), "tool:7", false, false, new Wear())),
                CapturedRecipe.InputMode.INDIVISIBLE);
        var last = fixed ? new CapturedRecipe.Input<>(1, List.of(new CapturedRecipe.Candidate<>(
                new CapturedRecipe.Amount<>("tool:6", 1), null, true, true)), CapturedRecipe.InputMode.INDIVISIBLE)
                : ordinary("tool:6");
        return new Order(List.of(entry("use", List.of(state, ordinary("raw")), "part"),
                entry("finish", List.of(last), "product")), Map.of("raw", 2L, "tool:8", 1L));
    }

    private static PlanningBudget budget(long compilation) {
        return new PlanningBudget(0, 40_000_000, compilation, 8192, 64L << 20, () -> false, System::nanoTime);
    }

    private static void verify(GraphPlan<String> plan) {
        if (plan == null || !plan.status().executable() || !plan.missingExact().isEmpty() ||
                !plan.initialExact().equals(Map.of("tool:8", BigInteger.ONE, "raw", BigInteger.TWO)))
            throw new AssertionError("Missing verified order or wrong initial stock");
        PlanVerifier.verify(plan);
        var counts = new HashMap<String, BigInteger>();
        plan.patternTimesExact().forEach((id, fired) ->
                counts.merge(plan.recipes().get(id).binding(), fired, BigInteger::add));
        if (!counts.equals(Map.of("use", BigInteger.TWO, "finish", BigInteger.ONE)))
            throw new AssertionError("Wrong source binding counts " + counts);
    }

    private static GraphPlan<String> expand(Order order, boolean force, boolean preserve) {
        var b = budget(8192);
        // Pass the reachable state identities, but fund only the original tool.
        try (var expansion = CapturedStateExpansion.create(order.entries(),
                List.of("tool:8", "tool:7", "tool:6"), "product", 1,
                order.stock(), Set.of(), Map.of(), preserve, force, b)) {
            if (expansion == null) throw new AssertionError("No state expansion");
            while (!expansion.step()) {}
            var plan = expansion.result();
            verify(plan);
            return plan;
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("State expansion storage leaked");
        }
    }

    private record Milestone(long compilation, int published) {}

    private static Milestone run(Order order, GraphPlan<String> expected, boolean force, boolean preserve,
                            long compilation, int cut) {
        var b = budget(compilation);
        b.enableMetrics();
        try (var owner = new CapturedCatalog<>(order.entries()).begin("product", 1, order.stock(), Set.of(),
                Map.of(), preserve, force, b)) {
            boolean done = false;
            int steps = 0, published = 0;
            while (!done && (cut < 0 || steps < cut)) {
                done = owner.step();
                steps++;
                if (published == 0 && owner.latest().plan() != null) published = steps;
            }
            CapturedCatalog.Result<String> answer;
            if (cut >= 0) {
                long before = b.nodes();
                answer = owner.limited(new PlanningBudget.Exhausted(PlanningStatus.Stop.SEARCH_LIMIT));
                if (before != b.nodes()) throw new AssertionError("Paid again after interruption");
                if (published == 0) {
                    if (done || answer.plan().status().executable() || owner.latest().status().originalInfeasible())
                        throw new AssertionError("Unguarded startup escaped a restricted view");
                    return new Milestone(b.compilationWork(), published);
                }
            } else answer = owner.result();
            var plan = answer.plan();
            verify(plan);
            if (answer.coverage().complete() || plan.seedOptimality() != null || !plan.alternatives().isEmpty() ||
                    !plan.initialExact().equals(expected.initialExact()))
                throw new AssertionError("Changed finite execution or promoted its proof");
            return new Milestone(b.compilationWork(), published);
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("Retained state storage");
        }
    }

    public static void main(String[] args) {
        for (boolean fixed : List.of(false, true))
            for (boolean force : List.of(false, true))
                for (boolean preserve : List.of(false, true)) {
                    var order = order(fixed);
                    var paid = expand(order, force, preserve);
                    var full = run(order, paid, force, preserve, 8192, -1);
                    if (full.published() == 0) throw new AssertionError("No published word");
                    var at = run(order, paid, force, preserve, full.compilation(), full.published());
                    var before = run(order, paid, force, preserve, full.compilation(), full.published() - 1);
                    if (at.published() == 0 || before.published() != 0)
                        throw new AssertionError("Publication boundary changed");
                }
    }
}
