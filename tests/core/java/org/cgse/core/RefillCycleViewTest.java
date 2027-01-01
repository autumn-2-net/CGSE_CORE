// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Refill cuts must retain real cycle edges for display without scheduling those recipes. */
public final class RefillCycleViewTest {
    private static int checks;
    private static void check(boolean ok, String why) { checks++; if (!ok) throw new AssertionError(why); }
    private static PlanningBudget budget() { return new PlanningBudget(0, 4_000_000, 64L << 20, () -> false, System::nanoTime); }
    private static GraphRecipe<String> r(String id, Map<String, Long> in, Map<String, Long> out) {
        return new GraphRecipe<>(id, id, in.entrySet().stream().map(e -> new GraphRecipe.Slot<>(e.getKey(), e.getValue())).toList(), out);
    }
    private static GraphPlan<String> partial(GraphRecipe<String> finish) {
        return new GraphPlan<>("G", 1, false, new PlanStep.Batch(finish.id(), 1), Map.of(finish.id(), finish),
                finish.inputs(), Map.of(), finish.inputs(), PlanningStatus.refill(false), 0, 0);
    }
    private static List<GraphRecipe<String>> pair() {
        return new ArrayList<>(List.of(r("finish", Map.of("A", 2L), Map.of("G", 1L)),
                r("a", Map.of("B", 1L), Map.of("A", 1L)), r("b", Map.of("A", 1L), Map.of("B", 1L))));
    }
    private static PlanTopology<String> topology(GraphPlan<String> plan, List<GraphRecipe<String>> catalog) {
        var view = new PlanRingView<>(plan, plan.patternTimesExact().keySet());
        var selected = new ArrayList<GraphRecipe<String>>();
        var ids = new HashSet<String>();
        for (int i = 0; i < view.rows().size(); i++) {
            var row = view.rows().get(i);
            if (row.kind() != PlanRingView.Kind.RECIPE) continue;
            check(i < view.graphRows(), "Reference recipe outside graph prefix");
            check(ids.add(row.id()), "Duplicate reference recipe");
            var original = catalog.stream().filter(v -> v.id().equals(row.id())).findFirst().orElseThrow();
            check(row.count().equals(plan.patternTimesExact().getOrDefault(row.id(), BigInteger.ZERO)), "Reference changed execution count");
            var inputs = new LinkedHashMap<String, Long>(); var outputs = new LinkedHashMap<String, Long>();
            row.inputs().forEach(v -> inputs.put(v.key(), v.amount().longValueExact()));
            row.outputs().forEach(v -> outputs.put(v.key(), v.amount().longValueExact()));
            check(inputs.equals(original.inputs()) && outputs.equals(original.executionOutputs()), "Invented cycle edges");
            selected.add(r(row.id(), inputs, outputs));
        }
        return new PlanTopology<>(selected);
    }
    private static void cyclic(PlanTopology<String> topology, String key) {
        var node = topology.nodes().stream().filter(n -> key.equals(n.resource())).findFirst().orElseThrow();
        check(topology.groups().get(topology.groupOf(node.id())).cyclic(), "Cycle missing from refill view: " + key);
    }
    private static GraphPlan<String> annotate(List<GraphRecipe<String>> recipes, GraphPlan<String> original,
                                               Set<String> excluded, PlanningBudget diagnostics) {
        var compiler = new GraphCompiler<>(recipes); var b = budget();
        try (var order = new RefillProducerOrder<>(compiler, original.missingExact().keySet(), Set.of(), excluded, b)) {
            while (!order.step()) {}
            try (var d = new RefillBoundaryDiagnostics<>(original, compiler, order, diagnostics)) {
                boolean done;
                do { long before = diagnostics.refillDiagnosticWork(); done = d.step();
                    check(diagnostics.refillDiagnosticWork() - before <= 64, "Unbounded diagnostic turn");
                } while (!done);
                var result = d.result();
                check(result.steps() == original.steps() && result.recipes() == original.recipes() &&
                        result.initialExact() == original.initialExact() && result.missingExact() == original.missingExact() &&
                        result.status().equals(original.status()), "Display changed executable plan or refill bill");
                return result;
            }
        } finally { check(b.reservedBytes() == 0 && diagnostics.reservedBytes() == 0, "Display workspace leaked"); }
    }
    private static void publicPaths() {
        for (boolean fallback : List.of(false, true)) for (long amount : new long[]{1, Long.MAX_VALUE}) {
            var recipes = pair(); var compiler = new GraphCompiler<>(recipes); var b = budget();
            var plan = fallback ? GraphPlanner.plan(GraphMode.ACYCLIC, compiler, "G", amount, Map.of(), Set.of(), Map.of(), false, true, b) :
                    new GraphPlanner<>(compiler).plan("G", amount, Map.of(), false, true, b);
            check(!plan.missingExact().isEmpty(), "Missing bill vanished");
            var topology = topology(plan, recipes);
            for (var key : plan.missingExact().keySet()) {
                check(plan.missingBoundary(key).source() == (fallback ? GraphPlan.MissingSource.EXCLUDED_SOURCES :
                        GraphPlan.MissingSource.CYCLE_BOUNDARY), "Missing boundary annotation");
                if (fallback) {
                    check(plan.status().model() == PlanningStatus.Model.RESTRICTED, "Restricted view became a global proof");
                    check(topology.groups().stream().noneMatch(PlanTopology.Group::cyclic), "ACYCLIC view restored a production cycle");
                } else cyclic(topology, key);
            }
            check(PlanVerifier.initialExact(plan.steps(), plan.recipes(), "G", amount, plan.seeds()).equals(plan.initialExact()), "Invalid execution witness");
            check(plan.missingExact().equals(plan.initialExact()), "Unfunded refill witness");
            check(b.reservedBytes() == 0, "Public planning workspace leaked");
        }
    }
    private static void scopesAndCopies() {
        for (int seed = 0; seed < 12; seed++) {
            var recipes = pair(); var original = partial(recipes.get(0));
            recipes.add(r("unrelated1", Map.of("X", 1L), Map.of("Y", 1L)));
            recipes.add(r("unrelated2", Map.of("Y", 1L), Map.of("X", 1L)));
            Collections.shuffle(recipes, new Random(seed));
            var b = budget(); var p = annotate(recipes, original, Set.of(), b);
            check(b.nodes() == 0 && b.compilationWork() == 0 && b.cachePreparationWork() == 0, "Display stole solving quotas");
            cyclic(topology(p, recipes), "A");
            check(topology(p, recipes).nodes().stream().noneMatch(n -> "X".equals(n.resource())), "Unrelated catalog cycle included");
            p = p.withSeedOptimality(new GraphPlan.SeedOptimality(0, 0, false, false, true)).withAlternatives(List.of(original));
            cyclic(topology(p, recipes), "A");
            check(topology(original, recipes).groups().stream().noneMatch(PlanTopology.Group::cyclic), "Original plan mutated");
            var excluded = annotate(recipes, original, Set.of("a"), budget());
            check(topology(excluded, recipes).groups().stream().noneMatch(PlanTopology.Group::cyclic), "Excluded producer restored");
            recipes.add(r("escape", Map.of("ore", 1L), Map.of("A", 1L)));
            var escape = annotate(recipes, original, Set.of(), budget());
            check(topology(escape, recipes).groups().stream().noneMatch(PlanTopology.Group::cyclic), "Acyclic source marked as closed boundary");
        }
        var finish = r("finish", Map.of("A", 1L, "B", 1L), Map.of("G", 1L));
        var multi = List.of(finish, r("shared", Map.of("C", 1L), Map.of("A", 1L, "B", 1L)),
                r("return", Map.of("A", 1L, "B", 1L), Map.of("C", 1L)));
        var p = annotate(multi, partial(finish), Set.of(), budget());
        for (String key : List.of("A", "B", "C")) cyclic(topology(p, multi), key);
        var grow = List.of(finish, r("grow", Map.of("A", 1L), Map.of("A", 2L, "B", 1L)));
        cyclic(topology(annotate(grow, partial(finish), Set.of(), budget()), grow), "A");
    }
    private static void alternatives() {
        var recipes = pair();
        var other = r("other", Map.of("c0", 1L), Map.of("G", 1L));
        var raw = r("plain", Map.of("ore", 1L), Map.of("G", 1L));
        recipes.add(other);
        recipes.add(raw);
        for (int i = 0; i < 60; i++)
            recipes.add(r("link" + i, Map.of("c" + ((i + 1) % 60), 1L), Map.of("c" + i, 1L)));
        var main = partial(recipes.get(0));
        var large = partial(other);
        var terminal = partial(raw);
        var original = main.withAlternatives(List.of(large, terminal));
        var compiler = new GraphCompiler<>(recipes);
        for (boolean limited : List.of(false, true)) {
            // Enough for the first receipt, but not the 60-node breadth-first traversal.
            var b = limited ? new PlanningBudget(0, 4_000_000, 8L << 10, () -> false, System::nanoTime) : budget();
            var analysis = budget();
            try (var order = new RefillProducerOrder<>(compiler, List.of("A", "c0", "ore"), Set.of(), Set.of(), analysis);
                    var d = new RefillBoundaryDiagnostics<>(original, compiler, order, b)) {
                while (!order.step()) {}
                boolean done;
                do {
                    long before = b.refillDiagnosticWork();
                    done = d.step();
                    check(b.refillDiagnosticWork() - before <= 64, "Choice overran diagnostic turn");
                } while (!done);
                var result = d.result();
                cyclic(topology(result, recipes), "A");
                check(result.refillCycles().size() == 1 && result.refillCycles().get(0).size() == 2, "Wrong primary trace");
                check(result.alternatives().size() == 2 && result.steps() == main.steps(), "Reordered primary");
                var alt = result.alternatives().get(0);
                var plain = result.alternatives().get(1);
                check(alt.steps() == large.steps() && alt.initialExact() == large.initialExact() &&
                        alt.missingExact() == large.missingExact() && alt.recipes() == large.recipes() &&
                        plain.steps() == terminal.steps() && plain.refillCycles().isEmpty(), "Changed or mixed up bills");
                check(alt.missingBoundary("c0").source() == GraphPlan.MissingSource.CYCLE_BOUNDARY, "Missing alternative source");
                check(plain.missingBoundary("ore").source() == GraphPlan.MissingSource.TERMINAL_UNDER_CURRENT_COVERAGE,
                        "Tracing consumed the classification allowance");
                if (limited) {
                    check(alt.refillCycles().isEmpty(), "Published an interrupted path");
                } else {
                    var groups = topology(alt, recipes).groups().stream().filter(PlanTopology.Group::cyclic).toList();
                    check(groups.size() == 1 && groups.get(0).nodes().size() == 120, "Wrong alternative cycle");
                }
                check(b.searchWork() == 0 && b.compilationWork() == 0 && b.cachePreparationWork() == 0, "Spent solver work");
            }
            check(b.reservedBytes() == 0 && analysis.reservedBytes() == 0, "Choice display leak");
            check(large.refillCycles().isEmpty() && main.refillCycles().isEmpty(), "Mutated archived plans");
        }
    }

