// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;

/** The final return can be counted in a net balance but may be too late to use. */
public final class CountReturnReceiptTest {
    private static PlanningBudget budget(long work) {
        return new PlanningBudget(0, work, work, 8192, 128L << 20, () -> false, System::nanoTime);
    }

    private static List<GraphRecipe.Slot<String>> slots(Object... materials) {
        var slots = new ArrayList<GraphRecipe.Slot<String>>();
        for (int i = 0; i < materials.length; i += 2)
            slots.add(new GraphRecipe.Slot<>((String) materials[i], ((Number) materials[i + 1]).longValue()));
        return slots;
    }

    private static GraphRecipe<String> make(String id, String product, long size, Object... materials) {
        return new GraphRecipe<>(id, id, slots(materials), Map.of(product, size));
    }

    private static BigInteger bound(List<GraphRecipe<String>> recipes, Map<String, Long> stock,
                                    int goal, int retained, boolean physical) {
        var b = budget(100_000);
        var seeds = retained == 0 ? Map.<String, Long>of() : Map.of("R", (long) retained);
        try (var m = RecipeCountModel.forProofs(new GraphCompiler<>(recipes), "G", goal, stock, seeds,
                Set.of(), Set.of(), true, b);
             var count = physical ? new CountSupplyBounds(m, b) :
                     new CountSupplyBounds(m.recipes.size(), m.constraints, b)) {
            while (!count.step()) {}
            return count.shortage(m.rowKeys.indexOf("P"));
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("Unreleased bounds");
        }
    }

    private record State(int raw, int feed, int credit, int finished) {}

    private record Line(int regular, int cheap, int supply, int gain, int cost, int rate, int returned,
                        boolean drain, boolean bypass) {
        List<GraphRecipe<String>> build() {
            var recipes = new ArrayList<GraphRecipe<String>>();
            recipes.add(make("supply", "M", supply, "P", regular));
            recipes.add(make("reuse", "M", gain, "R", rate, "P", cheap));
            recipes.add(new GraphRecipe<>("last", "last", slots("M", cost), Map.of("G", 1L, "R", (long) returned)));
            if (drain) recipes.add(make("useCredit", "G", 1, "R", 1));
            if (bypass) recipes.add(make("useFeed", "G", 1, "M", 1));
            return recipes;
        }

        // Enumerate individual physical firings, independent of the count solver.
        // A witness in this finite subset still upper-bounds any valid floor.
        int witness(int feed, int credit, int goal, int retained) {
            var queue = new ArrayDeque<State>();
            var seen = new HashSet<State>();
            queue.add(new State(0, feed, credit, 0));
            int best = 14;
            while (!queue.isEmpty()) {
                var s = queue.removeFirst();
                if (s.raw >= best || !seen.add(s)) continue;
                if (s.finished >= goal && s.credit >= retained) {
                    best = s.raw;
                    continue;
                }
                if (s.finished > goal + retained) continue;
                queue.add(new State(s.raw + regular, s.feed + supply, s.credit, s.finished));
                if (s.credit >= rate)
                    queue.add(new State(s.raw + cheap, s.feed + gain, s.credit - rate, s.finished));
                if (s.feed >= cost)
                    queue.add(new State(s.raw, s.feed - cost, s.credit + returned, s.finished + 1));
                if (drain && s.credit > 0)
                    queue.add(new State(s.raw, s.feed, s.credit - 1, s.finished + 1));
                if (bypass && s.feed > 0)
                    queue.add(new State(s.raw, s.feed - 1, s.credit, s.finished + 1));
            }
            return best;
        }
    }

