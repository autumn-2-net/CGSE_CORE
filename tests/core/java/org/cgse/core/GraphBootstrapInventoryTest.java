// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;

/** Prefix funding can spend a unit once. No prefix can consume future output. */
public final class GraphBootstrapInventoryTest {
    public static void main(String[] args) {
        for (int raw : new int[]{0, 1, 2}) {
            int turns = run(raw, -1, false);
            run(raw, -1, true);
            run(raw, turns / 2, false);
        }
    }

    private static int run(int raw, int cancelAt, boolean wide) {
        var budget = new PlanningBudget(0, 1_000_000, 16L << 20, () -> false, () -> 0L);
        var parts = List.of(new GraphRecipe.Slot<>("left", 1), new GraphRecipe.Slot<>("right", 1));
        var make = new GraphRecipe<>("make", "make", parts, Map.of("left", 1L, "right", 1L, "T", 1L));
        var ore = List.of(new GraphRecipe.Slot<>("ore", 1));
        var left = new GraphRecipe<>("left", "left", ore, Map.of("left", 1L));
        var right = new GraphRecipe<>("right", "right", ore, Map.of("right", 1L));
        var compiler = new GraphCompiler<>(List.of(make, left, right));
        var request = new LinkedHashMap<String, Integer>();
        for (var key : List.of("left", "right")) request.put(key, compiler.producers(key).indexOf(make));
        var graph = compiler.compile("T", request, Set.of(), budget);
        var reserve = Map.of("left", 1L, "right", 1L);
        var original = new GraphPlan<>("T", 1, true, new PlanStep.Batch("make", 1), Map.of("make", make),
                reserve, reserve, reserve, PlanningStatus.refill(false), 0, 0);
        var amounts = new LinkedHashMap<String, BigInteger>();
        amounts.put("ore", BigInteger.valueOf(raw));
        if (wide) {
            for (int i = 0; i < 2048; i++) amounts.put("unused" + i, BigInteger.ONE.shiftLeft(66));
        }
        var stock = PlanningInventory.exactSnapshot(amounts);
        var order = new CapturedBounds.Order<>("T", 1, stock, Set.of(), Map.of(), true);
        long before = budget.reservedBytes();
        int turns = 0;
        try (var trial = new GraphBootstrap<>(compiler, graph, order, original, CatalystPolicy.MINIMAL, null,
                false, budget, 0)) {
            do {
                if (turns++ == cancelAt) budget.cancel();
            } while (trial.advance() != TaskState.FINISHED);
            if (cancelAt >= 0) throw new AssertionError("Missed cancellation");
            var result = trial.result();
            if (result.status().executable() != (raw == 2)) throw new AssertionError("Prefix stock reused or lost: " + result);
            PlanVerifier.verify(result.fundedForVerification());
            var flow = PrimitivePlanOracle.summary(result.steps(), result.recipes(), new IdentityHashMap<>());
            if (flow.need().getOrDefault("ore", BigInteger.ZERO).compareTo(BigInteger.valueOf(raw)) > 0)
                throw new AssertionError("Reused ore");
            if (!BigInteger.ONE.equals(flow.delta().get("T"))) throw new AssertionError("Wrong target flow");
            if (raw == 2 && !BigInteger.valueOf(-2).equals(flow.delta().get("ore")))
                throw new AssertionError("Missing physical debit");
        } catch (CancellationException stopped) {
            if (cancelAt < 0) throw stopped;
        } finally {
            if (budget.reservedBytes() != before) throw new AssertionError("Bootstrap workspace leaked");
            if (wide && !PlanningInventory.exactAmount(stock, "unused0").equals(amounts.get("unused0")))
                throw new AssertionError("Wide stock was narrowed");
        }
        return turns;
    }
}