    /** Work on a previous display must not prevent annotation of the winning policy. */
    private static void selectedPreview() {
        var recipes = pair();
        var compiler = new GraphCompiler<>(recipes);
        var b = budget();
        var old = partial(recipes.get(0));
        check(!annotate(recipes, old, Set.of(), b).refillCycles().isEmpty(), "Initial trace");
        long before = b.refillDiagnosticWork();
        int[] attempts = {0};
        var work = new CatalystPlanningWork<String>(new CatalystPolicy(16, 10), b, policy -> {
            check(b.refillDiagnosticWork() == before, "Traced a discarded policy");
            attempts[0]++;
            return new GraphPlanningWork<>(compiler, "G", 2147483647L, Map.of(), false, true, b).catalysts(policy);
        });
        try {
            while (!work.step()) {}
            var result = work.result();
            check(attempts[0] > 1, "Did not exercise the catalyst portfolio");
            check(!result.refillCycles().isEmpty(), "Lost the selected preview's source witness");
            cyclic(topology(result, recipes), "A");
            check(result.missingExact().keySet().stream().anyMatch(key ->
                            result.missingBoundary(key).source() == GraphPlan.MissingSource.CYCLE_BOUNDARY),
                    "Lost final boundary classification");
            check(b.refillDiagnosticWork() > before, "Final display was not accounted");
        } finally { work.close(); }
        check(b.reservedBytes() == 0 && compiler.cacheMetrics().activeSearches() == 0, "Retained source index leaked");
    }

