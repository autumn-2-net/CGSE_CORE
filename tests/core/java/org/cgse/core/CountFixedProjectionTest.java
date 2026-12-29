// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;

public final class CountFixedProjectionTest {
    private static void encode(boolean impossible, long bytes) {
        var low = new BigInteger[1025];
        Arrays.fill(low, ONE.shiftLeft(90).negate());
        var high = low.clone();
        low[1024] = ZERO;
        high[1024] = TWO;
        var rhs = low[0].multiply(TWO).subtract(valueOf(impossible ? 3 : 2));
        var rows = List.of(new ExactLinearProgram.Constraint(Map.of(0, TWO, 1024, ONE.negate()), rhs));
        var budget = new PlanningBudget(0, 262144, bytes, () -> false, System::nanoTime);
        try (var search = new CountDomainSearch(rows, low, high, budget)) {
            while (!search.step()) {}
            if (bytes == 1) {
                if (search.counts() != null || search.infeasible()) throw new AssertionError("Refusal became a result");
            } else if (impossible) {
                if (!search.infeasible() || search.counts() != null) throw new AssertionError("Skipped constant offset");
            } else if (!Arrays.equals(search.counts(), high) || search.infeasible())
                throw new AssertionError("Projection did not restore the unique original vector");
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Projection memory retained");
    }

    private static void groups(int n) {
        var low = new BigInteger[n];
        Arrays.fill(low, ONE);
        var high = low.clone();
        int[] sizes = {2, 69, 3};
        int[] weights = {7, 31, 17};
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        // Fixed coefficients must not hide the uniform live capacity terms.
        for (int group = 0; group < 3; group++) {
            var terms = new TreeMap<Integer, BigInteger>();
            terms.put(10, TWO);
            for (int j = 0; j < 3; j++) {
                int id = group * 3 + j;
                terms.put(id, ONE);
                high[id] = low[id].add(valueOf(sizes[group]));
            }
            rows.add(new ExactLinearProgram.Constraint(terms, valueOf(sizes[group] + 5)));
        }
        for (int j = 0; j < 3; j++) {
            var terms = new TreeMap<Integer, BigInteger>();
            for (int g = 0; g < 3; g++) terms.put(3 * g + j, valueOf(-weights[g]));
            long demand = 7 + 31 + 17 + 7L * (j < 2 ? 1 : 0) + 31L * 23 + 17;
            rows.add(new ExactLinearProgram.Constraint(terms, valueOf(-demand)));
        }
        // The group itself implies this looser individual bound.
        high[7] = high[7].add(ONE);
        var b = new PlanningBudget(0, 1_000_000, 128L << 20, () -> false, System::nanoTime);
        try (var grouped = CountAllocationLayout.offer(rows, low, high, b).search()) {
            if (!(grouped instanceof CountGroupedPartition)) throw new AssertionError("Lost active capacity groups");
            CountFrontierChecks.finish(b, 1, grouped::step);
            if (grouped.counts() == null) throw new AssertionError("Group missed allocation");
            HistoricalCountAssertions.verify(rows, low, high, grouped.counts());
        }
        try (var views = CountModelViews.create(rows, low, high, b); var search = new CountViewSearch(views, b)) {
            search.resume();
            search.mode(CountPortfolioPolicy.Mode.PROOF);
            CountFrontierChecks.visit(b, 1, search::step);
            if (search.infeasible() || search.candidateOrigin() != null &&
                    search.candidateOrigin().engine().equals("grouped_partition"))
                throw new AssertionError("Candidate leaked into a proof turn");
            search.mode(CountPortfolioPolicy.Mode.FIRST_WITNESS);
            CountFrontierChecks.finish(search, b, 4096);
            var x = search.counts();
            if (x == null || search.infeasible() || x.length != n) throw new AssertionError("Lost feasible allocation");
            for (int i = 0; i < n; i++) if (x[i].compareTo(low[i]) < 0 || x[i].compareTo(high[i]) > 0)
                throw new AssertionError("Changed original domain");
            for (var row : rows) {
                var sum = ZERO;
                for (var term : row.terms().entrySet()) sum = sum.add(term.getValue().multiply(x[term.getKey()]));
                if (sum.compareTo(row.upper()) > 0) throw new AssertionError("Lost original row");
            }
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Group memory retained");
    }

    public static void main(String[] args) {
        for (boolean impossible : List.of(false, true)) {
            encode(impossible, 1);
            encode(impossible, 2L << 20);
        }
        groups(11);
        groups(513);
        System.out.println("Fixed-column projection retained shifted capacities and exact feasibility");
    }
}
