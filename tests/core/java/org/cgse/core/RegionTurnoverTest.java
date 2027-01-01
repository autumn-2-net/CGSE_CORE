// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** Two feedback loops whose co-products also pay for one another and the delivery. */
public final class RegionTurnoverTest {
    private static GraphRecipe<String> rule(String id, Map<String, Long> in, Map<String, Long> out) {
        return new GraphRecipe<>(id, id, in.entrySet().stream().sorted(Map.Entry.comparingByKey())
                .map(e -> new GraphRecipe.Slot<>(e.getKey(), e.getValue())).toList(), new TreeMap<>(out));
    }

    private static final List<GraphRecipe<String>> RING = List.of(
            rule("a0", Map.of("u7", 1L, "left", 1L, "Q", 3L), Map.of("u0", 2L, "P", 6L)),
            rule("a1", Map.of("u0", 2L, "Q", 3L), Map.of("u1", 1L)),
            rule("a2", Map.of("u1", 2L), Map.of("u2", 1L)),
            rule("a3", Map.of("u2", 1L), Map.of("u3", 3L, "left", 2L)),
            rule("a4", Map.of("u3", 1L, "right", 1L, "P", 2L), Map.of("u4", 2L, "Q", 5L)),
            rule("a5", Map.of("u4", 3L, "P", 2L), Map.of("u5", 1L)),
            rule("a6", Map.of("u5", 2L), Map.of("u6", 1L)),
            rule("a7", Map.of("u6", 1L), Map.of("u7", 2L, "right", 3L)),
            rule("deliver", Map.of("P", 2L, "Q", 3L), Map.of("T", 1L)));
    private static final Map<String, Long> OPENING = new TreeMap<>(Map.of(
            "P", 2L, "Q", 6L, "left", 2L, "u2", 1L, "u3", 3L, "u4", 2L, "u5", 2L, "u6", 1L));

    private static final int[] PERIOD = {7, 6, 0, 1, 4, 5, 4, 5, 0, 1, 4, 3, 2, 8};

    private static void checkPrimitive() {
        var onHand = new TreeMap<>(OPENING);
        for (int action : PERIOD) {
            var rule = RING.get(action);
            rule.inputs().forEach((key, units) -> {
                if (onHand.merge(key, -units, Math::addExact) < 0) throw new AssertionError(key);
            });
            rule.outputs().forEach((key, units) -> onHand.merge(key, units, Math::addExact));
        }
        onHand.values().removeIf(v -> v == 0);
        if (onHand.remove("T") != 1 || !onHand.equals(OPENING)) throw new AssertionError(onHand);
    }

    private static GraphPlan<String> solve(List<GraphRecipe<String>> rows, Map<String, Long> stock, long amount) {
        var budget = new PlanningBudget(0, 131_072, 128L << 20, () -> false, System::nanoTime);
        var plan = new GraphPlanner<>(new GraphCompiler<>(rows)).plan("T", amount, stock, true, true, budget);
        if (budget.reservedBytes() != 0) throw new AssertionError("retained memory");
        return plan;
    }

    public static void main(String[] args) {
        checkPrimitive();
        for (int order = 0; order < 4; order++) {
            var rows = new ArrayList<>(RING);
            if (order > 0) Collections.shuffle(rows.subList(0, rows.size() - 1), new Random(order));
            var plan = solve(rows, OPENING, 100_003);
            if (!plan.status().executable()) throw new AssertionError("permutation " + order + " " + plan.status());
            PlanVerifier.verify(plan);
            PlanVerifier.verifyRuntimeInventory(plan);
            plan.initial().forEach((key, quantity) -> {
                if (quantity > OPENING.getOrDefault(key, 0L)) throw new AssertionError(key);
            });
        }
        // Stock pays all but one lot plus the original starters. One
        // primitive is therefore an upper bound on extra internal work.
        var stocked = new TreeMap<>(OPENING);
        long available = 100_002;
        stocked.merge("P", available * 2, Math::addExact);
        stocked.merge("Q", available * 3, Math::addExact);
        var ready = solve(RING, stocked, available + 1);
        if (!ready.status().executable()) throw new AssertionError(ready.status());
        PlanVerifier.verifyRuntimeInventory(ready);
        long inside = 0;
        for (var entry : ready.patternTimes().entrySet()) {
            if (!entry.getKey().equals("deliver")) inside = Math.addExact(inside, entry.getValue());
        }
        if (inside > PERIOD.length - 1) throw new AssertionError("opening discarded, extra firings=" + inside);

        // Removing the right loop's starters leaves the same balanced firing
        // counts but makes a4..a7 impossible to start. Q cannot be replenished.
        var cut = new TreeMap<>(OPENING);
        cut.keySet().removeAll(List.of("right", "u4", "u5", "u6"));
        var plan = solve(RING, cut, 100_003);
        if (plan.status().executable()) throw new AssertionError("unfunded loop");
        if (!plan.missingExact().isEmpty()) PlanVerifier.verifyRuntimeInventory(plan.fundedForVerification());
    }
}
