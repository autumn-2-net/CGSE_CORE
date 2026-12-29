// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Fixed production counts. Every paid two-recipe chain consumes one ore and three shared stocks. */
public final class CountChainReceiptTest {
    private static final int LINES = 110;
    private static final long LOT = 1000, ORDER = LINES * LOT;

    public static void main(String[] args) {
        for (boolean reverse : new boolean[] {false, true}) {
            long paid = run(4_000_000, reverse);
            if (run(paid, reverse) != paid) throw new AssertionError("Budget changed the route");
            try {
                run(paid - 1, reverse);
                throw new AssertionError("Accepted an unpaid suffix");
            } catch (PlanningBudget.Exhausted stop) {
                if (stop.limit() != PlanningBudget.Limit.SEARCH_LIMIT) throw stop;
            }
        }
        System.out.println("CountChainReceiptTest PASS");
    }

    private static long run(long limit, boolean reverse) {
        var stock = new LinkedHashMap<String, Long>(Map.of("water", ORDER, "flux", ORDER, "coal", ORDER));
        var lines = new ArrayList<GraphRecipe<String>>();
        for (int i = 0; i < LINES; i++) {
            stock.put("ore" + i, LOT);
            lines.add(new GraphRecipe<>("wash" + i, "wash" + i, List.of(new GraphRecipe.Slot<>("ore" + i, 1),
                    new GraphRecipe.Slot<>("water", 1), new GraphRecipe.Slot<>("flux", 1)), Map.of("mix" + i, 1L)));
            lines.add(new GraphRecipe<>("smelt" + i, "smelt" + i, List.of(new GraphRecipe.Slot<>("mix" + i, 1),
                    new GraphRecipe.Slot<>("coal", 1)), Map.of("plate", 1L)));
        }
        if (reverse) Collections.reverse(lines);
        var b = new PlanningBudget(0, limit, 1_000_000, 0, 64L << 20, () -> false, System::nanoTime, true);
        var counts = new BigInteger[lines.size()];
        Arrays.fill(counts, BigInteger.valueOf(LOT));
        try (var model = CountScheduleInput.fixed(lines, Map.of("plate", BigInteger.valueOf(ORDER)), stock, Set.of(), b)) {
            try (var chain = new CountChainSchedule<>(model, counts, b)) {
                try {
                    while (!chain.step()) {}
                } catch (PlanningBudget.Exhausted stop) {
                    if (chain.witness() != null) throw new AssertionError("incomplete sequence");
                    throw stop;
                }
                if (chain.witness() == null) throw new AssertionError("fully funded schedule discarded");
                var recipes = new LinkedHashMap<String, GraphRecipe<String>>();
                for (var recipe : lines) recipes.put(recipe.id(), recipe);
                if (!PlanVerifier.initial(chain.witness(), recipes, "plate", ORDER, Map.of()).equals(stock))
                    throw new AssertionError("incorrect startup inventory");
                var actual = new HashMap<String, Long>();
                accumulate(chain.witness(), 1, actual);
                if (actual.size() != lines.size() || actual.values().stream().anyMatch(n -> n != LOT))
                    throw new AssertionError("incorrect recipe counts");
                return b.searchWork();
            }
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("leak " + b.reservedBytes());
        }
    }

    private static void accumulate(PlanStep step, long times, Map<String, Long> counts) {
        if (step instanceof PlanStep.Batch batch) counts.merge(batch.recipe(), batch.runs() * times, Long::sum);
        else if (step instanceof PlanStep.Repeat repeat) accumulate(repeat.body(), times * repeat.times(), counts);
        else for (var child : ((PlanStep.Sequence) step).children()) accumulate(child, times, counts);
    }
}
