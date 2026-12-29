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

    public static void main(String[] args) {
        var rows = model();
        var strategies = new HashSet<String>();
        for (boolean competing : new boolean[]{false, true}) {
            var budget = new PlanningBudget(0, 4_000_000, 32L << 20, () -> false, System::nanoTime);
            var low = new BigInteger[N];
            var high = new BigInteger[N];
            Arrays.fill(low, ZERO);
            Arrays.fill(high, ONE);
            try (var reduction = new CountReduction(rows, low, high, budget)) {
                while (!reduction.step()) {}
                try (var lp = CountLpSearch.create(reduction, N, budget)) {
                    if (lp == null) throw new AssertionError("No weighted LP");
                    var queue = new AnytimeQueue(budget);
                    var owner = queue.add(lp);
                    if (competing) queue.add(rows);
                    boolean handedOff = false;
                    while (lp.retained()) {
                        var ticket = queue.select();
                        try (var turn = ticket.begin()) {
                            if (ticket != owner) {
                                handedOff = true;
                                budget.check();
                            } else {
                                strategies.add(lp.activeStrategy());
                                if (!lp.step() && (lp.counts() != null || lp.infeasible()))
                                    throw new AssertionError("Unfinished arm published a conclusion");
                            }
                        }
                    }
                    if (competing && !handedOff) throw new AssertionError("LP starved the peer");
                    var x = lp.counts();
                    if (x == null || lp.infeasible()) throw new AssertionError("Lost the LP witness");
                    for (var value : x)
                        if (!value.equals(ZERO) && !value.equals(ONE)) throw new AssertionError("Non-Boolean point");
                    for (var row : rows) {
                        var total = ZERO;
                        for (var entry : row.terms().entrySet())
                            total = total.add(entry.getValue().multiply(x[entry.getKey()]));
                        if (total.compareTo(row.upper()) > 0) throw new AssertionError("Original row violated");
                    }
                }
            } finally {
                if (budget.reservedBytes() != 0) throw new AssertionError("Retained LP memory");
            }
        }
        if (!strategies.containsAll(List.of("count_lp_lcg", "count_lp_proximity", "count_lp_core")))
            throw new AssertionError("Missing LP service " + strategies);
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
