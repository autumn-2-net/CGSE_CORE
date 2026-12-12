// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

/** Request-scoped ACYCLIC ordering, independent of the optional transfer-flow hint. */
public final class AcyclicOrientationTest {
    static PlanningBudget budget() {
        return new PlanningBudget(0, 6_000_000, 6_000_000, 8192, 128L << 20,
                () -> false, System::nanoTime, true).acyclicUnitFlow(false);
    }

    static GraphRecipe<String> recipe(String id, Map<String, Long> inputs, Map<String, Long> outputs) {
        return new GraphRecipe<>(id, id, inputs.entrySet().stream()
                .map(e -> new GraphRecipe.Slot<>(e.getKey(), e.getValue())).toList(), outputs);
    }

    static GraphRecipe<String> transfer(String from, String to) {
        return recipe(from + "-" + to, Map.of(from, 1L), Map.of(to, 1L));
    }

    private static void check(boolean value, Object detail) {
        if (!value) throw new AssertionError(detail);
    }

    private static List<GraphRecipe<String>> cut(GraphCompiler<String> compiler, long amount,
                                                 Map<String, Long> stock, Set<String> external, Map<String, Long> seeds) {
        var b = budget();
        try (var domain = compiler.beginDomain("P", amount, stock, external, seeds, true, GraphMode.ACYCLIC, b)) {
            while (!domain.step()) {}
            check(domain.unitFlowHint() == null, "Default unexpectedly used unit flow");
            var result = domain.result();
            check(result.verificationCatalog() == compiler.verificationCatalog(), "Original model lost");
            dag(result.catalog());
            return result.catalog();
        } finally {
            check(b.reservedBytes() == 0, "Domain memory");
        }
    }

    static void dag(List<GraphRecipe<String>> recipes) {
        var pending = new ArrayList<>(recipes);
        while (!pending.isEmpty()) {
            var produced = new HashSet<String>();
            for (var recipe : pending) produced.addAll(recipe.executionOutputs().keySet());
            check(pending.removeIf(recipe -> Collections.disjoint(recipe.inputs().keySet(), produced)), pending);
        }
    }

    private static void permutations(boolean runPlanner) {
        int passed = 0;
        for (boolean swapped : new boolean[]{false, true}) for (boolean reverse : new boolean[]{false, true}) {
            var finish = new LinkedHashMap<String, Long>();
            finish.put(swapped ? "C" : "B", 1L);
            finish.put(swapped ? "B" : "C", 1L);
            var rules = new ArrayList<>(List.of(transfer("B", "C"), transfer("C", "B"), recipe("finish", finish, Map.of("P", 1L))));
            if (reverse) Collections.reverse(rules);
            var compiler = new GraphCompiler<>(rules);
            for (String source : List.of("B", "C")) {
                var stock = Map.of(source, 2L);
                var kept = cut(compiler, 1, stock, Set.of(), Map.of());
                check(kept.size() == 2 && kept.stream().anyMatch(r -> r.id().startsWith(source + "-")), kept);
                if (runPlanner) {
                    var b = budget();
                    var work = new GraphPlanningWork<>(compiler, "P", 1, stock, Set.of(), Map.of(),
                            true, true, b, GraphMode.ACYCLIC);
                    try {
                        while (!work.step()) {}
                        var plan = work.result();
                        check(plan.feasible() && plan.missingExact().isEmpty() && plan.initial().equals(stock),
                                source + " " + plan.result() + " " + b.diagnostics());
                        check(plan.seeds().isEmpty(), "Automatic cycle seed");
                        PlanVerifier.verify(plan);
                    } finally { work.close(); }
                    check(b.reservedBytes() == 0, "Planner memory");
                }
                passed++;
            }
        }
        System.out.println("2B/2C input and registration reversals=" + passed + " planner=" + runPlanner);
    }

