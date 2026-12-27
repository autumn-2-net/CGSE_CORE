// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** One finite-domain oracle independently checks three proof producers. */
public final class CountDomainDifferentialTest {
    private static final BigInteger Z = BigInteger.ZERO, O = BigInteger.ONE;
    private static final int N = 6;
    private static final int[] closed = new int[3], returned = new int[3];
    private static ExactLinearProgram.Constraint row(int rhs, int... terms) {
        var map = new LinkedHashMap<Integer, BigInteger>();
        for (int i = 0; i < terms.length; i += 2) map.put(terms[i], BigInteger.valueOf(terms[i + 1]));
        return new ExactLinearProgram.Constraint(map, BigInteger.valueOf(rhs));
    }
    private static boolean valid(List<ExactLinearProgram.Constraint> rows, BigInteger[] values, int fixed) {
        if (values.length != N || !O.equals(values[fixed])) return false;
        for (var value : values) if (!Z.equals(value) && !O.equals(value)) return false;
        for (var r : rows) {
            BigInteger sum = Z;
            for (var e : r.terms().entrySet()) sum = sum.add(e.getValue().multiply(values[e.getKey()]));
            if (sum.compareTo(r.upper()) > 0) return false;
        }
        return true;
    }
    private static void check(int solver, boolean proof, BigInteger[] candidate, int solutions,
                              List<ExactLinearProgram.Constraint> rows, int fixed, String detail) {
        if (proof && (solutions > 0 || candidate != null))
            throw new AssertionError("false closure by solver=" + solver + " " + detail);
        if (candidate != null && !valid(rows, candidate, fixed))
            throw new AssertionError("bad point solver=" + solver + " " + Arrays.toString(candidate) + " " + detail);
        if (proof) closed[solver]++;
        if (candidate != null) returned[solver]++;
    }
    public static void main(String[] args) {
        for (String mode : args.length == 0 ? new String[]{"next", "old"} : args) {
            Arrays.fill(closed, 0);
            Arrays.fill(returned, 0);
            for (int i = 0; i < 40; i++) run(i, !mode.equals("old"));
            if (Arrays.stream(closed).anyMatch(x -> x == 0) || returned[1] == 0 || returned[2] == 0)
                throw new AssertionError("unexercised proof or candidate path");
        }
    }
    private static void run(int k, boolean next) {
        var r = new Random(0x5af420L + k * 1453L);
        var perm = new ArrayList<>(List.of(0, 1, 2, 3, 4, 5));
        Collections.shuffle(perm, r);
        int x = perm.get(0), y = perm.get(1), z = perm.get(2), escape = perm.get(3), fixed = perm.get(4);
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        int mode = k % 5;
        if (mode == 0) {
            // The only feasible x,y are 0,0. Artificially saturating the
            // capacity x+y<=1 makes the guessed subproblem inconsistent.
            rows.add(row(1, x, 1, y, 1));
            rows.add(row(0, x, -1, y, 1));
            rows.add(row(0, x, 1, y, -1));
        } else if (mode == 1 || mode == 2) {
            // With escape=0 this is the fractional odd triangle. Mode 2
            // has a valid solution via escape=1 even though its LP seed is 0.
            for (int[] pair : new int[][]{{x, y}, {y, z}, {z, x}}) for (int sign : new int[]{1, -1}) {
                int q = mode == 2 ? escape : fixed;
                int rhs = mode == 2 ? sign : 2 * sign;
                rows.add(row(rhs, pair[0], sign, pair[1], sign, q, sign));
            }
        } else if (mode == 3) {
            // Fixing x=0 in a trial loses the only possible x,y pair.
            rows.add(row(-1, x, -1, y, -1));
            rows.add(row(1, x, 1, y, 1));
            rows.add(row(3, x, 2, y, 4));
        } else {
            // Neither row is a saturation candidate. Integral closure of
            // this proper projection remains valid in the larger domain.
            rows.add(row(5, x, 2, y, 4, z, 4));
            rows.add(row(-5, x, -2, y, -4, z, -4));
            rows.add(row(0, x, 1, y, -1));
        }
        // Fixed-column substitution under a nontrivial sign. This row is
        // tautological over binary assignments once the fixed one is removed.
        rows.add(row(-1, fixed, -3, x, 1, y, 1));
        Collections.shuffle(rows, r);
        int solutions = 0;
        var assignment = new BigInteger[N];
        for (int mask = 0; mask < 1 << N; mask++) {
            for (int i = 0; i < N; i++) assignment[i] = (mask & (1 << i)) == 0 ? Z : O;
            if (valid(rows, assignment, fixed)) solutions++;
        }
        if ((solutions == 0) != (mode == 1 || mode == 4)) throw new AssertionError("oracle " + k);
        var budget = new PlanningBudget(0, 4_000_000, 1_000_000, 0, 64L << 20, () -> false, System::nanoTime, next);
        var lower = new BigInteger[N];
        var upper = new BigInteger[N];
        var partial = new BigInteger[N];
        var point = new ExactRational[N];
        var binary = new double[N];
        var cost = new BigInteger[N];
        for (int i = 0; i < N; i++) {
            lower[i] = i == fixed ? O : Z;
            upper[i] = O;
            cost[i] = BigInteger.valueOf(r.nextInt(13) - 6);
            int twice = i == fixed ? 2 : i == x || i == y || i == z ? 1 : 0;
            binary[i] = twice / 2.0;
            point[i] = new ExactRational(BigInteger.valueOf(twice), BigInteger.TWO);
        }
        if (mode == 3) partial[x] = Z;
        if (mode == 2) partial[escape] = Z;
        // This row is false for every assignment. It may never be used as
        // a hard constraint in the Boolean core.
        var price = row(-200, escape, 100, fixed, -2, y, 1);
        String detail = "case=" + k + " columns=" + perm + " rows=" + rows + " oracle=" + solutions;
        try {
            try (var solve = new CountConditioning(rows, lower, upper, partial, budget)) {
                while (!solve.step()) {}
                check(0, solve.infeasible(), solve.counts(), solutions, rows, fixed, detail);
            }
            try (var solve = CountLpCoreSearch.create(rows, lower, upper, binary, price, budget)) {
                if (solve == null) throw new AssertionError("declined core " + detail);
                while (!solve.step()) {}
                check(1, solve.infeasible(), solve.counts(), solutions, rows, fixed, detail);
            }
            try (var solve = new CountBranchProbe(rows, lower, upper, point, x, budget).objective(cost)) {
                while (!solve.step()) {}
                check(2, solve.infeasible(), solve.counts(), solutions, rows, fixed, detail);
            }
        } finally {
            if (budget.reservedBytes() != 0) throw new AssertionError("leak " + detail);
        }
    }
}
