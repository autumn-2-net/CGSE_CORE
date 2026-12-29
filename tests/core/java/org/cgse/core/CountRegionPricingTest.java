// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

public final class CountRegionPricingTest {
    public static void main(String[] args) {
        for (int feed = 0; feed <= 14; feed++)
            for (int wanted = 1; wanted <= 7; wanted++) for (boolean external : List.of(false, true)) {
                // Each net b needs two firings of make. This is a count
                // relaxation. At least one b is also needed to start.
                var make = new GraphRecipe<>("make", "make",
                        List.of(new GraphRecipe.Slot<>("a",1), new GraphRecipe.Slot<>("feed",1)), Map.of("b",1L));
                var grow = new GraphRecipe<>("grow", "grow", List.of(new GraphRecipe.Slot<>("b",1)), Map.of("a",2L));
                var stock = Map.of("b",1L,"feed",(long)feed);
                var b = new PlanningBudget(0, 4096, () -> false);
                for (boolean local : List.of(true, false)) {
                    try (var region = new RecipeCountModel.Region<>(List.of(make, grow),
                            Map.of("b", BigInteger.valueOf(wanted + 1L)), stock,
                            external ? Set.of("feed") : Set.of(), b)) {
                        if (local) region.retainInputBounds();
                        while (!region.step()) { }
                        try (var model = Objects.requireNonNull(region.take());
                             var bounds = new CountSupplyBounds(model, b)) {
                            while (!bounds.step()) { }
                            boolean shortFeed = local && !external && feed < 2 * wanted;
                            if (shortFeed != bounds.blocked()) throw new AssertionError(feed + "/" + wanted);
                        }
                    }
                    if (b.reservedBytes() != 0) throw new AssertionError("Projected row leak");
                }
            }
    }
}