    private static void limits() {
        var recipes = pair(); var p = partial(recipes.get(0));
        // Trace a component well beyond the old fixed allowance. Only
        // complete paths may be published at either memory boundary.
        int n = 4096;
        var ring = new ArrayList<GraphRecipe<String>>();
        ring.add(r("finish", Map.of("i0", 1L), Map.of("G", 1L)));
        for (int i = 0; i < n; i++)
            ring.add(r("r" + i, Map.of("i" + ((i + 1) % n), 1L), Map.of("i" + i, 1L)));
        var full = annotate(ring, partial(ring.get(0)), Set.of(), budget());
        check(full.refillCycles().size() == 1 && full.refillCycles().get(0).size() == n, "Truncated long trace");
        var b = new PlanningBudget(0, 4_000_000, 192, () -> false, System::nanoTime);
        var limited = annotate(recipes, p, Set.of(), b);
        check(limited.missingBoundary("A").source() == GraphPlan.MissingSource.CYCLE_BOUNDARY, "Optional memory admission changed boundary");
        check(topology(limited, recipes).groups().stream().noneMatch(PlanTopology.Group::cyclic), "Memory limit published partial trace");
        // Unsupported optional recipe shapes must not invalidate the otherwise displayable plan.
        var in = new LinkedHashMap<String, Long>(); in.put("B", 1L);
        for (int i = 0; i < PlanRingView.MAX_SLOTS; i++) in.put("raw" + i, 1L);
        recipes.set(1, r("a", in, Map.of("A", 1L)));
        limited = annotate(recipes, p, Set.of(), budget());
        check(topology(limited, recipes).groups().stream().noneMatch(PlanTopology.Group::cyclic), "Oversized optional shape admitted");
    }

