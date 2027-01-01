// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;

/** A first preview may still be improved by settling a later fixed word. */
public final class CountBillSettlementTest {
    private enum Stop { NONE, CANCEL, WORK }

    private static void check(boolean shorted, Stop stop) {
        int n = shorted ? 43 : 73;
        int work = shorted ? 262_144 : 360_448;
        var random = new Random(shorted ? 0 : 2);
        var stock = new LinkedHashMap<String, Long>();
        var totals = new LinkedHashMap<String, Long>();
        var recipes = new ArrayList<GraphRecipe<String>>();
        for (int i = 0; i < n; i++) {
            // Both choices return the same marker. Consuming all raw stock
            // in this split exactly satisfies the final recipe. Taking one
            // r0 away forces a deficit of one m0, only restored via r0.
            int runs = 2 + random.nextInt(3), left = random.nextInt(runs + 1);
            String raw = "r" + i, marker = "m" + i;
            stock.put(raw, runs - (shorted && i == 0 ? 1L : 0L));
            totals.put(marker, (long) runs);
            var weight = new int[]{1 + random.nextInt(4), 1 + random.nextInt(4)};
            for (int side = 0; side < 2; side++) {
                String id = "v" + i + side;
                var output = new LinkedHashMap<String, Long>();
                output.put(marker, 1L);
                for (int j = 0; j < weight.length; j++) {
                    String key = "z" + side + "_" + j;
                    output.put(key, (long) weight[j]);
                    totals.merge(key, (long) (side == 0 ? left : runs - left) * weight[j], Long::sum);
                }
                recipes.add(new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(raw, 1)), output));
            }
        }
        var inputs = new ArrayList<GraphRecipe.Slot<String>>();
        totals.forEach((key, wanted) -> inputs.add(new GraphRecipe.Slot<>(key, wanted)));
        recipes.add(new GraphRecipe<>("finish", "finish", inputs, Map.of("T", 1L)));
        Collections.shuffle(recipes, random);

        var b = new PlanningBudget(0, work, work, 8192L, 32L << 20, () -> false, System::nanoTime);
        try (var search = new CountSupplySearch<>(new GraphCompiler<>(recipes), "T", 1, stock, Set.of(),
                false, b, System.nanoTime())) {
            GraphPlan<String> retained = null;
            // Halt immediately after the first paid word is available.
            // Later trials may already have improved it at a fixed work offset.
            boolean interrupted = false;
            try {
                while (!search.step()) {
                    var receipt = search.result();
                    if (receipt == null || receipt.status().executable() || stop == Stop.NONE ||
                            retained != null) continue;
                    retained = receipt;
                    if (stop == Stop.CANCEL) b.cancel();
                    else b.charge(b.remainingWork());
                }
            } catch (CancellationException expected) {
                if (stop != Stop.CANCEL) throw expected;
                interrupted = true;
            } catch (PlanningBudget.Exhausted expected) {
                if (stop != Stop.WORK || expected.limit() != PlanningStatus.Stop.SEARCH_LIMIT) throw expected;
                interrupted = true;
            }
            var result = search.result();
            if (result == null || search.blocked() != shorted) throw new AssertionError("receipt scope");
            if (stop == Stop.NONE) {
                var need = shorted ? Map.of("r0", BigInteger.ONE) : Map.<String, BigInteger>of();
                if (!result.missingExact().equals(need)) throw new AssertionError(result.missingExact().toString());
            } else if (!interrupted || retained != result) throw new AssertionError("lost incumbent " + stop);
            PlanVerifier.verify(result.fundedForVerification());
            b.release(search.takeCharge());
        }
        if (b.reservedBytes() != 0) throw new AssertionError("leaked receipt");
    }

    public static void main(String[] args) {
        for (boolean missing : new boolean[]{true, false})
            for (Stop stop : Stop.values()) check(missing, stop);
    }
}
