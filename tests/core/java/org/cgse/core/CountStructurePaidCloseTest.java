// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import static java.math.BigInteger.*;

/** The last branch is already dead. No extra paid poll is needed to discover an empty deque. */
public final class CountStructurePaidCloseTest {
    record Input(List<ExactLinearProgram.Constraint> rows, BigInteger[] lo, BigInteger[] hi, int steps) {}
    static ExactLinearProgram.Constraint row(int sign, int cap, int... ids) {
        var m = new TreeMap<Integer,BigInteger>();
        for (int i : ids) m.put(i, valueOf(sign));
        return new ExactLinearProgram.Constraint(m, valueOf(cap));
    }
    static Input input(String mode) {
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        int n, steps;
        switch (mode) {
            case "literal", "local", "pause" -> {
                n = 1; steps = 1;
                rows.add(row(1, 0, 0));
                rows.add(row(-1, -1, 0));
                // Additional identical restrictions put the root closure above the minimum 1024-work quota.
                if (!mode.equals("literal"))
                    while (rows.size() < 525) rows.add(row(1, 0, 0));
            }
            case "color" -> {
                n = 2; steps = 2;
                rows.add(row(1, 1, 0, 1));
                rows.add(row(-1, -2, 0, 1));
            }
            case "bin" -> {
                // 32 unit-weight items with two possible bins. Two slots total cannot meet a demand of 3.
                n = 64; steps = 2;
                int[] a = new int[32], b = new int[32], all = new int[n];
                for (int i=0;i<32;i++) {
                    a[i] = 2*i; b[i] = 2*i+1;
                    rows.add(row(1, 1, a[i], b[i]));
                }
                for(int i=0;i<n;i++) all[i]=i;
                rows.add(row(1, 1, a));
                rows.add(row(1, 1, b));
                rows.add(row(-1, -3, all));
            }
            default -> throw new IllegalArgumentException(mode);
        }
        // The children have an admission floor. Compile extra fixed
        // columns so that a global cut reaches the *same* last prune.
        if (!mode.equals("local") && !mode.equals("pause")) {
            int[] pad = new int[16];
            for (int i = 0; i < pad.length; i++) pad[i] = n+i;
            for (int i = 0; i < 70; i++) rows.add(row(1, 0, pad));
            n += pad.length;
        }
        BigInteger[] lo = new BigInteger[n], hi = new BigInteger[n];
        Arrays.fill(lo, ZERO); Arrays.fill(hi, ONE);
        if (!mode.equals("local") && !mode.equals("pause")) Arrays.fill(hi, n - 16, n, ZERO);
        return new Input(rows, lo, hi, steps);
    }
    private static long measure(Input f, String mode, long cutoff) {
        var b = new PlanningBudget(0, 2_000_000, 2_000_000, 0, 64L << 20, () -> false, System::nanoTime, true);
        boolean local = mode.equals("local") || mode.equals("pause");
        long maximum = local && cutoff != 0 ? cutoff : 300_000;
        try (var search = new CountStructureSearch(f.rows, f.lo, f.hi, b, maximum)) {
            if (!mode.equals("local")) search.retained();
            if (cutoff > 0 && !local) b.charge(b.remainingWork() - cutoff);
            long initial = b.searchWork();
            boolean complete = false;
            for (int i=0;i<f.steps;i++) {
                if (complete) throw new AssertionError("fixture overran root");
                complete = search.step();
            }
            long cost = b.searchWork() - initial;
            if (cutoff == 0) {
                if (!complete) complete = search.step();
                if (!complete || !search.infeasible() || search.counts()!=null)
                    throw new AssertionError("control failed at " + cost);
                return cost;
            }
            if (!complete) {
                try { complete = search.step(); }
                catch (PlanningBudget.Exhausted e) {
                    throw new AssertionError("proof lost at empty frontier, mode=" + mode + ", paid=" + cost, e);
                }
            }
            if (!complete || search.paused() || !search.infeasible() || search.counts()!=null)
                throw new AssertionError("paid proof lost, mode="+mode+", paid="+cost+", paused="+search.paused());
            return cost;
        } finally {
            if (b.reservedBytes()!=0) throw new AssertionError("leak "+b.reservedBytes());
        }
    }
    public static void main(String[] args) {
        for (String mode : args.length == 0
                ? new String[]{"literal", "color", "bin", "pause", "local"} : args) check(mode);
    }

    private static void check(String mode) {
        var f = input(mode);
        long cut = measure(f, mode, 0);
        if (measure(f, mode, cut) != cut) throw new AssertionError("changed prefix");
        if (mode.equals("local") || mode.equals("pause")) return;
        // A cut *before* the last prune is not a proof.
        var b = new PlanningBudget(0, 1_000_000, 1_000_000, 4096, 64L << 20, () -> false, System::nanoTime, true);
        try (var search = new CountStructureSearch(f.rows(), f.lo(), f.hi(), b, 100_000)) {
            search.retained();
            b.charge(b.remainingWork() - cut + 1);
            try {
                while (!search.step()) {}
            } catch (PlanningBudget.Exhausted expected) {
                if (expected.limit() != PlanningBudget.Limit.SEARCH_LIMIT) throw expected;
            }
            if (search.infeasible() || search.counts() != null) throw new AssertionError("unpaid proof " + mode);
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("unreleased budget");
        }
    }
}