    private static void lossySourceReferences() {
        var recipes = List.of(r("compress", Map.of("dust", 4L), Map.of("gem", 3L)),
                r("grind", Map.of("gem", 1L), Map.of("dust", 1L)));
        for (boolean fallback : List.of(false, true)) for (long amount : new long[]{6, 7, Long.MAX_VALUE - 1, Long.MAX_VALUE}) {
            var compiler = new GraphCompiler<>(recipes); var b = budget();
            var plan = fallback ? GraphPlanner.plan(GraphMode.ACYCLIC, compiler, "gem", amount, Map.of("gem", 1L), Set.of(), Map.of(), true, true, b) :
                    new GraphPlanner<>(compiler).plan("gem", amount, Map.of("gem", 1L), true, true, b);
            var runs = BigInteger.valueOf(amount).add(BigInteger.TWO).divide(BigInteger.valueOf(3));
            // Only a rounded-up final batch can pay for grinding. The executable
            // count may include that genuine saving, never a display-only edge.
            var surplus = runs.multiply(BigInteger.valueOf(3)).subtract(BigInteger.valueOf(amount));
            var ground = plan.patternTimesExact().getOrDefault("grind", BigInteger.ZERO);
            check(ground.signum() >= 0 && ground.compareTo(surplus) <= 0, "Overspent rounded production");
            check(plan.patternTimesExact().equals(ground.signum() == 0 ? Map.of("compress", runs) :
                    Map.of("compress", runs, "grind", ground)), "Inflated compression run count");
            check(plan.missingExact().equals(Map.of("dust", runs.multiply(BigInteger.valueOf(4)).subtract(ground))),
                    "Lossy source trace changed the exact material balance");
            var view = new PlanRingView<>(plan, plan.patternTimesExact().keySet());
            if (fallback) {
                check(ground.signum() == 0 && plan.status().model() == PlanningStatus.Model.RESTRICTED,
                        "Restricted plan gained a cyclic recipe or full proof");
                check(plan.missingBoundary("dust").source() == GraphPlan.MissingSource.EXCLUDED_SOURCES,
                        "Restricted lossy return was classified as raw supply");
                check(view.rows().stream().noneMatch(row -> row.kind() == PlanRingView.Kind.RECIPE && row.id().equals("grind")),
                        "ACYCLIC view restored an excluded cyclic source reference");
                check(topology(plan, recipes).groups().stream().noneMatch(PlanTopology.Group::cyclic),
                        "ACYCLIC lossy view restored a production cycle");
            } else {
                var reference = view.rows().stream().filter(row -> row.kind() == PlanRingView.Kind.RECIPE && row.id().equals("grind")).findFirst().orElseThrow();
                check(reference.count().equals(ground), "Source reference differs from verified production");
                cyclic(topology(plan, recipes), "gem");
            }
            check(view.rows().stream().anyMatch(row -> row.kind() == PlanRingView.Kind.BATCH &&
                    row.id().equals("grind")) == (ground.signum() > 0), "Invented or hidden return batch");
            check(SequenceSummary.of(plan.steps(), plan.recipes()).delta("gem").compareTo(BigInteger.valueOf(amount)) >= 0,
                    "Lossy refill substituted supplied target for actual manufacturing");
            PlanVerifier.verify(new GraphPlan<>(plan.target(), plan.amount(), plan.preserveSeeds(), plan.steps(), plan.recipes(),
                    plan.initialExact(), plan.seeds(), Map.of(), PlanningStatus.funded(), 0, 0));
            check(b.reservedBytes() == 0, "Lossy reference workspace leaked");
        }
    }

    public static void main(String[] args) {
        publicPaths(); scopesAndCopies(); alternatives(); limits(); lossySourceReferences();
        selectedPreview();
        System.out.println("RefillCycleViewTest: assertions=" + checks);
    }
}
