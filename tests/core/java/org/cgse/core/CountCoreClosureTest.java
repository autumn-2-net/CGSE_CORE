// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Observe a real CDCL closure before the portfolio resumes other work. */
public final class CountCoreClosureTest {
    private static final BigInteger Z = BigInteger.ZERO, O = BigInteger.ONE;

    public static void main(String[] args) {
        // Four Boolean models exercise complete coverage, expansion from a
        // restricted contradiction, a witness outside the largest core, and
        // refusal of projection storage before an otherwise complete proof.
        for (int n : new int[]{4, 12, 20}) {
            run(n, false, false);
            run(n, true, false);
            run(n, false, true);
        }
    }

    private static void run(int n, boolean late, boolean refused) {
        boolean partial = n == 20;
        int w = n - 1;
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        for (int i = 0; i < 3; i++) {
            for (var sign : List.of(O, O.negate())) {
                rows.add(new ExactLinearProgram.Constraint(Map.of(i, sign, (i + 1) % 3, sign,
                        w, late || partial ? sign : sign.shiftLeft(1)), sign));
            }
        }
        rows.add(new ExactLinearProgram.Constraint(Map.of(0, O, 1, BigInteger.TWO), BigInteger.TWO));
        var low = new BigInteger[n];
        var high = new BigInteger[n];
        Arrays.fill(low, Z);
        Arrays.fill(high, O);
        var b = new PlanningBudget(0, 4_000_000, 64L << 20, () -> false, System::nanoTime);
        var point = new double[n];
        Arrays.fill(point, 0, 3, 0.5);
        var prices = new ExactLinearProgram.Constraint(Map.of(w, O), Z);
        try (var core = CountLpCoreSearch.create(rows, low, high, point, prices, b)) {
            if (core == null) throw new AssertionError("Core unavailable");
            long held = refused ? b.availableBytes() : 0;
            b.reserve(held);
            try {
                while (!core.step()) {
                    if (core.counts() != null || core.infeasible())
                        throw new AssertionError("Premature claim");
                }
            } finally { b.release(held); }
            if (partial || refused) {
                if (core.infeasible() || core.counts() != null) throw new AssertionError("Restricted proof escaped");
            } else if (late) {
                if (core.infeasible()) throw new AssertionError("Alternative excluded");
                checkLate(core.counts(), w);
            } else if (!core.infeasible() || core.counts() != null) {
                throw new AssertionError("Full core proof lost");
            }
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Resource leak");
    }

    private static void checkLate(BigInteger[] counts, int w) {
        if (counts == null || !O.equals(counts[w]) || !Z.equals(counts[0])
                || !Z.equals(counts[1]) || !Z.equals(counts[2]))
            throw new AssertionError("missed alternative after local contradiction");
    }
}
