// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;

/** Independent, integral two-input dynamic program for supply prices. */
public final class CountSupplyEnvelopeTest {
    private record Rate(int a, int b) {}

    private static final int UNREACHABLE = Integer.MAX_VALUE;
    private static int conflicts, tight;

    public static void main(String[] args) {
        for (int scale : new int[]{1, 137, 1025}) nonVertex(scale);
        var random = new Random(917851);
        for (int i = 0; i < 800; i++) {
            var sample = new Sample(new Random(random.nextLong()), i % 4);
            sample.check(ONE, ONE);
            sample.check(valueOf(1_687_450_984_411L), valueOf(82_996_124_088_123L));
        }
        if (tight == 0 || conflicts == 0) throw new AssertionError("No certificates exercised");
        System.out.println("Supply envelopes checked 1600 models, conflicts=" + conflicts + " tight=" + tight);
    }

    private static PlanningBudget budget() {
        return new PlanningBudget(0, 300_000, 300_000, 8192, 32L << 20, () -> false, System::nanoTime, true);
    }

    // (5,4) lies above the chord from (10,0) to (0,6), yet is
    // indispensable when four units of the second resource remain.
    private static void nonVertex(int bits) {
        var budget = budget();
        long[] temporary = {0};
        var envelope = new CountSupplyEnvelope(3, budget, bytes -> {
            if (!budget.tryReserve(bytes)) return false;
            temporary[0] += bytes;
            return true;
        });
        var x = ONE.shiftLeft(bits);
        var y = x.add(ONE);
        var lots = ONE.shiftLeft(86).add(ONE);
        envelope.price(0, 1, ZERO, lots.multiply(valueOf(6)).subtract(TWO).multiply(y).negate());
        envelope.group(lots);
        envelope.add(0, x.multiply(TEN), ZERO);
        envelope.add(1, ZERO, y.multiply(valueOf(6)));
        envelope.add(2, x.multiply(valueOf(5)), y.multiply(valueOf(4)));
        while (!envelope.build()) budget.check();
        while (!envelope.step(budget.remainingWork())) budget.check();
        if (!envelope.blocked() || envelope.tightPurchases() != 1 ||
                !envelope.purchased(0).equals(x.multiply(valueOf(5))) || !envelope.purchased(1).equals(ZERO) ||
                !ONE.equals(envelope.assigned(2)) || !lots.subtract(ONE).equals(envelope.assigned(1)))
            throw new AssertionError("Lost the integral substitute");
        budget.release(temporary[0]);
        if (budget.reservedBytes() != 0) throw new AssertionError("Residue memory leak");
    }

    private static final class Sample {
        final List<List<Rate>> groups = new ArrayList<>();
        final List<Integer> demand = new ArrayList<>();
        final int lotsX, lotsY, priceX, priceY;
        final int stockX, stockY, count;
        // Costs in whole raw units. Each conversion below makes an
        // integral input lot, so the oracle can omit all internal keys.
        final int[] best;
        final long shuffle;

        Sample(Random rng, int mode) {
            lotsX = 1 + rng.nextInt(10);
            lotsY = 1 + rng.nextInt(7);
            priceX = 1 + rng.nextInt(5);
            priceY = 1 + rng.nextInt(4);
            count = 1 + rng.nextInt(5);
            shuffle = rng.nextLong();
            int[] costs = {0};
            int n = 1 + rng.nextInt(6);
            for (int i = 0; i < n; i++) {
                int weight = 1 + rng.nextInt(3);
                demand.add(weight);
                List<Rate> rates = new ArrayList<>();
                rates.add(new Rate(1 + rng.nextInt(16), 0));
                rates.add(new Rate(0, 1 + rng.nextInt(7)));
                for (int j = rng.nextInt(4); j > 0; j--)
                    rates.add(new Rate(1 + rng.nextInt(15), mode == 1 ? 1 : rng.nextInt(8)));
                groups.add(rates);
                int required = count * weight;
                for (int t = 0; t < required; t++) {
                    int[] next = new int[costs.length + 7];
                    Arrays.fill(next, UNREACHABLE);
                    for (int y = 0; y < costs.length; y++) {
                        if (costs[y] == UNREACHABLE) continue;
                        for (var rate : rates)
                            next[y + rate.b()] = Math.min(next[y + rate.b()], costs[y] + rate.a());
                    }
                    costs = next;
                }
            }
            best = costs;
            int at = rng.nextInt(best.length);
            while (best[at] == UNREACHABLE) at = (at + 1) % best.length;
            stockX = Math.max(0, best[at] * priceX + rng.nextInt(9) - 5);
            stockY = Math.max(0, at * priceY + rng.nextInt(9) - 5);
        }

