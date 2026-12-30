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
        transfers();
    }

    // Two legal ways to lose or move a unit can never create one.
    // Adding a funded positive column invalidates this local cut,
    // as does deleting the input row by granting external supply.
    private static void transfers() {
        var move = new GraphRecipe<>("move", "move",
                List.of(new GraphRecipe.Slot<>("x", 1)), Map.of("y", 1L));
        var back = new GraphRecipe<>("back", "back",
                List.of(new GraphRecipe.Slot<>("y", 1)), Map.of("x", 1L));
        var loss = new GraphRecipe<>("loss", "loss",
                List.of(new GraphRecipe.Slot<>("x", 2)), Map.of("y", 1L));
        var grow = new GraphRecipe<>("grow", "grow",
                List.of(new GraphRecipe.Slot<>("x", 1)), Map.of("y", 2L));
        var available = BigInteger.ONE.shiftLeft(256);
        for (boolean enabled : List.of(false, true))
            for (boolean outside : List.of(false, true))
                for (int extra = 0; extra <= 1; extra++)
                    for (int order = 0; order < 5; order++) {
                        var recipes = new ArrayList<>(List.of(move, back, loss));
                        if (enabled) recipes.add(grow);
                        Collections.shuffle(recipes, new Random(order));
                        var budget = new PlanningBudget(0, 4096, () -> false);
                        var goal = Map.of("y", available.add(BigInteger.valueOf(extra)));
                        try (var trial = new CountOpeningBounds<>(recipes, goal, Map.of("x", available),
                                outside ? Set.of("x") : Set.of(), budget)) {
                            while (!trial.step()) { }
                            // With growth, one grow and available-1 move; with external
                            // supply, repeat move. Otherwise every firing loses or moves.
                            if (trial.blocked() != (extra > 0 && !enabled && !outside))
                                throw new AssertionError("Transfer bound " + recipes + "/" + outside + "/" + extra);
                        }
                        if (budget.reservedBytes() != 0) throw new AssertionError("Leaked opening bound");
                    }
    }
}
