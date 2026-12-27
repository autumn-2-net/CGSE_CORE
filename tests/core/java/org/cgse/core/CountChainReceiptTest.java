// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Fixed production counts. Every paid two-recipe chain consumes one ore and three shared stocks. */
public final class CountChainReceiptTest {
    private static final int LINES = 110;
    private static final long LOT = 1000, ORDER = LINES * LOT;
    private record Meter(long setup, long finished) {}

    public static void main(String[] args) {
        for (String mode : args.length == 0 ? "control paid partial reversecontrol reverse reversepartial".split(" ") : args) sample(mode);
        System.out.println("CountChainReceiptTest PASS");
    }

    private static void sample(String mode) {
        boolean reverse = mode.contains("reverse");
        var full = run(4_000_000, reverse, false);
        if (mode.contains("control")) return;
        if (full.finished <= 4096 || full.finished > 131_072) throw new AssertionError("outside chain quota");
        boolean partial = mode.contains("partial");
        run(full.setup + (full.finished - (partial ? 1 : 0)) * 16, reverse, partial);
    }

    private static Meter run(long limit, boolean reverse, boolean partial) {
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
            long setup = b.searchWork(), finished = 0;
            try (var chain = new CountChainSchedule<>(model, counts, b)) {
                boolean done;
                do {
                    long start = b.searchWork();
                    done = chain.step();
                    // Every real chain checks both recipes, funded inputs and held changes.
                    // The tail's exhausted one-recipe calls each take only two checks.
                    if (b.searchWork() - start > 2) finished = b.searchWork() - setup;
                } while (!done);
                System.out.println("limit=" + limit + " setup=" + setup + " funded=" + finished + " spent=" +
                        (b.searchWork() - setup) + " remaining=" + b.remainingWork() + " plan=" + (chain.witness() != null));
                if (partial) {
                    if (chain.witness() != null) throw new AssertionError("incomplete sequence");
                } else {
                    if (chain.witness() == null) throw new AssertionError("fully funded schedule discarded");
                    var recipes = new LinkedHashMap<String, GraphRecipe<String>>();
                    for (var recipe : lines) recipes.put(recipe.id(), recipe);
                    if (!PlanVerifier.initial(chain.witness(), recipes, "plate", ORDER, Map.of()).equals(stock))
                        throw new AssertionError("incorrect startup inventory");
                    var actual = new HashMap<String, Long>();
                    accumulate(chain.witness(), 1, actual);
                    if (actual.size() != lines.size() || actual.values().stream().anyMatch(n -> n != LOT))
                        throw new AssertionError("incorrect recipe counts");
                }
                return new Meter(setup, finished);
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