    private static void checkBounds() {
        var unit = new Line(10, 1, 1, 1, 1, 2, 1, false, false);
        var recipes = unit.build();
        if (!bound(recipes, Map.of(), 8, 0, false).equals(valueOf(44)) ||
                !bound(recipes, Map.of(), 8, 0, true).equals(valueOf(53)) ||
                !bound(recipes, Map.of(), 8, 1, true).equals(valueOf(53)))
            throw new AssertionError("Expected 4 or 3 usable returns according to the delivery contract");
        var random = new Random(91475379);
        int witnesses = 0, stronger = 0;
        for (int i = 0; i < 3000; i++) {
            var line = new Line(1 + random.nextInt(6), 1 + random.nextInt(4), 1 + random.nextInt(3),
                    1 + random.nextInt(3), 1 + random.nextInt(3), 1 + random.nextInt(6), 1 + random.nextInt(2),
                    random.nextInt(6) == 0, random.nextInt(6) == 0);
            int feed = random.nextInt(4), credit = random.nextInt(6), goal = 1 + random.nextInt(8);
            int retained = random.nextInt(5) == 0 ? 1 + random.nextInt(2) : 0;
            int best = line.witness(feed, credit, goal, retained);
            if (best >= 14) continue;
            var stock = Map.of("M", (long) feed, "R", (long) credit);
            recipes = line.build();
            Collections.shuffle(recipes, random);
            var physical = bound(recipes, stock, goal, retained, true);
            if (physical.compareTo(valueOf(best)) > 0)
                throw new AssertionError(line + " " + stock + " " + goal + " keep " + retained +
                        " paid " + best + " lower " + physical);
            if (physical.compareTo(bound(recipes, stock, goal, retained, false)) > 0) stronger++;
            witnesses++;
        }
        if (stronger == 0) throw new AssertionError("Missed physical receipts");
        System.out.println("Checked " + witnesses + " independent executions, strengthened " + stronger);
    }

    private static void planned(int transfers, long orders, int ratio, int starting, int ordering, int extra) {
        // One order emits one R. The last R cannot feed any earlier order.
        // Start with all regular batches, then recycle in order. Their pooled
        // returns fund the first recycle, and every later prefix remains paid.
        long recycled = (starting + orders - 1) / ratio;
        long price = Math.addExact(11 * recycled, 15 * (orders - recycled));
        var recipes = new ArrayList<GraphRecipe<String>>();
        var stock = new LinkedHashMap<String, Long>();
        stock.put("R", (long) starting);
        stock.put("P", price - extra);
        String current = "R";
        for (int i = 0; i < transfers; i++) {
            var next = "link" + i;
            recipes.add(make(next, next, 1, current, i == 0 ? ratio : 1));
            current = next;
        }
        recipes.add(make("fast", "M", 1, "P", 15));
        recipes.add(make("reuse", "M", 1, "P", 11, current, 1));
        var inputs = slots("M", 1);
        for (int i = 0; i < 5; i++) {
            String a = "x" + i, b = "y" + i, resource = "item" + i;
            long share = orders / (i + 2);
            stock.put(a, share);
            stock.put(b, orders - share);
            recipes.add(make(a, resource, 1, a, 1));
            recipes.add(make(b, resource, 1, b, 1));
            inputs.add(new GraphRecipe.Slot<>(resource, 1));
        }
        recipes.add(new GraphRecipe<>("last", "last", inputs, Map.of("R", 1L, "G", 1L)));
        Collections.shuffle(recipes, new Random(ordering));
        var b = budget(300_000);
        var plan = new GraphPlanner<>(new GraphCompiler<>(recipes)).plan("G", orders, stock, true, true, b);
        var bill = extra == 0 ? Map.of() : Map.of("P", valueOf(extra));
        if (plan.status().executable() != bill.isEmpty() || !plan.missingExact().equals(bill) ||
                !valueOf(recycled).equals(plan.patternTimesExact().get("reuse"))) {
            throw new AssertionError(transfers + " " + orders + " " + ordering + " " +
                    plan.status() + " " + plan.missingExact() + " " + b.diagnostics());
        }
        var initial = PlanVerifier.initialExact(plan.steps(), plan.recipes(), "G", orders, plan.seeds());
        initial.forEach((k, v) -> {
            if (v.compareTo(valueOf(stock.getOrDefault(k, 0L) + (k.equals("P") ? extra : 0))) > 0)
                throw new AssertionError(k + " not paid");
        });
        var funded = plan.status().executable() ? plan : plan.fundedForVerification();
        PlanVerifier.verify(funded);
        PlanVerifier.verifyRuntimeInventory(funded);
        if (b.reservedBytes() != 0) throw new AssertionError("Candidate lease");
    }

    public static void main(String[] args) {
        checkBounds();
        for (int order : new int[]{420726, 178824}) {
            for (int extra : new int[]{0, 1, 19}) {
                planned(4, 1_001_558_800_222L, 2, 0, order, extra);
                planned(169, 633_006, 5, 4, order, extra);
                planned(401, 10_000_000_171L, 7, 3, order, extra);
            }
        }
        System.out.println("CountReturnReceiptTest PASS");
    }
}
