// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

/** Compare full, sparse and dense price checks against the original slot arithmetic. */
public final class ResourceRowsTest {
    private static final int WIDTH = 17;

    private static PlanningBudget budget(AtomicBoolean cancelled) {
        return new PlanningBudget(0, 10_000_000, 16L << 20, cancelled::get, System::nanoTime);
    }

    private static boolean direct(GraphRecipe<Integer> recipe, BigInteger[] price) {
        BigInteger spent = BigInteger.ZERO;
        for (var port : recipe.slots()) {
            if (!port.configuration() || port.reusable())
                spent = spent.add(price[port.key()].multiply(BigInteger.valueOf(port.amount())));
        }
        for (var out : recipe.outputs().entrySet())
            spent = spent.subtract(price[out.getKey()].multiply(BigInteger.valueOf(out.getValue())));
        return spent.signum() >= 0;
    }

    private static boolean trial(int seed) {
        Random random = new Random(seed);
        var price = new BigInteger[WIDTH];
        var sparse = new LinkedHashMap<Integer, BigInteger>();
        var dense = new LinkedHashMap<Integer, Integer>();
        for (int i = 0; i < WIDTH; i++) {
            dense.put(i, i);
            price[i] = random.nextBoolean() ? new BigInteger(random.nextInt(260), random) : BigInteger.ZERO;
            if (price[i].signum() > 0) sparse.put(i, price[i]);
        }
        var domain = new ArrayList<GraphRecipe<Integer>>();
        boolean valid = true;
        for (int j = random.nextInt(7); j >= 0; j--) {
            var slots = new ArrayList<GraphRecipe.Slot<Integer>>();
            var outputs = new LinkedHashMap<Integer, Long>();
            for (int n = random.nextInt(WIDTH); n >= 0; n--) {
                int kind = random.nextInt(3);
                slots.add(new GraphRecipe.Slot<>(random.nextInt(WIDTH), 1 + random.nextInt(8),
                        n, kind != 0, kind == 2));
                outputs.put(random.nextInt(WIDTH), 1L + random.nextInt(4));
            }
            for (var input : slots) if (input.reusable())
                outputs.merge(input.key(), input.amount(), Math::addExact);
            var row = new GraphRecipe<>("r" + j, "r", slots, outputs);
            domain.add(row);
            valid &= direct(row, price);
        }
        var b = budget(new AtomicBoolean());
        for (var cursor : List.of(new ResourceRows<>(domain, sparse, b), new ResourceRows<>(domain, dense, price, b))) {
            while (!cursor.step()) if (cursor.valid()) throw new AssertionError("unfinished proof");
            if (cursor.valid() != valid) throw new AssertionError("changed balance at " + seed);
        }
        if (b.reservedBytes() != 0 || b.cacheManagementWork() != 0) throw new AssertionError("charged to cache");
        return valid;
    }

    private static void lateGain() {
        var outputs = new LinkedHashMap<Integer, Long>();
        var prices = new LinkedHashMap<Integer, BigInteger>();
        for (int i = 0; i < 4096; i++) {
            outputs.put(i, 1L);
            prices.put(i, i == 4095 ? BigInteger.ONE : BigInteger.ZERO);
        }
        var r = new GraphRecipe<>("last", "last", List.<GraphRecipe.Slot<Integer>>of(), outputs);
        var cancelled = new AtomicBoolean();
        var b = budget(cancelled);
        var scan = new ResourceRows<>(List.of(r), prices, b);
        if (scan.step() || scan.valid() || b.searchWork() > 1) throw new AssertionError("unbounded row read");
        cancelled.set(true);
        try { scan.step(); throw new AssertionError("missed cancellation"); }
        catch (CancellationException expected) { if (scan.valid()) throw new AssertionError("cancelled verdict"); }
        var second = new ResourceRows<>(List.of(r), prices, budget(new AtomicBoolean()));
        while (!second.step()) {}
        if (second.valid()) throw new AssertionError("omitted supplier");
    }

    public static void main(String[] args) {
        lateGain();
        int accepted = 0;
        int n = args.length == 0 ? 500 : Integer.parseInt(args[0]);
        for (int i = 0; i < n; i++) if (trial(i)) accepted++;
        if (accepted == 0 || accepted == n) throw new AssertionError("one-sided oracle");
        System.out.println("models=" + n + " conserved=" + accepted);
    }
}
