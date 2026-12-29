// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.*;
import java.util.concurrent.CancellationException;

import static org.cgse.core.MissingMaterialExpansionTest.*;

/** A different initial loan can require a different order, or different counts. */
public final class SeedOrderReuseTest {
    private static final Map<String, Long> REQUIRED = Map.of("A", 1L);

    private static GraphPlan<String> chain(int length, List<GraphRecipe<String>> rules, Map<String, Long> stock) {
        rules.add(recipe("make", Map.of("A", 1L, "fuel", 1L), Map.of("B", 1L)));
        String place = "B";
        for (int i = 0; i < length - 2; i++) {
            var next = "link" + i;
            rules.add(recipe(next, Map.of(place, 1L), Map.of(next, 1L)));
            place = next;
        }
        var cycle = new ArrayList<PlanStep>();
        cycle.add(new PlanStep.Batch("return", 1));
        rules.forEach(r -> cycle.add(new PlanStep.Batch(r.id(), 1)));
        rules.add(recipe("return", Map.of(place, 1L), Map.of("A", 2L)));
        rules.add(recipe("finish", Map.of("A", 10L), Map.of("G", 1L)));
        var loop = new PlanStep.Repeat(new PlanStep.Sequence(cycle), 11);
        var word = new PlanStep.Sequence(List.of(loop, new PlanStep.Batch("finish", 1)));
        return new GraphPlan<>("G", 1, true, word, index(rules), Map.of(place, 1L, "fuel", 11L),
                Map.of("A", 1L, place, 1L), Map.of(place, 1L, "fuel", 11L - stock.get("fuel")),
                GraphPlan.Result.MISSING_INPUT, 0, 0);
    }

    private static int rotate(int length, long fuel, boolean reverse, int stop, long limit) {
        var stock = Map.of("fuel", fuel);
        var rules = new ArrayList<GraphRecipe<String>>();
        var plan = chain(length, rules, stock);
        verify(plan, stock);
        if (reverse) Collections.reverse(rules);
        var b = budget(limit);
        int steps = 0;
        var search = new SeedOptimization<>(new GraphCompiler<>(rules), plan, stock,
                REQUIRED, Set.of(), Set.of(), true, b);
        try (search) {
            while (true) {
                if (steps == stop) b.cancel();
                if (search.step()) break;
                steps++;
            }
            check(stop < 0, "ignored cancellation");
            var result = search.result();
            verify(result, stock);
            check(result.seeds().equals(REQUIRED), result.seeds());
            check(result.seedOptimality().quantitiesParetoProven(), result.seedOptimality());
            check(result.missing().keySet().equals(Set.of("A", "fuel")) && result.missing().get("A") == 1 &&
                    result.missing().get("fuel") <= 11 - fuel, result.missing());
        } catch (CancellationException cancelled) {
            check(steps == stop, "unexpected cancellation");
            verify(search.result(), stock);
        } catch (PlanningBudget.Exhausted exhausted) {
            if (limit == 50_000 || exhausted.limit() != PlanningBudget.Limit.SEARCH_LIMIT) throw exhausted;
            verify(search.result(), stock);
        } finally {
            check(b.reservedBytes() == 0, "loan order leaked at " + steps);
            search.close();
            check(b.reservedBytes() == 0, "repeated close at " + steps);
        }
        return steps;
    }

    private static void differentCounts(boolean exclude) {
        var seed = Map.of("A", 1L, "tool", 1L);
        var old = recipe("old", seed, Map.of("A", 1L, "tool", 1L, "P", 1L));
        var finish = recipe("finish", Map.of("P", 1L), Map.of("G", 1L));
        var replacement = recipe("new", Map.of("A", 2L), Map.of("A", 2L, "G", 1L));
        var word = new PlanStep.Sequence(List.of(new PlanStep.Batch(old.id(), 1), new PlanStep.Batch(finish.id(), 1)));
        var plan = new GraphPlan<>("G", 1, true, word, index(List.of(old, finish)),
                seed, seed, seed, GraphPlan.Result.MISSING_INPUT, 0, 0);
        var b = budget(50_000);
        try (var search = new SeedOptimization<>(new GraphCompiler<>(List.of(old, finish, replacement)), plan,
                Map.of(), REQUIRED, Set.of(), exclude ? Set.of(replacement.id()) : Set.of(), true, b)) {
            while (!search.step()) {}
            var result = search.result();
            verify(result, Map.of());
            // One mandatory unit is not a proof that a second cannot be borrowed.
            check(result.seeds().equals(exclude ? seed : Map.of("A", 2L)), result.seeds());
            check(result.seedOptimality().cardinalityProven(), result.seedOptimality());
        }
        check(b.reservedBytes() == 0, "other counts leaked");
    }

    public static void main(String[] args) {
        for (int n : new int[] {3, 4}) for (boolean reverse : List.of(false, true))
            for (long fuel : new long[] {0, 9}) rotate(n, fuel, reverse, -1, 50_000);
        int stops = rotate(4, 0, false, -1, 50_000);
        for (int stop = 0; stop < stops; stop++) rotate(4, 0, false, stop, 50_000);
        for (long work = 1; work <= 1024; work *= 2) rotate(4, 0, false, -1, work);
        differentCounts(true);
        differentCounts(false);
        System.out.println("SeedOrderReuseTest: 8 chain orders, 2 source domains, " + stops + " cancellation points");
    }
}
