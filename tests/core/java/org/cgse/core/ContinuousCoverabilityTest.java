// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Stop during admission, construction and pivoting, including before assignment to the caller. */
public final class ContinuousCoverabilityTest {
    private static PlanningBudget budget(long limit) {
        return new PlanningBudget(0, limit, limit, 8192, 16L << 20, () -> false, System::nanoTime, true);
    }

    private static void check(Map<String, Long> stock, ContinuousCoverability.Result expected) {
        var loop = new GraphRecipe<>("loop", "loop",
                List.of(new GraphRecipe.Slot<>("A", 1), new GraphRecipe.Slot<>("fuel", 1)),
                Map.of("B", 1L, "T", 1L));
        var back = new GraphRecipe<>("back", "back",
                List.of(new GraphRecipe.Slot<>("B", 1)), Map.of("A", 1L));
        var owner = budget(100_000);
        try (var model = RecipeCountModel.forShell(List.of(loop, back), Map.of("T", BigInteger.TWO),
                stock, Set.of(), owner)) {
            for (long limit : new long[]{1, 2, 4, 8, 16, 32, 64, 128, 256, 512, 100_000}) {
                var b = budget(limit);
                try (var probe = new ContinuousCoverability<>(model, b)) {
                    while (!probe.step()) {}
                    if (probe.result() != expected && (limit == 100_000 ||
                            probe.result() != ContinuousCoverability.Result.UNKNOWN))
                        throw new AssertionError("Unexpected " + probe.result() + " at " + limit);
                } catch (PlanningBudget.Exhausted exhausted) {
                    if (exhausted.limit() != PlanningBudget.Limit.SEARCH_LIMIT || limit == 100_000)
                        throw exhausted;
                } finally {
                    if (b.reservedBytes() != 0)
                        throw new AssertionError("Leaked " + b.reservedBytes() + " bytes at " + limit);
                }
            }
        }
        if (owner.reservedBytes() != 0) throw new AssertionError("Model leak");
    }

    public static void main(String[] args) {
        check(Map.of("fuel", 2L), ContinuousCoverability.Result.BLOCKED);
        check(Map.of("fuel", 2L, "B", 1L), ContinuousCoverability.Result.POSSIBLE);
        check(Map.of("fuel", 1L, "A", 1L), ContinuousCoverability.Result.BLOCKED);
    }
}
