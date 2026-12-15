// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Independent permutation oracle for compressed, exact-one resource signatures. */
public final class CountCoverMatchingTest {
    private static final int SIZE = 4;
    private static final int VARS = SIZE * SIZE;

    public static void main(String[] args) {
        int positive = 0, negative = 0, packed = 0;
        for (int seed = 0; seed < 96; seed++) {
            var random = new Random(1397L + seed);
            var low = new BigInteger[VARS];
            var high = new BigInteger[VARS];
            for (int i = 0; i < VARS; i++) {
                low[i] = BigInteger.ONE.shiftLeft(90).multiply(BigInteger.valueOf(random.nextInt(7) - 3));
                high[i] = low[i].add(BigInteger.ONE);
            }
            var rows = new ArrayList<ExactLinearProgram.Constraint>();
            // One choice per task and one task per resource. The normalized
            // resource row may use either the upper or lower orientation.
            for (int axis = 0; axis < 2; axis++) for (int i = 0; i < SIZE; i++) {
                var terms = new LinkedHashMap<Integer, BigInteger>();
                for (int j = 0; j < SIZE; j++)
                    terms.put(axis == 0 ? SIZE * i + j : SIZE * j + i, BigInteger.ONE);
                equation(rows, terms, sum(terms, low).add(BigInteger.ONE), random.nextBoolean());
            }
            if (seed % 6 != 0) {
                var costs = new LinkedHashMap<Integer, BigInteger>();
                for (int i = 0; i < VARS; i++) {
                    var a = BigInteger.valueOf(random.nextInt(41) - 20);
                    if (seed % 3 == 1) a = a.shiftLeft(1100).add(BigInteger.valueOf(i));
                    costs.put(i, a);
                }
                var target = sum(costs, low);
                for (int i = 0; i < SIZE; i++) {
                    // Odd trials deliberately price a repeated resource.
                    int resource = seed % 2 == 0 ? i : i / 2;
                    target = target.add(costs.get(SIZE * i + resource));
                }
                equation(rows, costs, target, random.nextBoolean());
            }
            boolean feasible = enumerate(rows, low.clone(), 0, 0);
            if (feasible) positive++; else negative++;
            for (int order = 0; order < 3; order++) {
                if (order > 0) Collections.shuffle(rows, random);
                var budget = new PlanningBudget(0, 1_000_000, 32L << 20, () -> false, System::nanoTime);
                try (var search = new CountMeetInMiddle(rows, low, high, budget, 1024).retained()) {
                    for (;;) {
                        while (!search.step()) {}
                        if (!search.paused()) break;
                        search.resume(31);
                    }
                    BigInteger[] point = search.counts();
                    check(feasible == (point != null) && feasible != search.infeasible(),
                            "Permutation oracle mismatch " + seed + "/" + order);
                    if (point != null) {
                        for (int i = 0; i < VARS; i++) check(point[i].equals(low[i]) || point[i].equals(high[i]),
                                "Non-binary assignment");
                        check(valid(rows, point), "Invalid original assignment");
                    }
                    if (budget.diagnostics().contains("count_match_covers")) packed++;
                }
                check(budget.reservedBytes() == 0, "Leaked cover table");
            }
        }
        check(positive >= 48 && negative >= 24 && packed >= 96, "Insufficient cover or oracle coverage");
        System.out.println("Unit-cover matching: 288 ordered boxes, 24 permutations each; packed=" + packed +
                ", SAT=" + positive + ", UNSAT=" + negative);
    }

    private static boolean enumerate(List<ExactLinearProgram.Constraint> rows, BigInteger[] point, int task, int used) {
        if (task == SIZE) return valid(rows, point);
        boolean feasible = false;
        for (int i = 0; i < SIZE; i++) if ((used & (1 << i)) == 0) {
            int index = SIZE * task + i;
            point[index] = point[index].add(BigInteger.ONE);
            feasible |= enumerate(rows, point, task + 1, used | (1 << i));
            point[index] = point[index].subtract(BigInteger.ONE);
        }
        return feasible;
    }

    private static void equation(List<ExactLinearProgram.Constraint> rows, Map<Integer, BigInteger> terms,
                                 BigInteger rhs, boolean reverse) {
        var opposite = new LinkedHashMap<Integer, BigInteger>();
        terms.forEach((id, value) -> opposite.put(id, value.negate()));
        var a = new ExactLinearProgram.Constraint(terms, rhs);
        var b = new ExactLinearProgram.Constraint(opposite, rhs.negate());
        rows.add(reverse ? b : a);
        rows.add(reverse ? a : b);
    }

    private static boolean valid(List<ExactLinearProgram.Constraint> rows, BigInteger[] point) {
        for (var row : rows) if (sum(row.terms(), point).compareTo(row.upper()) > 0) return false;
        return true;
    }

    private static BigInteger sum(Map<Integer, BigInteger> terms, BigInteger[] point) {
        BigInteger result = BigInteger.ZERO;
        for (var e : terms.entrySet()) result = result.add(point[e.getKey()].multiply(e.getValue()));
        return result;
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
