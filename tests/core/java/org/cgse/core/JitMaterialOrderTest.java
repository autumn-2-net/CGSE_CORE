// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

/** Compare reordered partial payments with an expanded, independently costed word. */
public final class JitMaterialOrderTest {
    private record Debit(String recipe, long cost, long through) {}

    private static GraphRecipe<String> recipe(String id, String in, long count, String out, long made) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(in, count)), Map.of(out, made));
    }

    public static void main(String[] args) {
        var random = new Random(4179283);
        for (int width : new int[]{2, 3, 4, 5, 7, 8, 9, 13, 16, 17, 41}) {
            for (int rep = 0; rep < 4; rep++) simulate(width, random);
        }
        System.out.println("JitMaterialOrderTest PASS");
    }

    private static void simulate(int width, Random random) {
        var recipes = new LinkedHashMap<String, GraphRecipe<String>>();
        var turn = new ArrayList<PlanStep>();
        var order = new ArrayList<String>();
        long charge = 0;
        for (int i = 0; i < width; i++) {
            String id = "r" + i;
            int cost = 1 + random.nextInt(8), repeats = 1 + random.nextInt(5);
            recipes.put(id, recipe(id, "x", cost, "y", 1));
            charge += (long) cost * repeats;
            for (int j = 0; j < repeats; j++) {
                order.add(id);
                turn.add(new PlanStep.Batch(id, 1));
            }
        }
        recipes.put("return", recipe("return", "y", order.size(), "x", charge));
        turn.add(new PlanStep.Batch("return", 1));
        int turns = 7;
        var word = new PlanStep.Repeat(new PlanStep.Sequence(turn), turns);
        long initial = charge + random.nextLong(charge);
        var frontier = new JitMaterialFrontier<>(word, PlanCountComputation.of(word), recipes,
                k -> k.equals("x") ? initial : 0L, new JitOptimizer<>(recipes));
        var live = new ArrayList<Debit>();
        long through = 0;
        for (int round = 0; round < turns; round++) for (var id : order) {
            long cost = recipes.get(id).inputs().get("x");
            through += cost;
            live.add(new Debit(id, cost, through));
        }

        long funds = initial, x = initial, y = 0;
        var parked = new HashSet<String>();
        var wakes = new HashSet<String>();
        int returns = turns;
        while (!live.isEmpty() || returns > 0) {
            // Removing a run out of order is safe if the entire original
            // prefix is funded, or if no other unpaid recipe precedes it.
            var admitted = new LinkedHashMap<String, Integer>();
            Set<String> seen = new HashSet<>();
            for (var d : live) {
                seen.add(d.recipe());
                if (d.through() <= funds || seen.size() == 1) admitted.merge(d.recipe(), 1, Integer::sum);
            }
            parked.retainAll(admitted.keySet());
            if (!wakes.equals(parked)) throw new AssertionError("wake " + wakes + " expected " + parked);
            parked.clear();
            wakes.clear();
            var choices = new ArrayList<String>();
            for (String id : seen) {
                boolean ready = frontier.ready(id);
                if (ready != admitted.containsKey(id)) throw new AssertionError("eligibility " + id);
                if (!ready) {
                    parked.add(id);
                    continue;
                }
                int left = 0;
                for (var d : live) if (d.recipe().equals(id)) left++;
                long limit = frontier.limit(id, left, k -> 0, Long.MAX_VALUE);
                if (limit != admitted.get(id)) throw new AssertionError("grant " + id + " " + limit + " vs " + admitted.get(id));
                if (x >= recipes.get(id).inputs().get("x")) choices.add(id);
            }
            if (y >= order.size() && returns > 0) choices.add("return");
            if (choices.isEmpty()) throw new AssertionError("stalled");
            String run = choices.get(random.nextInt(choices.size()));
            if (run.equals("return")) {
                x += charge;
                funds += charge;
                y -= order.size();
                frontier.accepted(run, 1, --returns == 0, wakes::add);
            } else {
                int cap = (int) Math.min(admitted.get(run), x / recipes.get(run).inputs().get("x"));
                int grant = 1 + random.nextInt(cap);
                int count = 0;
                for (var it = live.iterator(); it.hasNext();) {
                    var d = it.next();
                    if (d.recipe().equals(run) && ++count <= grant) {
                        x -= d.cost();
                        y++;
                        it.remove();
                    }
                }
                frontier.accepted(run, grant, count == grant, wakes::add);
            }
        }
        if (y != 0 || x != initial || !PlanCountComputation.of(frontier.snapshot()).isEmpty())
            throw new AssertionError("lost material");
    }
}
