// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;

public final class CountTailOrderTest {
    public static void main(String[] args) {
        pinnedCore();
        for (long allowance : new long[] {1, 1300, 4517, 8193, 32768}) {
            trim(256, ONE, allowance);
            trim(256, ONE.shiftLeft(133).subtract(ONE), allowance);
        }
    }

    private static void pinnedCore() {
        // 2 and 3 form a cycle. 4, 5 and 6 share a producer row.
        int[] suppliers = {0, 1, 2, 3, CountTailOrder.SHARED, 8, 0, CountTailOrder.TERMINAL};
        var columns = List.of(Set.of(0, 1, 2), Set.of(1, 7), Set.of(2, 3), Set.of(3, 2),
                Set.of(4, 5, 6), Set.of(8, 1, 6), Set.of(0, 3, 4), Set.of(8));
        var tail = new CountTailOrder(9, columns.size(), i -> suppliers[i], columns::get);
        while (tail.preparing()) {}
        for (int i = 0; i < 9; i++)
            if (tail.deferred(i) != (i < 2 || i > 6)) throw new AssertionError("wrong core " + i);
        for (int v : new int[] {7, 1, 8, 0})
            if (!tail.pending() || tail.nextColumn() != v) throw new AssertionError("consumer order");
        if (tail.pending()) throw new AssertionError("duplicate column");
        tail.rewind();
        var seen = new ArrayList<Integer>();
        while (tail.pending()) {
            int id = tail.nextRow();
            if (id >= 0) seen.add(id);
        }
        if (!seen.equals(List.of(1, 5, 6, 0))) throw new AssertionError("co-products " + seen);
    }

    // One new unit per link. Start with twice the exact demand in adverse
    // column order. Every prefix, even if interrupted, must remain funded.
    private static void trim(int n, BigInteger lot, long allowance) {
        var constraints = new ArrayList<ExactLinearProgram.Constraint>();
        var counts = new BigInteger[n];
        for (int i = 0; i < n; i++) {
            var terms = i + 1 == n ? Map.of(i, lot.negate()) : Map.of(i, lot.negate(), i + 1, lot);
            constraints.add(new ExactLinearProgram.Constraint(terms, lot.negate()));
            counts[i] = valueOf(2L * (n - i));
        }
        var initial = counts.clone();
        var budget = new PlanningBudget(0, 60_000_000, 60_000_000, 8192, 128L << 20,
                () -> false, System::nanoTime, true);
        long start = budget.reservedBytes();
        try (var pass = new CountDemandTrim(constraints, counts, budget, allowance)) {
            while (!pass.step()) {}
            var result = pass.result();
            if (!Arrays.equals(initial, counts)) throw new AssertionError("mutated input");
            for (int i = 0; i < n; i++) {
                var required = i + 1 == n ? ONE : result[i + 1].add(ONE);
                if (result[i].compareTo(required) < 0 || result[i].compareTo(initial[i]) > 0)
                    throw new AssertionError("infeasible partial reduction at " + i + ", work=" + allowance);
                if (allowance == 32768 && !result[i].equals(valueOf(n - i)))
                    throw new AssertionError("unfinished chain " + i);
            }
        }
        if (budget.reservedBytes() != start) throw new AssertionError("unreleased index");
    }
}