        private List<GraphRecipe<String>> recipes(long x, long y) {
            var recipes = new ArrayList<GraphRecipe<String>>();
            recipes.add(new GraphRecipe<>("X", "X", List.of(new GraphRecipe.Slot<>("a", x * priceX)),
                    Map.of("left", (long) lotsX)));
            recipes.add(new GraphRecipe<>("Y", "Y", List.of(new GraphRecipe.Slot<>("b", y * priceY)),
                    Map.of("right", (long) lotsY)));
            var parts = new ArrayList<GraphRecipe.Slot<String>>();
            for (int i = 0; i < groups.size(); i++) {
                String part = "part" + i;
                parts.add(new GraphRecipe.Slot<>(part, demand.get(i)));
                for (var price : groups.get(i)) {
                    var slots = new ArrayList<GraphRecipe.Slot<String>>();
                    if (price.a() > 0) slots.add(new GraphRecipe.Slot<>("left", lotsX * price.a()));
                    if (price.b() > 0) slots.add(new GraphRecipe.Slot<>("right", lotsY * price.b()));
                    String id = "route" + recipes.size();
                    recipes.add(new GraphRecipe<>(id, id, slots, Map.of(part, 1L)));
                }
            }
            recipes.add(new GraphRecipe<>("finish", "finish", parts, Map.of("G", 1L)));
            Collections.shuffle(recipes, new Random(shuffle));
            return recipes;
        }

        void check(BigInteger x, BigInteger y) {
            var compiler = new GraphCompiler<>(recipes(x.longValueExact(), y.longValueExact()));
            long a = x.multiply(valueOf(stockX)).add(x.divide(TWO)).longValueExact();
            long b = y.multiply(valueOf(stockY)).add(y.divide(TWO)).longValueExact();
            var budget = budget();
            try (var model = RecipeCountModel.forProofs(compiler, "G", count, Map.of("a", a, "b", b),
                    Map.of(), Set.of(), Set.of(), true, budget);
                 var bounds = new CountSupplyBounds(model, budget, 128L * model.constraints.size() + 4000)) {
                while (!bounds.step()) {}
                int left = model.rowKeys.indexOf("a"), right = model.rowKeys.indexOf("b");
                var payX = bounds.purchased(left);
                var payY = bounds.purchased(right);
                boolean attainable = false, dominated = false;
                for (int i = 0; i < best.length; i++) {
                    if (best[i] == UNREACHABLE) continue;
                    var needX = x.multiply(valueOf((long) best[i] * priceX)).subtract(valueOf(a)).max(ZERO);
                    var needY = y.multiply(valueOf((long) i * priceY)).subtract(valueOf(b)).max(ZERO);
                    if (needX.signum() == 0 && needY.signum() == 0 && bounds.blocked())
                        throw new AssertionError("Ruled out funded split " + shuffle);
                    if (bounds.shortage(left).compareTo(needX) > 0 || bounds.shortage(right).compareTo(needY) > 0)
                        throw new AssertionError("Invalid individual lower bound " + shuffle);
                    if (needX.compareTo(payX) <= 0 && needY.compareTo(payY) <= 0) {
                        attainable = true;
                        dominated |= !needX.equals(payX) || !needY.equals(payY);
                    }
                }
                if (bounds.blocked()) conflicts++;
                if (bounds.tightPurchases() > 0) {
                    if (!attainable || dominated) throw new AssertionError("Nonminimal certificate " + shuffle);
                    tight++;
                }
            }
            if (budget.reservedBytes() != 0) throw new AssertionError("Leaked supply proof");
        }
    }
}
