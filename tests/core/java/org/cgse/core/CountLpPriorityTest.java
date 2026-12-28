// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;
import static org.cgse.core.ExactLinearProgram.Constraint;

/** A suspended pivot sequence is retained even when its arm loses exclusive service. */
public final class CountLpPriorityTest {

    private static final int N = 32;

    public static void main(String[] args) throws ReflectiveOperationException {
        // Observe the actual suspension, without replacing any LP or counters.
        var field = CountLpSearch.class.getDeclaredField("search");
        field.setAccessible(true);
        var rows = model();
        boolean cold = false, later = false;
        for (long grant = CountPortfolioPolicy.MIN_QUANTUM; grant <= CountPortfolioPolicy.MAX_QUANTUM;
                grant += CountPortfolioPolicy.MIN_QUANTUM) {
            var budget = new PlanningBudget(0, 4_000_000, 32L << 20, () -> false, System::nanoTime);
            // Sibling branches may have already claimed these request-wide visits.
            budget.claimLpProximity();
            budget.claimLpCore();
            var low = new BigInteger[N];
            var high = new BigInteger[N];
            Arrays.fill(low, ZERO);
            Arrays.fill(high, ONE);
            try (var reduction = new CountReduction(rows, low, high, budget)) {
                while (!reduction.step()) {}
                try (var lp = CountLpSearch.create(reduction, N, budget)) {
                    if (lp == null) throw new AssertionError("No weighted LP");
                    lp.resume(grant);
                    while (!lp.step()) {}
                    var owner = (CountLcg) field.get(lp);
                    if (!owner.pendingRelaxation() || owner.cutProgress() != 0) continue;
                    boolean first = owner.relaxationPoint() == null;
                    if (!lp.retained() || lp.infeasible() || lp.counts() != null)
                        throw new AssertionError("Unfinished pivot published a conclusion");
                    if (lp.continueOnCuts() != first || (lp.ordinaryService() == 0) != first)
                        throw new AssertionError(first ? "Lost initial LP service" : "Later LP renewed priority");
                    if (!first) lp.resume(CountPortfolioPolicy.MAX_QUANTUM);
                    while (!lp.step()) {}
                    var x = lp.counts();
                    if (x == null || lp.infeasible() || lp.retained() || lp.continueOnCuts())
                        throw new AssertionError("Retained LP did not finish");
                    for (var value : x)
                        if (!value.equals(ZERO) && !value.equals(ONE)) throw new AssertionError("Non-Boolean point");
                    for (var row : rows) {
                        var total = ZERO;
                        for (var entry : row.terms().entrySet())
                            total = total.add(entry.getValue().multiply(x[entry.getKey()]));
                        if (total.compareTo(row.upper()) > 0) throw new AssertionError("Original row violated");
                    }
                    cold |= first;
                    later |= !first;
                }
            } finally {
                if (budget.reservedBytes() != 0) throw new AssertionError("Retained LP memory");
            }
            if (cold && later) return;
        }
        throw new AssertionError("Both suspension boundaries must be exercised");
    }

    private static List<Constraint> model() {
        var rows = new ArrayList<Constraint>();
        var random = new Random(3);
        // Alternate supply and demand. Even-indexed lots cover the order
        // exactly. Only rows and Boolean bounds enter the search.
        for (int r = 0; r < N / 3; r++) {
            var terms = new LinkedHashMap<Integer, BigInteger>();
            var rhs = ZERO;
            for (int i = 0; i < N; i++) {
                var a = valueOf((r % 2 == 0 ? -1 : 1) * (1 + random.nextInt(19)));
                terms.put(i, a);
                if (i % 2 == 0) rhs = rhs.add(a);
            }
            rows.add(new Constraint(terms, rhs));
        }
        return rows;
    }
}
