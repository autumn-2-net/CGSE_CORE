// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.List;

/**
 * A primary branch owns one node of the partition. Root companions may find a
 * point or refute their exact assumption-free domain, but their exhaustion
 * never closes a primary node. The certificate role improves proofs only.
 */
enum CountBranchRole {
    PRIMARY("count_branch"),
    LEARNING_RATE("count_root_learning_rate"),
    LCG("count_root_lcg"),
    CERTIFICATE("count_root_certificate"),
    INTEGER_RELAXATION("count_root_integer_lcg");

    static final List<CountBranchRole> COMPANIONS =
            List.of(LEARNING_RATE, LCG, CERTIFICATE, INTEGER_RELAXATION);

    final String id;

    CountBranchRole(String id) { this.id = id; }

    /** Root alternatives operate on this precise reduced domain. */
    CountCursor.Binding open(CountReduction reduction, PlanningBudget budget) {
        var rows = reduction.rows();
        var low = reduction.lower();
        var high = reduction.upper();
        if (this == LEARNING_RATE)
            return CountCursor.Binding.reduced(
                    new CountDomainSearch(rows, low, high, budget, CountCdcl.Branching.LEARNING_RATE), reduction);
        if (!lcg()) throw new IllegalStateException("Not an auxiliary domain " + this);
        int anchor = this == INTEGER_RELAXATION ? CountIntegerLpLearning.support(rows, low, high, budget) : -1;
        if (this == INTEGER_RELAXATION && anchor < 0) return null;
        var solver = new CountLcg(rows, low, high, budget);
        try {
            solver.minimizeIntegerConflicts();
            if (this == INTEGER_RELAXATION) {
                solver.integerRelaxation(anchor);
                if (solver.learnedRelaxationEnabled())
                    budget.note("count_integer_lp_auxiliary", "bounded_integer_support; retained_root_witness; shared_request_budget");
            }
            return CountCursor.Binding.reduced(solver, reduction);
        } catch (RuntimeException | Error stop) {
            solver.close();
            throw stop;
        }
    }

    boolean primary() { return this == PRIMARY; }
    boolean proofOnly() { return this == CERTIFICATE; }
    boolean lcg() { return this == LCG || this == INTEGER_RELAXATION; }
}
