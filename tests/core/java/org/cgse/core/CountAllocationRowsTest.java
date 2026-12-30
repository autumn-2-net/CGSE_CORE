// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

public final class CountAllocationRowsTest {
    public static void main(String[] args) {
        eliminationEvidence();
        exercise(weighted(), 32, 20_000_000, true);
        for (long cap : new long[]{40_000_000, Integer.MAX_VALUE, Long.MAX_VALUE}) {
            exercise(packingRows(100, false), 100, cap, false);
        }
        System.out.println("Allocation row replay passed");
    }

    private static void exercise(List<ExactLinearProgram.Constraint> rows, int n, long cap, boolean triple) {
        var budget = budget(cap);
        var lo = filled(n, 0);
        var hi = filled(n, 1);
        var planted = filled(n, 0);
        for (int i = 0; i < n; i += triple ? 3 : 2) planted[i] = BigInteger.ONE;
        check(valid(rows, lo, hi, planted), "Invalid planted assignment");
        if (triple) {
            var result = CountModelReplay.solve("main-counts", rows, lo, hi, budget, cap);
            var witness = result.counts();
            check(!result.infeasible() && witness != null && witness.length == n && valid(rows, lo, hi, witness),
                    "Missing or invalid original-domain witness");
            check(budget.nodes() <= cap && budget.reservedBytes() == 0, "Joint search exceeded allowance");
            return;
        }
        var queue = new AnytimeQueue(budget);
        try (var models = CountModelViews.create(rows, lo, hi, budget);
             var search = new CountViewSearch(models, budget)) {
            models.compileLight();
            queue.add(search);
            // Bound actual debits, even when the request allows an effectively unlimited search.
            while (budget.nodes() < Math.min(cap, 524288L)) {
                try (var turn = queue.select().begin()) {
                    search.resume();
                    while (!search.step()) {}
                }
                check(!search.infeasible(), "Rejected a funded assignment");
                if (search.counts() != null || !search.retained()) break;
            }
            var point = search.counts();
            check(point != null && point.length == n && valid(rows, lo, hi, point), "Missing or invalid original-domain witness");
        } finally { check(budget.reservedBytes() == 0, "Leaked search"); }
    }

    private static void eliminationEvidence() {
        var independent = new ArrayList<ExactLinearProgram.Constraint>();
        equation(independent, 5, 2, 3, 0, 0);
        equation(independent, 7, 0, 2, 5, 0);
        checkLattice(independent, filled(4, 0), filled(4, 2), true);

        // Two syntactically different weighted rows, but only one rank gain.
        var duplicate = new ArrayList<ExactLinearProgram.Constraint>();
        equation(duplicate, 5, 2, 3, 0, 0);
        equation(duplicate, 10, 4, 6, 0, 0);
        checkLattice(duplicate, filled(4, 0), filled(4, 2), false);

        // Independent in ambient coordinates, dependent in the actual free box.
        var fixed = new ArrayList<ExactLinearProgram.Constraint>();
        equation(fixed, 10, 2, 3, 5, 0);
        equation(fixed, 17, 4, 6, 7, 0);
        var low = filled(4, 0);
        var high = filled(4, 2);
        low[2] = high[2] = BigInteger.ONE;
        low[3] = high[3] = BigInteger.ONE;
        checkLattice(fixed, low, high, false);

        // Exact rank is one. Trial faces may reduce the basis, but are not
        // evidence of a second exact balance and must not earn this preference.
        var trial = new ArrayList<ExactLinearProgram.Constraint>();
        equation(trial, 2, 1, 1, 0, 0);
        equation(trial, 3, 1, 1, 0, 1);
        trial.add(row(-2, -2, 0, -3, 0));
        trial.add(row(-3, 0, -3, -2, 0));
        low = filled(4, 0);
        high = filled(4, 2);
        low[3] = high[3] = BigInteger.ONE;
        checkLattice(trial, low, high, false);
    }

