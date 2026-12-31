// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;

/** Interval endpoints and the rows needed to close a new model have different scopes. */
public final class CountSeedStructureTest {
    private static final long MEMORY = 1 << 20;

    private static PlanningBudget budget() {
        return new PlanningBudget(0, 1024, MEMORY, () -> false, System::nanoTime);
    }

    private static ExactLinearProgram.Constraint row(int rhs, int... coefficients) {
        var terms = new LinkedHashMap<Integer, BigInteger>();
        for (int i = 0; i < coefficients.length; i++) {
            if (coefficients[i] != 0) terms.put(i, valueOf(coefficients[i]));
        }
        return new ExactLinearProgram.Constraint(terms, valueOf(rhs));
    }

    private static CountBounds.Seed snapshot(PlanningBudget b, List<ExactLinearProgram.Constraint> rows, int start) {
        try (var parent = new CountBounds(5, rows, b, start)) {
            while (!parent.step()) {}
            if (parent.blocked() || parent.declined()) throw new AssertionError("bad parent");
            return Objects.requireNonNull(parent.snapshot());
        }
    }

    public static void main(String[] args) {
        var cap = row(1, 1, 1, 1);
        var demand = row(-2, -1, -1, -1);
        var unrelated = row(-1, 0, 0, 0, -1);
        var owner = budget();
        try (var parent = snapshot(owner, List.of(cap), 1)) {
            // Individual intervals [0,1] cannot exclude x+y+z >= 2.
            for (var seed : new CountBounds.Seed[]{null, parent}) {
                check(seed, List.of(cap, unrelated, demand), 1, BitSet.valueOf(new long[]{2}), -1, null);
                check(seed, List.of(cap, demand, unrelated), 1, BitSet.valueOf(new long[]{1}), -1, null);
                check(seed, List.of(demand, cap), 2, new BitSet(), -1, null);
                // A different capacity must discard the old endpoints as well.
                check(seed, List.of(row(3, 1, 1, 1), demand), 1, null, 0, valueOf(3));
            }
        }
        // Two disjoint feedstocks supply a pair of demand channels. Adding
        // the two demand rows gives 2t <= 2. Each row alone allows t = 2.
        var a = row(1, 1, 1);
        var b = row(1, 0, 0, 1, 1);
        var c = row(0, -1, 0, -1, 0, 1);
        var d = row(0, 0, -1, 0, -1, 1);
        for (var order : List.of(List.of(a, b, c, d), List.of(b, a, d, c))) {
            try (var parent = snapshot(owner, order.subList(0, 3), 3)) {
                for (var seed : new CountBounds.Seed[]{null, parent}) {
                    check(seed, order, 3, null, 4, ONE);
                    check(seed, order, 4, null, 4, ONE);
                }
            }
        }
        // The parent learned u <= v while both variables were unbounded.
        // A new joint bound on v and w must wake that still-useful row.
        try (var parent = new CountBounds(5, List.of(), owner, 0)) {
            parent.learnGlobal(List.of(row(0, 1, -1)));
            while (!parent.step()) {}
            try (var seed = Objects.requireNonNull(parent.snapshot())) {
                check(seed, List.of(row(2, 0, 1, 1)), 0, null, 0, TWO);
            }
        }
        if (owner.reservedBytes() != 0) throw new AssertionError("leaked seed");
    }

    private static void check(CountBounds.Seed seed, List<ExactLinearProgram.Constraint> rows, int start,
                              BitSet conflict, int variable, BigInteger high) {
        var budget = budget();
        try (var child = new CountBounds(5, rows, budget, start, seed)) {
            while (!child.step()) {}
            if (child.declined() || child.blocked() != (conflict != null) ||
                    !Objects.equals(conflict, child.conflictingAssumptions()))
                throw new AssertionError("proof scope changed, warm=" + (seed != null) + " rows=" + rows);
            if (variable >= 0 && !high.equals(child.upperBounds()[variable]))
                throw new AssertionError("wrong interval " + Arrays.toString(child.upperBounds()));
            if ((seed != null) != (budget.cacheAccessWork() > 0) || budget.searchWork() == 0)
                throw new AssertionError("the model changed and needs fresh propagation");
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("leaked child");
    }
}
