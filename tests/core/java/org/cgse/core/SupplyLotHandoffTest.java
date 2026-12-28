// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;

/** A shared intermediate feeds both the direct demand and the converter. */
public final class SupplyLotHandoffTest {
    private static final long MEMORY = 32L << 20;
    private enum Mode { NORMAL, REFUSE, CANCEL }

    private static GraphRecipe<String> row(String name, Map<String, Long> in, Map<String, Long> out) {
        var slots = new ArrayList<GraphRecipe.Slot<String>>();
        in.forEach((key, quantity) -> slots.add(new GraphRecipe.Slot<>(key, quantity, slots.size())));
        return new GraphRecipe<>(name, name, slots, out);
    }

    private static void run(long demand, long yield, int shift, Mode mode) throws ReflectiveOperationException {
        var inputs = new LinkedHashMap<String, Long>();
        inputs.put("A", demand);
        inputs.put("B", 1L);
        inputs.put("R", 5L);
        var both = new LinkedHashMap<String, Long>();
        both.put("A", 1L);
        both.put("B", 1L);
        var recipes = new ArrayList<>(List.of(
                row("finish", inputs, Map.of("T", 1L)),
                row("both", Map.of("U", 1L), both),
                row("convert", Map.of("B", 1L), Map.of("A", yield)),
                row("feed", Map.of("R", 3L, "Q", 1L), Map.of("U", 1L))));
        Collections.rotate(recipes, shift);
        var budget = new PlanningBudget(0, 60_000_000, MEMORY, () -> false, System::nanoTime);
        var suspended = CountSupplySearch.class.getDeclaredField("deferred");
        suspended.setAccessible(true);
        boolean entered = false;
        long held = 0;
        try (var trial = new CountSupplySearch<>(new GraphCompiler<>(recipes), "T", 1,
                Map.of("R", 1L, "Q", 10 * demand), Set.of(), true, budget, System.nanoTime())) {
            while (!trial.step()) {
                if (suspended.get(trial) != null) {
                    if (entered) continue;
                    entered = true;
                    if (mode == Mode.CANCEL) budget.cancel();
                    if (mode == Mode.REFUSE) {
                        held = MEMORY - budget.reservedBytes();
                        budget.reserve(held);
                    }
                } else if (held != 0) {
                    budget.release(held);
                    held = 0;
                }
            }
            if (mode == Mode.CANCEL || !entered) throw new AssertionError("missed handoff");
            var paid = Objects.requireNonNull(trial.result(), "failed to resume original route");
            // x lots can supply at most x + yield * (x - 1) units of A
            // after setting aside one B. The final push costs 5 more R.
            long x = (demand + 2 * yield) / (1 + yield);
            var minimum = BigInteger.valueOf(3 * x + 4);
            if (!paid.missingExact().equals(Map.of("R", minimum))) throw new AssertionError(paid.missingExact());
            if (paid.initialExact().getOrDefault("Q", BigInteger.ZERO).compareTo(BigInteger.valueOf(10 * demand)) > 0 ||
                    paid.initialExact().getOrDefault("R", BigInteger.ZERO).compareTo(minimum.add(BigInteger.ONE)) > 0 ||
                    !Set.of("R", "Q").containsAll(paid.initialExact().keySet())) throw new AssertionError("overdraft");
            PlanVerifier.verify(new GraphPlan<>(paid.target(), paid.amount(), paid.preserveSeeds(), paid.steps(),
                    paid.recipes(), paid.initialExact(), paid.seeds(), Map.of(), GraphPlan.Result.FEASIBLE,
                    paid.searchNodes(), paid.planningNanos()));
        } catch (CancellationException cancelled) {
            if (!entered || mode != Mode.CANCEL) throw cancelled;
        } finally {
            if (held != 0) budget.release(held);
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("retained after close");
    }

    public static void main(String[] args) throws ReflectiveOperationException {
        for (int shift = 0; shift < 4; shift++) {
            run(24, 4, shift, Mode.NORMAL);
            run(100, 10, shift, Mode.NORMAL);
            run(200, 3, shift, Mode.NORMAL);
            run(677, 8, shift, Mode.NORMAL);
        }
        run(24, 4, 0, Mode.CANCEL);
        run(24, 4, 0, Mode.REFUSE);
    }
}
