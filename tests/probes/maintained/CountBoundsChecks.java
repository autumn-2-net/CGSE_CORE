// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
// Maintained from CountBoundsChecks-76cc8a63973d. The untouched source is in probes/java.

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import org.cgse.core.ExactLinearProgram.Constraint;

/** Check all 125 integer points of each source box before inspecting any propagated bounds. */
public final class CountBoundsChecks {
    private static boolean accepts(List<Constraint> rows, int[] point) {
        for (var row : rows) {
            var total = BigInteger.ZERO;
            for (var e : row.terms().entrySet())
                total = total.add(e.getValue().multiply(BigInteger.valueOf(point[e.getKey()])));
            if (total.compareTo(row.upper()) > 0) return false;
        }
        return true;
    }

    public static void main(String[] args) {
        var random = new Random(518852);
        int checks = 0, empty = 0;
        for (int sample = 0; sample < 5000; sample++) {
            var rows = new ArrayList<Constraint>();
            for (int i = 0; i < 3; i++) rows.add(new Constraint(Map.of(i, BigInteger.ONE), BigInteger.valueOf(4)));
            for (int r = 0; r < 1 + random.nextInt(9); r++) {
                var terms = new LinkedHashMap<Integer, BigInteger>();
                for (int i = 0; i < 3; i++) {
                    long n = random.nextInt(15) - 7;
                    if (n != 0) terms.put(i, BigInteger.valueOf(n));
                }
                rows.add(new Constraint(terms, BigInteger.valueOf(random.nextInt(41) - 15)));
            }
            var solutions = new ArrayList<int[]>();
            for (int a = 0; a <= 4; a++) for (int b = 0; b <= 4; b++) for (int c = 0; c <= 4; c++) {
                int[] point = {a, b, c};
                if (accepts(rows, point)) solutions.add(point);
            }
            if (solutions.isEmpty()) empty++;
            var budget = new PlanningBudget(0, 10_000_000, 128L << 20, () -> false, System::nanoTime);
            try (var work = new CountBounds(3, rows, budget)) {
                while (!work.step()) {}
                var bounds = work.tightened();
                for (var point : solutions) {
                    if (work.blocked() || !accepts(bounds, point))
                        throw new AssertionError("removed feasible point " + sample + " " + Arrays.toString(point));
                    checks++;
                }
            }
            if (budget.reservedBytes() != 0) throw new AssertionError("bounds leak at " + sample);
        }
        if (checks == 0 || empty == 0) throw new AssertionError("empty campaign");
        System.out.printf("BOUNDS_PASS cases=5000 empty=%d preserved_feasible_points=%d%n", empty, checks);
    }
}
