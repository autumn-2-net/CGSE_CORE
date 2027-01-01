// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.List;
import java.util.function.Function;

import org.cgse.core.AlgorithmRequests.*;
import org.cgse.core.ExactLinearProgram.Constraint;

/** Restricted models lend their immutable rows and endpoints until close.
 * A physical caller can obtain a read-only vector, never a negative claim.
 * Proof subproblems use a different result type with no vector export. */
final class CountRequests {
    private CountRequests() {}

    static final String VECTOR = "count_proposal";
    static final String LCG = "count_proposal_lcg";
    static final String QUICK = "count_quick";

    static Handle<BigInteger[]> proposal(List<Constraint> rows, BigInteger[] low, BigInteger[] high,
                                          PlanningBudget budget, boolean flow) {
        return budget.requests.request(new Capability<>(VECTOR, List.of(
                lcg(rows, low, high, budget, flow), quick(rows, low, high, budget))));
    }

    static Provider<BigInteger[]> lcg(List<Constraint> rows, BigInteger[] low, BigInteger[] high,
                                      PlanningBudget budget, boolean flow) {
        return new Provider<>(budget, LCG, () -> new Task<BigInteger[]>() {
            private final CountLpProjection.Size shape = new CountLpProjection.Size(rows, low.length);
            private CountLcg solver;

            @Override public boolean step() {
                if (solver == null) {
                    if (!shape.step(budget, true)) return false;
                    solver = CountLcg.proposal(rows, low, high, budget, flow, shape.terms());
                    if (budget.yieldRequested()) return false;
                }
                return solver.step();
            }

            @Override public BigInteger[] result() { return solver.counts(); }
            @Override public void close() { if (solver != null) solver.close(); }
        });
    }

    static Provider<BigInteger[]> quick(List<Constraint> rows, BigInteger[] low, BigInteger[] high,
                                        PlanningBudget budget) {
        return quick(budget, () -> new CountQuickSolve(rows, low, high, budget).proposalOnly(),
                CountQuickSolve::counts);
    }

    static Handle<Boolean> excludesCounterexample(List<Constraint> rows, BigInteger[] low, BigInteger[] high,
                                                  PlanningBudget budget) {
        return budget.requests.request(quick(budget, () -> new CountQuickSolve(rows, low, high, budget, false, false),
                CountQuickSolve::infeasible));
    }

    private static <T> Provider<T> quick(PlanningBudget budget, java.util.function.Supplier<CountQuickSolve> create,
                                         Function<CountQuickSolve, T> read) {
        return new Provider<>(budget, QUICK, () -> new Task<T>() {
            private final CountQuickSolve solver = create.get();

            @Override public boolean step() { return solver.step(); }
            @Override public T result() { return read.apply(solver); }
            @Override public void close() { solver.close(); }
        });
    }
}
