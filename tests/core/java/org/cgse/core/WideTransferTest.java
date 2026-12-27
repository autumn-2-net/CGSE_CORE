// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** The transfer limit applies after subtracting stock and splitting funding. */
public final class WideTransferTest {
    private static final BigInteger MAX = BigInteger.valueOf(Long.MAX_VALUE);
    private static final BigInteger PLUS = MAX.add(BigInteger.ONE);

    private static void split(BigInteger need, BigInteger held, BigInteger external) {
        var missing = need.subtract(held).max(BigInteger.ZERO);
        var emitted = missing.min(external);
        var take = missing.subtract(emitted);
        boolean fits = emitted.bitLength() <= 63 && take.bitLength() <= 63;
        try {
            var order = PlanningInventory.requirements(
                    PlanningInventory.exactSnapshot(Map.of("A", need)),
                    PlanningInventory.exactSnapshot(Map.of("A", held)),
                    PlanningInventory.exactSnapshot(Map.of("A", external)));
            if (!fits || !order.needed().equals(take.signum() == 0 ? Map.of() : Map.of("A", take.longValueExact())) ||
                    !order.emitted().equals(emitted.signum() == 0 ? Map.of() : Map.of("A", emitted.longValueExact())))
                throw new AssertionError(List.of(need, held, external, order));
        } catch (ArithmeticException failure) {
            if (fits) throw failure;
        }
    }

    private static void requireRangeCheck(Runnable input) {
        try { input.run(); }
        catch (IllegalArgumentException expected) { return; }
        throw new AssertionError("accepted a truncated physical amount");
    }

    public static void main(String[] args) {
        var samples = List.of(BigInteger.ZERO, BigInteger.ONE, MAX.subtract(BigInteger.ONE), MAX,
                PLUS, PLUS.add(BigInteger.ONE), MAX.shiftLeft(1), PLUS.shiftLeft(1));
        for (var need : samples) for (var held : samples)
            for (var external : samples) split(need, held, external);

        var recipe = new GraphRecipe<>("a", "a", List.of(new GraphRecipe.Slot<>("R", 1)), Map.of("A", 1L));
        var recipes = Map.of("a", recipe);
        var step = new PlanStep.Batch("a", 1);
        var exact = PlanningInventory.exactSnapshot(Map.of("A", PLUS));
        var funding = PlanVerifier.initialExact(step, recipes, "A", 1, exact);
        if (!funding.equals(Map.of("R", BigInteger.ONE, "A", PLUS))) throw new AssertionError(funding);
        try {
            PlanVerifier.initial(step, recipes, "A", 1, exact);
            throw new AssertionError("underfunded one transfer");
        } catch (ArithmeticException expected) { }
        requireRangeCheck(() -> new GraphPlan<>("A", 1, true, step, recipes, funding, exact,
                Map.of(), GraphPlan.Result.FEASIBLE, 0, 0));
        requireRangeCheck(() -> new ResourceLedger<>(exact));
        requireRangeCheck(() -> new GraphRecipe<>("b", "b", List.of(), exact));
        var b = new PlanningBudget(0, 50_000L, () -> false);
        var catalog = new CapturedCatalog<String>(List.of(), true);
        requireRangeCheck(() -> catalog.begin("A", 1, Map.of(), Set.of(), exact, true, false, b));
        if (b.reservedBytes() != 0) throw new AssertionError("retained workspace");
    }
}
