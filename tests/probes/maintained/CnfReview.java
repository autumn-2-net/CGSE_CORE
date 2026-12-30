// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
// Maintained from CnfReview-30de94fdf36b. The untouched source is in probes/java.

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import org.cgse.core.ExactLinearProgram.Constraint;

import static java.math.BigInteger.*;

/** Compare the Boolean and CDCL backends against the original planted 3-SAT campaign. */
public final class CnfReview {
    private record Clause(int[] variables, boolean[] positive) {
        boolean satisfied(boolean[] truth) {
            for (int i = 0; i < variables.length; i++)
                if (truth[variables[i]] == positive[i]) return true;
            return false;
        }

        Constraint row() {
            var terms = new LinkedHashMap<Integer, BigInteger>();
            int rhs = -1;
            for (int i = 0; i < variables.length; i++) {
                terms.put(variables[i], positive[i] ? ONE.negate() : ONE);
                if (!positive[i]) rhs++;
            }
            return new Constraint(terms, valueOf(rhs));
        }
    }

    private static List<Clause> generate(Random rng, int n) {
        var plant = new boolean[n];
        for (int i = 0; i < n; i++) plant[i] = rng.nextBoolean();
        var clauses = new ArrayList<Clause>();
        for (int row = 0; row < n * 5; row++) {
            var ids = new LinkedHashSet<Integer>();
            while (ids.size() < 3) ids.add(rng.nextInt(n));
            int[] variables = ids.stream().mapToInt(Integer::intValue).toArray();
            var sign = new boolean[]{rng.nextBoolean(), rng.nextBoolean(), rng.nextBoolean()};
            var clause = new Clause(variables, sign);
            if (!clause.satisfied(plant)) {
                int i = rng.nextInt(3);
                sign[i] = plant[variables[i]];
            }
            if (!clause.satisfied(plant)) throw new AssertionError("generator lost its witness");
            clauses.add(clause);
        }
        return clauses;
    }

    private static void verify(List<Clause> clauses, BigInteger[] counts, int n, int index) {
        if (counts.length != n) throw new AssertionError("length at " + index);
        var truth = new boolean[n];
        for (int i = 0; i < n; i++) {
            if (!ONE.equals(counts[i]) && !ZERO.equals(counts[i]))
                throw new AssertionError("non-Boolean witness at " + index);
            truth[i] = ONE.equals(counts[i]);
        }
        for (var clause : clauses)
            if (!clause.satisfied(truth)) throw new AssertionError("invalid 3-SAT witness at " + index);
    }

    public static void main(String[] args) {
        var rng = new Random(9283721);
        int[] solved = new int[2];
        long[] work = new long[2];
        int[] within250k = new int[2];
        for (int index = 0; index < 192; index++) {
            int n = 40 + index % 4 * 16;
            var lo = new BigInteger[n];
            var hi = new BigInteger[n];
            Arrays.fill(lo, ZERO);
            Arrays.fill(hi, ONE);
            var clauses = generate(rng, n);
            var rows = clauses.stream().map(Clause::row).toList();
            for (int mode = 0; mode < 2; mode++) {
                var budget = new PlanningBudget(0, 2_000_000, 256L << 20, () -> false, System::nanoTime);
                BigInteger[] x;
                boolean impossible;
                try {
                    if (mode == 0) {
                        try (var solver = new CountBoolean(rows, lo, hi, budget)) {
                            while (!solver.step()) {}
                            x = solver.counts();
                            impossible = solver.infeasible();
                        }
                    } else {
                        try (var solver = new CountCdcl(rows, lo, hi, budget)) {
                            while (!solver.step()) {}
                            x = solver.counts();
                            impossible = solver.infeasible();
                        }
                    }
                    if (impossible) throw new AssertionError("rejected planted witness at " + index);
                    if (x == null) throw new AssertionError("missed planted witness at " + index);
                    verify(clauses, x, n, index);
                    if (budget.nodes() <= 250_000) within250k[mode]++;
                    solved[mode]++;
                } finally {
                    if (budget.reservedBytes() != 0) throw new AssertionError("leak at " + index);
                    work[mode] += budget.nodes();
                }
            }
        }
        System.out.printf("3-SAT models=192 budget=2000000 Boolean=%d CDCL=%d within250k=(%d,%d)"
                + " work=(%d,%d)%n", solved[0], solved[1], within250k[0], within250k[1], work[0], work[1]);
    }
}
