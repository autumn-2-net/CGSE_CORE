// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/**
 * Build an executable word, independently identify prepaid materials
 * without a return loop and challenge its first-gain bound after projection.
 */
public final class SeedProjectionTest {
    private static int removed, positive, charged;

    private static void check(Random r, int trial) {
        int n = 2 + r.nextInt(6);
        int steps = 2 + r.nextInt(8);
        var rows = new ArrayList<GraphRecipe<Integer>>();
        int[] delta = new int[n], need = new int[n];
        boolean[][] link = new boolean[n][n];
        for (int j = 0; j < steps; ++j) {
            int[] pay = new int[n], out = new int[n];
            pay[r.nextInt(n)] += r.nextInt(5);
            pay[r.nextInt(n)] += 1 + r.nextInt(3);
            out[r.nextInt(n)] += 1 + r.nextInt(5);
            // Some words have a unique target-producing step.
            if ((trial & 1) == 0 && out[0] > pay[0]) {
                out[1] += out[0];
                out[0] = 0;
            }
            if (j + 1 == steps) out[0] += Math.max(0, 1 + pay[0] - delta[0]);
            var slots = new ArrayList<GraphRecipe.Slot<Integer>>();
            var credits = new TreeMap<Integer, Long>();
            for (int k = 0; k < n; ++k) {
                int read = r.nextInt(6) == 0 ? 1 + r.nextInt(3) : 0;
                need[k] = Math.max(need[k], pay[k] + read - delta[k]);
                delta[k] += out[k] - pay[k];
                if (pay[k] > 0) slots.add(new GraphRecipe.Slot<>(k, pay[k], slots.size()));
                if (read > 0) slots.add(new GraphRecipe.Slot<>(k, read, slots.size(), true, true));
                if (out[k] + read > 0) credits.put(k, (long) (out[k] + read));
                // Deliberately discard all virtual reads, even as inputs.
                if (pay[k] > 0)
                    for (int other = 0; other < n; ++other)
                        if (out[other] > 0) link[k][other] = true;
            }
            rows.add(new GraphRecipe<>("r" + j, "r" + j, slots, credits));
        }
        if (delta[0] < 1) throw new AssertionError("Bad word");
        for (int via = 0; via < n; ++via)
            for (int a = 0; a < n; ++a)
                for (int b = 0; b < n; ++b)
                    link[a][b] |= link[a][via] && link[via][b];

        var cash = new TreeMap<Integer, BigInteger>();
        var external = new HashSet<Integer>();
        for (int k = 0; k < n; ++k) {
            if (k > 0 && r.nextInt(12) == 0) external.add(k);
            if (need[k] <= 0) continue;
            if (delta[k] >= 0 && !link[k][k]) removed++;
            else if (!external.contains(k)) cash.put(k, BigInteger.valueOf(need[k]));
        }
        var credit = cash.getOrDefault(0, BigInteger.ZERO);
        Collections.shuffle(rows, r);
        var budget = new PlanningBudget(0, 1_000_000, () -> false);
        var bound = SeedLaunch.floor(rows, 0, cash, external, budget);
        if (bound.signum() < 0 || bound.compareTo(credit) > 0 || budget.reservedBytes() != 0)
            throw new AssertionError("trial=" + trial + " floor=" + bound + " projected=" + cash);
        if (credit.signum() > 0) charged++;
        if (bound.signum() > 0) positive++;
    }

    public static void main(String[] args) {
        var seed = args.length > 1 ? Long.parseLong(args[1]) : 27463109;
        var r = new Random(seed);
        int count = args.length == 0 ? 1500 : Integer.parseInt(args[0]);
        for (int trial = 0; trial < count; ++trial) check(r, trial);
        if (removed == 0 || charged == 0 || positive == 0) throw new AssertionError("No projection coverage");
        System.out.println("seed=" + seed + " models=" + count + " removed=" + removed +
                " charged=" + charged + " positive=" + positive);
    }
}
