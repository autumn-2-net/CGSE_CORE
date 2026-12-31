// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import static java.math.BigInteger.*;

/** The last branch is already dead. No extra paid poll is needed to discover an empty deque. */
public final class CountStructurePaidCloseTest {
    record Input(List<ExactLinearProgram.Constraint> rows, BigInteger[] lo, BigInteger[] hi) {}
    static ExactLinearProgram.Constraint row(int sign, int cap, int... ids) {
        var m = new TreeMap<Integer,BigInteger>();
        for (int i : ids) m.put(i, valueOf(sign));
        return new ExactLinearProgram.Constraint(m, valueOf(cap));
    }
    static Input input(String mode) {
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        int n;
        switch (mode) {
            case "literal", "repeated" -> {
                n = 1;
                rows.add(row(1, 0, 0));
                rows.add(row(-1, -1, 0));
                if (!mode.equals("literal"))
                    while (rows.size() < 525) rows.add(row(1, 0, 0));
            }
            case "color" -> {
                n = 2;
                rows.add(row(1, 1, 0, 1));
                rows.add(row(-1, -2, 0, 1));
            }
            case "bin" -> {
                // 33 unit-weight items with two possible bins. Two slots total cannot meet a demand of 3.
                n = 66;
                int[] a = new int[33], b = new int[33], all = new int[n];
                for (int i=0;i<33;i++) {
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
        // Fixed columns exercise substitution without increasing the
        // number of free bits that the final prune needs to cover.
        if (!mode.equals("repeated")) {
            int[] pad = new int[16];
            for (int i = 0; i < pad.length; i++) pad[i] = n+i;
            for (int i = 0; i < 70; i++) rows.add(row(1, 0, pad));
            n += pad.length;
        }
        BigInteger[] lo = new BigInteger[n], hi = new BigInteger[n];
        Arrays.fill(lo, ZERO); Arrays.fill(hi, ONE);
        if (!mode.equals("repeated")) Arrays.fill(hi, n - 16, n, ZERO);
        return new Input(rows, lo, hi);
    }
    private static long measure(Input f, String mode, long cutoff, boolean expectProof) {
        var b = new PlanningBudget(0, 2_000_000, 2_000_000, 0, 64L << 20, () -> false, System::nanoTime);
        try (var search = mode.equals("bin")
                ? CountStructureSearch.packing(f.rows, f.lo, f.hi, b)
                : CountStructureSearch.cardinality(f.rows, f.lo, f.hi, b)) {
            if (cutoff > 0) b.charge(b.remainingWork() - cutoff);
            long initial = b.searchWork();
            try {
                while (!search.step()) {
                    if (search.counts() != null || search.infeasible())
                        throw new AssertionError("Unfinished frontier claimed a conclusion");
                }
                long paid = b.searchWork();
                if (!expectProof || !search.infeasible() || search.counts() != null ||
                        !search.step() || paid != b.searchWork())
                    throw new AssertionError("Missing or unpaid proof for " + mode);
                return paid - initial;
            } catch (PlanningBudget.Exhausted failure) {
                if (expectProof || failure.limit() != PlanningBudget.Limit.SEARCH_LIMIT ||
                        search.infeasible() || search.counts() != null)
                    throw new AssertionError("Bad proof at boundary for " + mode, failure);
                return b.searchWork() - initial;
            }
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("Leaked " + b.reservedBytes());
        }
    }

    public static void main(String[] args) {
        for (String mode : new String[]{"literal", "color", "bin", "repeated"}) {
            var input = input(mode);
            long cut = measure(input, mode, 0, true);
            if (measure(input, mode, cut, true) != cut) throw new AssertionError("Changed prefix");
            measure(input, mode, cut - 1, false);
        }
    }
}
