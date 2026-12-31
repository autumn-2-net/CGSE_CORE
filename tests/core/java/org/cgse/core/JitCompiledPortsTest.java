// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

import static java.math.BigInteger.ONE;

/** Plan-local port information must compile the same stages as a cold restore. */
public final class JitCompiledPortsTest {
    public static void main(String[] args) {
        compare(new Random(2197), 3109, 0);
        for (int variant = 5; variant <= 8; variant++) compare(new Random(6001), 6, variant);
        var rng = new Random(711256054);
        for (int i = 0; i < Integer.getInteger("ports.samples", 56); i++)
            compare(rng, 4 + rng.nextInt(90), i % 5);
        System.out.println("Flat port admission, late writers, restore and residual scheduling agree");
    }

    private static PlanningBudget budget(long cache) {
        return new PlanningBudget(0, 60_000_000, 60_000_000, cache, 128L << 20,
                () -> false, System::nanoTime);
    }

    private static void compare(Random rng, int size, int variant) {
        var recipes = new LinkedHashMap<String, GraphRecipe<Integer>>();
        var batches = new ArrayList<PlanStep>();
        long ports = 0;
        for (int i = 0; i < size; i++) {
            var id = "p" + i;
            var slots = new ArrayList<GraphRecipe.Slot<Integer>>();
            slots.add(new GraphRecipe.Slot<>(-1, 1));
            if (variant == 1 && i > 0) {
                if (i > 2) slots.add(new GraphRecipe.Slot<>(rng.nextInt(i - 1), 2));
                slots.add(new GraphRecipe.Slot<>(rng.nextInt(i), 1));
            } else if (i > 0 && !(variant == 5 && i == 2)) {
                slots.add(new GraphRecipe.Slot<>(i - 1, 1));
                if (variant == 6 && i == 3) slots.add(new GraphRecipe.Slot<>(0, 3));
            }
            int output = (variant == 2 && i == 1 || variant == 4 && i == 2) ? 0 : i;
            var outputs = variant == 7 && i == 1 ? Map.of(output, 2L, -2, 3L)
                    : Map.of(output, variant == 8 && i == 0 ? Long.MAX_VALUE - 1 : 2L);
            var recipe = new GraphRecipe<>(id, id, slots, outputs);
            recipes.put(id, recipe);
            ports += recipe.inputs().size() + recipe.executionOutputs().size();
            batches.add(PlanStep.batch(id, variant == 8 ? ONE : ONE.shiftLeft(rng.nextInt(3))));
        }
        if (variant == 3) Collections.reverse(batches);
        var word = new PlanStep.Sequence(batches);
        int target = size - 1;
        var opening = PlanVerifier.initialExact(word, recipes, target, 1, Map.of());
        var plan = new GraphPlan<>(target, 1, false, word, recipes, opening,
                Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        PlanVerifier.verify(plan);
        var restored = plan.executionGraph();
        var plan2 = new GraphPlan<>(target, 1, false, word, recipes, opening,
                Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        var b = budget(0);
        try (var fold = new SummaryComputation<>(word, plan2.recipes(), b, true)) {
            while (!fold.step()) {}
            plan2.retainBatches(fold);
        }
        check(b.reservedBytes() == 0, "fold leaked");
        if (variant == 2) {
            check(plan2.executionShape() == null, "input return treated as ordinary consumption");
        } else {
            var shape = plan2.executionShape();
            check(shape != null && shape.ports() == ports && shape.ordered() == (variant != 3 && variant != 4),
                    "incorrect first-writer scan");
            check(shape.path() == (variant == 0 || variant == 8), "chain proof ignored extra or missing edge");
            // Only the header and its single output are read for a proven path.
            long scans = (size + (shape.path() ? size : ports) + 3L) / 4;
            var shortBudget = budget(scans - 1);
            JitIndexBuildTest.prepare(plan2, shortBudget);
            check(shortBudget.reservedBytes() == 0 && shortBudget.cachePreparationWork() == 0,
                    "partial incidence discarded despite known port count");
            var exact = variant != 0 ? budget(scans) :
                    new PlanningBudget(0, 60_000_000, 60_000_000, scans, 512L * size,
                            () -> false, System::nanoTime);
            JitIndexBuildTest.prepare(plan2, exact);
            check(exact.reservedBytes() == 0 && exact.cachePreparationWork() == scans, "wrong port cost");
            var hot = budget(8192);
            JitIndexBuildTest.prepare(plan2, hot);
            check(hot.cachePreparationWork() == 0 && hot.cacheAccessWork() > 0,
                    "partial index escaped or full index was lost");
            var rebound = GraphPlan.ownedRefill(plan2, word, new LinkedHashMap<>(recipes), opening, Map.of(),
                    GraphPlan.Result.FEASIBLE, 0);
            check(rebound.executionShape() == null, "port count survived rebinding");
        }
        var prepared = plan2.executionGraph();
        if (variant == 8) {
            for (long onHand : new long[]{1, 2}) {
                var p = prepared.project(word, plan.patternTimesExact(), recipes, key -> key == 0 ? onHand : 0, true);
                check(p.stages().size() == (onHand == 1 ? size : 0), "incorrect buffered output headroom");
            }
        }
        for (int i = -2; i < size; i++) {
            check(restored.singleSource(i) == prepared.singleSource(i), "writers changed");
            check(restored.sharedFeed(i) == prepared.sharedFeed(i), "consumers changed");
        }
        for (boolean fresh : new boolean[]{true, false}) {
            var remaining = new LinkedHashMap<>(plan.patternTimesExact());
            if (!fresh) remaining.remove("p0");
            var a = restored.project(word, remaining, recipes, key -> 0, fresh);
            var c = prepared.project(word, remaining, recipes, key -> 0, fresh);
            check(a.stages().equals(c.stages()) && a.residualCounts().equals(c.residualCounts())
                    && a.rings().equals(c.rings()) && Objects.equals(a.residual(), c.residual()), "changed projection");
            var x = a.network();
            var y = c.network();
            if (x == null || y == null) {
                check(x == y, "different pipeline eligibility");
                continue;
            }
            check(x.channels() == y.channels() && x.uniformLines() == y.uniformLines() &&
                    Arrays.equals(x.starts(), y.starts()) && Arrays.equals(x.next(), y.next()) &&
                    x.routes().length == y.routes().length, "component mismatch");
            for (int i = 0; i < x.routes().length; i++) {
                var u = x.routes()[i];
                var v = y.routes()[i];
                check(u.runs() == v.runs() && u.feedsJoin() == v.feedsJoin() &&
                        Arrays.equals(u.inputs(), 0, u.read(), v.inputs(), 0, v.read()) &&
                        Arrays.equals(u.outputs(), 0, u.written(), v.outputs(), 0, v.written()), "changed channel");
            }
        }
    }

    private static void check(boolean valid, String error) {
        if (!valid) throw new AssertionError(error);
    }
}
