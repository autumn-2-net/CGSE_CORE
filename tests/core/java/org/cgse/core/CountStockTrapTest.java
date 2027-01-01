// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.*;
import java.util.concurrent.CancellationException;

/** Check separation against every subset of the candidate empty places. */
public final class CountStockTrapTest {
    private static PlanningBudget budget() {
        return new PlanningBudget(0, 50_000, 50_000, 8192, 1L << 20, () -> false, System::nanoTime);
    }

    private static boolean closed(int subset, int[] inputs, int[] outputs) {
        for (int t = 0; t < inputs.length; t++)
            if ((inputs[t] & subset) != 0 && (outputs[t] & subset) == 0) return false;
        return true;
    }

    private static int separate(int places, int funded, int[] in, int[] out, int synthetic, boolean cancel) {
        var b = budget();
        try (var trap = new CountStockTrap(in.length, b)) {
            for (int p = 0; p < places; p++) {
                int bit = 1 << p;
                if (!trap.begin((synthetic & bit) != 0 ? -1 : p, (funded & bit) != 0))
                    throw new AssertionError("Admission");
                for (int t = 0; t < in.length; t++) {
                    int sign = Integer.compare(out[t] & bit, in[t] & bit);
                    if (!trap.arc(t, sign)) throw new AssertionError("Arc");
                }
            }
            if (cancel) b.cancel();
            while (!trap.step()) {}
            if (cancel) throw new AssertionError("Ignored cancellation");
            int mask = 0, used = 0;
            for (var cut : trap.cuts()) {
                int part = 0;
                for (int p : cut.increases()) {
                    if (p < 0 || (used & 1 << p) != 0) throw new AssertionError("Invalid or overlapping cut");
                    part |= 1 << p;
                    used |= 1 << p;
                }
                boolean valid = false;
                for (int s = part; s < 1 << places; s++) {
                    if ((s & ~synthetic) == part && (s & funded) != 0 && closed(s, in, out)) valid = true;
                }
                if (!valid || part == 0) throw new AssertionError("Unproved individual cut");
                if (mask == 0) mask = part;
            }
            return mask;
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("Cut memory leak");
        }
    }

    private static void subsets() {
        var rng = new Random(914619);
        int cuts = 0;
        for (int i = 0; i < 4096; i++) {
            int n = 1 + rng.nextInt(9), m = 1 + rng.nextInt(11), size = 1 << n;
            int[] in = new int[m], out = new int[m];
            int seed = rng.nextInt(size), temporary = rng.nextInt(size) & ~seed;
            for (int j = 0; j < m; j++) {
                in[j] = rng.nextInt(size);
                out[j] = rng.nextInt(size) & ~in[j];
            }
            int cut = separate(n, seed, in, out, temporary, false);
            boolean exists = false, valid = false;
            for (int s = 1; s < size; s++) {
                if ((s & seed) == 0 || !closed(s, in, out)) continue;
                exists = true;
                if ((s & ~temporary) == cut) valid = true;
            }
            if (exists != (cut != 0) || exists && !valid) throw new AssertionError("Bad separation " + i);
            if (exists) cuts++;
        }
        if (cuts == 0 || cuts == 4096) throw new AssertionError("Vacuous");
    }

    // Pick the support and ending bounds independently of a legal word.
    // Every emitted disjunction must still admit that word. In particular,
    // it may remove an active debit or introduce one absent from the point.
    private static void conditional() {
        var random = new Random(592133);
        int guarded = 0, escaped = 0;
        for (int sample = 0; sample < 4096; sample++) {
            int n = 1 + random.nextInt(7), width = 1 + random.nextInt(8);
            int[][] debit = new int[n][width], credit = new int[n][width];
            boolean[] active = new boolean[width], fired = new boolean[width];
            for (int j = 0; j < width; j++) {
                active[j] = random.nextBoolean();
                for (int p = 0; p < n; p++) {
                    debit[p][j] = random.nextInt(5);
                    credit[p][j] = random.nextInt(5);
                }
            }
            int[] opening = new int[n], ending = new int[n], goal = new int[n];
            int steps = 1 + random.nextInt(8);
            for (int k = 0; k < steps; k++) {
                int j = random.nextInt(width);
                fired[j] = true;
                for (int p = 0; p < n; p++) {
                    int need = Math.max(0, debit[p][j] - ending[p]);
                    opening[p] += need;
                    ending[p] += need - debit[p][j] + credit[p][j];
                }
            }
            var b = budget();
            try (var trap = new CountStockTrap(width, b)) {
                for (int p = 0; p < n; p++) {
                    goal[p] = random.nextBoolean() ? ending[p] : random.nextInt(5);
                    if (!trap.begin(width + p, opening[p] > goal[p], goal[p] == 0))
                        throw new AssertionError("place");
                    for (int j = 0; j < width; j++) {
                        boolean returnsHere = credit[p][j] > goal[p];
                        boolean ok = debit[p][j] > credit[p][j] ? trap.debit(j, active[j], returnsHere)
                                : !returnsHere || trap.arc(j, 1);
                        if (!ok) throw new AssertionError("arc");
                    }
                }
                while (!trap.step()) {}
                for (var cut : trap.cuts()) {
                    if (cut.guard() >= 0) {
                        if (!active[cut.guard()]) throw new AssertionError("inactive guard");
                        guarded++;
                        if (!fired[cut.guard()]) continue;
                    }
                    boolean raised = false, added = false;
                    for (int id : cut.increases()) {
                        if (id < width) {
                            if (active[id]) throw new AssertionError("active exit");
                            added |= fired[id];
                        } else raised |= ending[id - width] > goal[id - width];
                    }
                    if (!raised && !added) throw new AssertionError("lost witness " + sample);
                    if (!raised) escaped++;
                }
            }
            if (b.reservedBytes() != 0) throw new AssertionError("workspace");
        }
        if (guarded == 0 || escaped == 0) throw new AssertionError("vacuous support checks");
    }

    public static void main(String[] args) {
        subsets();
        conditional();
        var b = budget();
        try (var trap = new CountStockTrap(4, b)) {
            for (int i = 0; i < 4; i++) {
                if (!trap.begin(i, i % 2 == 0) || !trap.arc(i, -1) || !trap.arc(i ^ 1, 1))
                    throw new AssertionError("admission");
            }
            while (!trap.step()) {}
            long drained = b.searchWork();
            if (!trap.step() || b.searchWork() != drained) throw new AssertionError("Billed a completed trap");
            if (trap.cuts().size() != 2) throw new AssertionError("missed disjoint trap");
        }
        if (b.reservedBytes() != 0) throw new AssertionError("workspace");
        // Raw token -> selected slot -> intermediate -> raw token.
        int[] in = {1, 2, 4}, out = {2, 4, 1};
        if (separate(3, 1, in, out, 2, false) != 5) throw new AssertionError("Slot surplus escaped");
        out[1] = 0;
        if (separate(3, 1, in, out, 2, false) != 0) throw new AssertionError("Open drain");
        try {
            separate(3, 1, in, out, 2, true);
            throw new AssertionError("Not cancelled");
        } catch (CancellationException expected) {}
        System.out.println("CountStockTrapTest PASS");
    }
}