    private static void checkLattice(List<ExactLinearProgram.Constraint> rows, BigInteger[] low, BigInteger[] high,
                                     boolean expectedEvidence) {
        // Exhaust the tiny original box independently, before running the tool.
        boolean satisfiable = false;
        for (int encoded = 0; encoded < 81; encoded++) {
            var point = new BigInteger[4];
            int value = encoded;
            for (int i = 0; i < 4; i++, value /= 3) point[i] = BigInteger.valueOf(value % 3);
            satisfiable |= valid(rows, low, high, point);
        }
        check(satisfiable, "Bad planted rank fixture");
        var budget = budget(2_000_000);
        boolean observed = false;
        try (var search = new CountAffineLattice(rows, low, high, budget)) {
            while (true) {
                boolean done = search.step();
                observed |= search.hasCoupledElimination();
                if (!expectedEvidence) check(!observed, "Redundant/fixed/trial rows earned exact-rank preference");
                if (done) break;
            }
            check(observed == expectedEvidence, "Lost real exact elimination");
            if (search.counts() != null) check(valid(rows, low, high, search.counts()), "Invalid lattice witness");
        }
        check(budget.reservedBytes() == 0, "Lattice evidence leaked");
    }

    private static List<ExactLinearProgram.Constraint> packingRows(int n, boolean tight) {
        var random = new Random(4917);
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        for (int r = 0; r < 11; r++) {
            var terms = new TreeMap<Integer, BigInteger>();
            long bound = 0;
            for (int i = 0; i < n; i++) {
                int a = 1 + random.nextInt(100);
                if (r == 10) {
                    if (tight) {
                        // The last lower bound forces every preceding capacity to be tight.
                        // Both systems still admit the even columns as a witness.
                        a = 0;
                        for (var row : rows) a -= row.terms().get(i).intValueExact();
                    } else a = -a;
                }
                terms.put(i, BigInteger.valueOf(a));
                if (i % 2 == 0) bound += a;
            }
            rows.add(new ExactLinearProgram.Constraint(terms, BigInteger.valueOf(bound)));
        }
        return rows;
    }

    private static List<ExactLinearProgram.Constraint> weighted() {
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        var random = new Random(17);
        for (int d = 0; d < 2; d++) {
            int[] coefficients = new int[32];
            int rhs = 0;
            for (int i = 0; i < coefficients.length; i++) {
                coefficients[i] = 1 + random.nextInt(1000);
                if (i % 3 == 0) rhs += coefficients[i];
            }
            equation(rows, rhs, coefficients);
        }
        return rows;
    }

    private static ExactLinearProgram.Constraint row(long bound, int... coefficients) {
        var terms = new LinkedHashMap<Integer, BigInteger>();
        for (int i = 0; i < coefficients.length; i++) if (coefficients[i] != 0) terms.put(i, BigInteger.valueOf(coefficients[i]));
        return new ExactLinearProgram.Constraint(terms, BigInteger.valueOf(bound));
    }
    private static void equation(List<ExactLinearProgram.Constraint> rows, int bound, int... coefficients) {
        rows.add(row(bound, coefficients));
        rows.add(row(-bound, Arrays.stream(coefficients).map(v -> -v).toArray()));
    }
    private static boolean valid(List<ExactLinearProgram.Constraint> rows, BigInteger[] low, BigInteger[] high, BigInteger[] point) {
        for (int i = 0; i < point.length; i++) if (point[i].compareTo(low[i]) < 0 || point[i].compareTo(high[i]) > 0) return false;
        for (var row : rows) {
            var sum = BigInteger.ZERO;
            for (var term : row.terms().entrySet()) sum = sum.add(term.getValue().multiply(point[term.getKey()]));
            if (sum.compareTo(row.upper()) > 0) return false;
        }
        return true;
    }
    private static PlanningBudget budget(long work) { return new PlanningBudget(0, work, 64L << 20, () -> false, System::nanoTime); }
    private static BigInteger[] filled(int n, int value) { var result = new BigInteger[n]; Arrays.fill(result, BigInteger.valueOf(value)); return result; }
    private static void check(boolean valid, String message) { if (!valid) throw new AssertionError(message); }
}
