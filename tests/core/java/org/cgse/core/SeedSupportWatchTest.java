// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

/** Cross-check watched inputs against a repeated full sweep with the same loans. */
public final class SeedSupportWatchTest {
    public static void main(String[] args) {
        var random = new Random(0xDBC7C0DEL);
        var choices = List.of(0, 1, 2, 3, 4);
        var loans = new HashMap<Integer, BigInteger>();
        for (int k : choices) loans.put(k, BigInteger.valueOf(k + 1));
        for (int trial = 0; trial < 128; trial++) {
            var recipes = new ArrayList<GraphRecipe<Integer>>();
            for (int i = 0; i < 24; i++) {
                var inputs = new ArrayList<GraphRecipe.Slot<Integer>>();
                for (int n = random.nextInt(4) + 1; n > 0; n--)
                    inputs.add(new GraphRecipe.Slot<>(random.nextInt(13), 1L + random.nextInt(3)));
                String id = "r" + i;
                var outputs = new HashMap<Integer, Long>();
                outputs.put(random.nextInt(13), 1L);
                if (random.nextBoolean()) outputs.put(random.nextInt(13), 2L);
                recipes.add(new GraphRecipe<>(id, id, inputs, outputs));
            }
            Collections.shuffle(recipes, random);
            int target = random.nextInt(13);
            var base = Map.of(1, BigInteger.ONE, 8, BigInteger.valueOf(3));
            var external = Set.of(12, 11);
            var mandatory = Set.of(10);
            boolean force = random.nextBoolean();
            var high = budget(1L << 20);
            var low = budget(1);
            var watch = new SeedSupport<>(recipes, choices, base, loans, external, mandatory, target, 2, force, high);
            var scan = new SeedSupport<>(recipes, choices, base, loans, external, mandatory, target, 2, force, low);
            for (int bits = 0; bits < 1 << choices.size(); bits++) {
                BitSet grant = BitSet.valueOf(new long[]{bits});
                check(scan.verified(grant) == watch.verified(grant), "Support relaxation disagreed");
                var cut = watch.conflict(grant);
                check((cut == null) == (scan.conflict(grant) == null), "Different reachability");
                if (cut != null) check(!cut.intersects(grant) && scan.verified(cut), "Invalid loan conflict");
                check(high.reservedBytes() == 0 && low.reservedBytes() == 0, "Leaked watch storage");
            }
        }
        // No available seed can start this long, reversed chain. With an
        // external source each downstream edge can be woken exactly once.
        var chain = new ArrayList<GraphRecipe<Integer>>();
        for (int i = 1023; i >= 0; i--) {
            String id = "chain" + i;
            chain.add(new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(i, 1L)), Map.of(i + 1, 1L)));
        }
        var budget = budget(1L << 20);
        var support = new SeedSupport<>(chain, List.of(), Map.of(), Map.of(), Set.of(0), Set.of(), 1024, 1, true, budget);
        check(!support.verified(new BitSet()), "Lost the external source");
        check(budget.searchWork() < 4096 && budget.reservedBytes() == 0, "Nonlinear support scan or leaked memory");
        System.out.println("SeedSupportWatchTest passed, 4096 loan assignments plus 1024 dependent recipes");
    }

    private static PlanningBudget budget(long memory) {
        return new PlanningBudget(0, 1_000_000, memory, () -> false, System::nanoTime);
    }

    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
}