    private static void derived() {
        var bc = transfer("B", "C");
        var cb = transfer("C", "B");
        var compiler = new GraphCompiler<>(List.of(bc, cb,
                recipe("parts", Map.of("B", 3L, "C", 1L), Map.of("parts", 2L)),
                recipe("finish", Map.of("parts", 1L), Map.of("P", 1L))));
        var stock = Map.of("B", 2L, "C", 2L, "P", 20L);
        check(cut(compiler, 1, stock, Set.of(), Map.of()).contains(cb), "Stock ignored downstream demand");
        check(cut(compiler, 1, Map.of("B", 4L, "C", 1L), Set.of(), Map.of("C", 1L)).contains(bc), "Final reserve");
        check(cut(compiler, 1, Map.of(), Set.of("C"), Map.of()).contains(cb), "External source");
        var via = new GraphCompiler<>(List.of(bc, cb, recipe("source", Map.of("ore", 1L, "flux", 1L), Map.of("C", 1L)),
                recipe("finish", Map.of("B", 1L, "C", 1L), Map.of("P", 1L))));
        check(cut(via, 1, Map.of("ore", 1L, "flux", 1L), Set.of(), Map.of()).contains(cb), "Upstream supply");
        check(cut(via, 1, Map.of("B", 2L, "ore", 1L), Set.of(), Map.of()).contains(bc), "Missing mandatory port");
    }

    private static void physical() {
        var virtual = new GraphRecipe<>("virtual", "common",
                List.of(new GraphRecipe.Slot<>("tool", 1, 0, true, true)), Map.of("P", 1L, "tool", 1L));
        var real = new GraphRecipe<>("real", "common",
                List.of(new GraphRecipe.Slot<>("tool", 1)), Map.of("P", 1L, "tool", 1L));
        var first = recipe("first", Map.of("B", 1L), Map.of("P", 1L, "C", 1L));
        var back = transfer("C", "B");
        var kept = cut(new GraphCompiler<>(List.of(virtual, real, first, back)), 1, Map.of("B", 1L),
                Set.of(), Map.of());
        check(kept.contains(virtual) && !kept.contains(real) && kept.contains(first) && !kept.contains(back), kept);
    }

    private static void lowBudget() {
        var chain = new ArrayList<GraphRecipe<String>>();
        for (int i = 0; i < 100; i++) chain.add(transfer("m" + i, "m" + (i + 1)));
        var compiler = new GraphCompiler<>(chain);
        var b = new PlanningBudget(0, 2000, 1350, 0, 64L << 10, () -> false, System::nanoTime, true);
        try (var task = compiler.beginDomain("m100", 1, Map.of(), Set.of(), Map.of(), true, GraphMode.ACYCLIC, b)) {
            while (!task.step()) {}
            check(task.result().catalog().size() == 100, "Lost ordinary chain");
            check(b.compilationWork() < 1350, "Extra component work on a tree");
        }
        check(b.reservedBytes() == 0, "Chain memory");
    }

    private static void lifetime() {
        var cancel = new AtomicBoolean();
        var b = new PlanningBudget(0, 6_000_000, 6_000_000, 8192, 128L << 20, cancel::get, System::nanoTime, true);
        var rules = new ArrayList<GraphRecipe<String>>();
        for (int i = 0; i < 1000; i++) rules.add(transfer("k" + i, "k" + ((i + 1) % 1000)));
        var compiler = new GraphCompiler<>(rules);
        try (var task = compiler.beginDomain("k0", 1, Map.of("k500", 1L), Set.of(), Map.of(), true, GraphMode.ACYCLIC, b)) {
            long before;
            do {
                before = b.compilationWork();
                check(!task.step(), "No orientation slices");
            } while (b.compilationWork() - before < 16);
            cancel.set(true);
            try { task.step(); throw new AssertionError("Cancellation lost"); }
            catch (CancellationException expected) { check(b.reservedBytes() == 0, "Cancellation leak"); }
        }
        var limited = new PlanningBudget(0, 6_000_000, 6_000_000, 8192, 480_000,
                () -> false, System::nanoTime, true);
        try (var task = compiler.beginDomain("k0", 1, Map.of(), Set.of(), Map.of(), true, GraphMode.ACYCLIC, limited)) {
            while (!task.step()) {}
            throw new AssertionError("No memory limit");
        } catch (PlanningBudget.Exhausted expected) { check(limited.reservedBytes() == 0, "Limit leaked"); }
    }

    public static void main(String[] args) {
        permutations(args.length == 0);
        derived();
        physical();
        lowBudget();
        lifetime();
        System.out.println("AcyclicOrientationTest passed");
    }
}
