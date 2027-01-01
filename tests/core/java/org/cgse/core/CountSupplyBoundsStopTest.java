// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** Compare a direct stock proof and its supply owner at every paid
 * boundary. The first deficit need not be a complete price or bill. */
public final class CountSupplyBoundsStopTest {
    private static final long WORK = 2_000_000;

    private record Order(List<GraphRecipe<String>> recipes, String target, Map<String, Long> stock,
                         boolean shortStock, boolean fractional) {}

    private record Receipt(long work, boolean blocked, boolean complete, boolean priced) {}

    private static Receipt solve(Order order, long limit, boolean owner, boolean timeout) {
        var compiler = new GraphCompiler<>(order.recipes());
        var watch = new PlanningBudget[1];
        var b = watch[0] = new PlanningBudget(timeout ? 1 : 0, timeout ? WORK : limit, WORK,
                0, 64L << 20, () -> false,
                () -> watch[0] != null && watch[0].searchWork() >= limit ? 2_000_001 : 1);
        var stop = timeout ? PlanningStatus.Stop.TIMEOUT : PlanningStatus.Stop.SEARCH_LIMIT;
        try {
            if (owner) try (var search = new CountSupplySearch<>(compiler, order.target(), 1,
                    order.stock(), Set.of(), false, b, 1L)) {
                boolean complete = false;
                try {
                    while (!search.step()) {}
                    complete = true;
                } catch (PlanningBudget.Exhausted e) {
                    if (e.limit() != stop) throw e;
                }
                var plan = search.result();
                if (plan != null) {
                    if (plan.status().executable() == order.shortStock())
                        throw new AssertionError("premature or unfunded bill");
                    PlanVerifier.verifyRuntimeInventory(plan.status().executable() ? plan : plan.fundedForVerification());
                }
                return new Receipt(b.searchWork(), search.blocked(), complete, search.tight());
            }
            try (var model = RecipeCountModel.forProofs(compiler, order.target(), 1, order.stock(),
                    Map.of(), Set.of(), Set.of(), true, b);
                 var floors = new CountSupplyBounds(model, b)) {
                boolean complete = false;
                try {
                    while (!floors.step()) {}
                    complete = true;
                } catch (PlanningBudget.Exhausted e) {
                    if (e.limit() != stop) throw e;
                }
                return new Receipt(b.searchWork(), floors.blocked(), complete, floors.tightPurchases() > 0);
            }
        } catch (PlanningBudget.Exhausted e) {
            if (e.limit() != stop) throw e;
            return new Receipt(b.searchWork(), false, false, false);
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("supply storage " + b.reservedBytes());
        }
    }

    private static void check(Order order) {
        var floor = solve(order, WORK, false, false);
        var full = solve(order, WORK, true, false);
        if (!floor.complete() || !full.complete() || floor.blocked() != order.shortStock() ||
                full.blocked() != order.shortStock()) throw new AssertionError(order + " " + floor + " " + full);
        for (boolean timeout : List.of(false, true)) {
            boolean proved = false;
            for (long cap = 1; cap <= floor.work(); cap++) {
                var direct = solve(order, cap, false, timeout);
                var visible = solve(order, cap, true, timeout);
                if (direct.blocked() && !visible.blocked() || visible.priced() && !direct.complete() ||
                        proved && !visible.blocked() || !order.shortStock() && visible.blocked())
                    throw new AssertionError(order + " cap=" + cap + " " + direct + " " + visible);
                if (direct.blocked() && !proved) {
                    if (order.fractional() && (direct.complete() || direct.priced()))
                        throw new AssertionError("lost the fractional proof on price correction");
                    proved = true;
                }
            }
            if (proved != order.shortStock()) throw new AssertionError("lost original stock proof");
        }
        System.out.println(order.target() + " stock=" + order.stock() + " floor=" + floor + " final=" + full);
    }

    public static void main(String[] args) {
        var make = new GraphRecipe<>("make", "make", List.of(new GraphRecipe.Slot<>("raw", 1),
                new GraphRecipe.Slot<>("fuel", 1)), Map.of("part", 1L));
        check(new Order(List.of(make), "part", Map.of(), true, false));
        check(new Order(List.of(make), "part", Map.of("raw", 1L), true, false));
        check(new Order(List.of(make), "part", Map.of("raw", 1L, "fuel", 1L), false, false));
        // Each product costs at least ten total units. Only eight are
        // present unless the first pure route is funded.
        var recipes = new ArrayList<GraphRecipe<String>>();
        recipes.add(new GraphRecipe<>("a", "a", List.of(new GraphRecipe.Slot<>("a", 10)), Map.of("P", 1L)));
        recipes.add(new GraphRecipe<>("b", "b", List.of(new GraphRecipe.Slot<>("b", 10)), Map.of("P", 1L)));
        recipes.add(new GraphRecipe<>("mixed", "mixed", List.of(new GraphRecipe.Slot<>("a", 7),
                new GraphRecipe.Slot<>("b", 7)), Map.of("P", 1L)));
        recipes.add(new GraphRecipe<>("ship", "ship", List.of(new GraphRecipe.Slot<>("P", 1)), Map.of("goal", 1L)));
        for (int i = 0; i < 2; i++) {
            check(new Order(recipes, "goal", Map.of("a", 4L, "b", 4L), true, true));
            check(new Order(recipes, "goal", Map.of("a", 10L, "b", 4L), false, true));
            Collections.reverse(recipes);
        }
    }
}
