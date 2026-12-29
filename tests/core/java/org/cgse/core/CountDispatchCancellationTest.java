// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.CancellationException;

/** Interrupt the handoff between a retained branch queue and its next worker. */
public final class CountDispatchCancellationTest {
    private static final class Gate implements java.util.function.BooleanSupplier {
        PlanningBudget budget;
        long initial;
        int positions;
        final int stop;
        boolean active, fired;

        Gate(int stop) { this.stop = stop; }

        public boolean getAsBoolean() {
            if (active && !fired && initial == budget.searchTicks()) fired = ++positions == stop;
            return fired;
        }
    }

    public static void main(String[] args) {
        int checks = 0;
        for (int visit : new int[]{1, 2, 7, 17}) for (boolean timeout : new boolean[]{false, true}) {
            // Sweep every poll from the public call boundary through to
            // the first paid search work. This includes any ownership handoff,
            // even if optional conflict snapshots merge or disappear.
            int positions = run(visit, timeout, 0);
            if (positions <= 0) throw new AssertionError("no checks before dispatch");
            for (int stop = 1; stop <= positions; stop++) run(visit, timeout, stop);
            checks += positions;
        }
        System.out.println("Count dispatch: " + checks + " release checks across early and resumed visits");
    }

    private static int run(int visit, boolean timeout, int stop) {
        var gate = new Gate(stop);
        PlanningBudget budget = new PlanningBudget(timeout ? 1 : 0, 20_000_000, 64L << 20,
                () -> !timeout && gate.getAsBoolean(), () -> timeout && gate.getAsBoolean() ? 2_000_000L : 0L);
        gate.budget = budget;
        var random = new Random(810085);
        var recipes = new ArrayList<GraphRecipe<String>>();
        var stock = new LinkedHashMap<String, Long>();
        var demand = new LinkedHashMap<String, Long>();
        for (int i = 0; i < 24; i++) {
            stock.put("raw" + i, 1L);
            int chosen = random.nextInt(3);
            long a = 1 + random.nextInt(1000), b = 1 + random.nextInt(1000);
            for (int c = 0; c < 3; c++) {
                var outputs = Map.of("a" + c, a, "b" + c, b);
                String id = "r" + i + "c" + c;
                recipes.add(new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>("raw" + i, 1)), outputs));
                if (c == chosen) outputs.forEach((key, value) -> demand.merge(key, value, Long::sum));
            }
        }
        recipes.add(new GraphRecipe<>("finish", "finish", demand.entrySet().stream()
                .map(e -> new GraphRecipe.Slot<>(e.getKey(), e.getValue())).toList(), Map.of("goal", 1L)));
        var compiler = new GraphCompiler<>(recipes);
        try (var search = new IntegerCountSearch<>(compiler, "goal", 1, stock, Map.of(), Set.of(), Set.of(), false, true,
                budget, 0, null, false)) {
            for (int i = 1; i < visit; i++)
                if (search.step()) throw new AssertionError("model settled before visit " + visit);
            gate.initial = budget.searchTicks();
            gate.active = true;
            search.step();
            if (stop != 0) throw new AssertionError("missed cutoff " + visit + "/" + stop);
        } catch (CancellationException expected) {
            if (timeout || !gate.fired) throw expected;
        } catch (PlanningBudget.Exhausted expected) {
            if (!timeout || !gate.fired || expected.limit() != PlanningBudget.Limit.TIMEOUT) throw expected;
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("leaked " + budget.reservedBytes());
        return gate.positions;
    }
}
