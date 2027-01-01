// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.List;

/** A scoped local portfolio: retain the proving frontier while repairing its integer kernel. */
final class CountConditionalSearch implements AutoCloseable {
    private static final String LCG = "count_conditional_lcg";
    private static final String AFFINE = "count_conditional_affine";
    private final List<ExactLinearProgram.Constraint> rows;
    private final PlanningBudget budget;
    private boolean triedRepair, wide;
    private CountModelViews.Domains root;
    private int inspectedBounds;
    private AnytimeQueue competition;
    private CountLcg lcg;
    private CountAffineLattice lattice;
    private BigInteger[] counts;
    private boolean complete, infeasible;
    private long inspected;

    static boolean enabled(PlanningBudget budget) {
        return budget.algorithmEnabled(LCG) || budget.algorithmEnabled(AFFINE);
    }

    static long workspaceBytes(int variables, int rows, long terms, PlanningBudget budget) {
        return budget.algorithmEnabled(LCG) ? CountLcg.workspaceBytes(variables, rows, terms) : 0;
    }

    CountConditionalSearch(List<ExactLinearProgram.Constraint> rows, BigInteger[] lower, BigInteger[] upper,
                           PlanningBudget budget) {
        this(rows, lower, upper, budget, -1);
    }

    CountConditionalSearch(List<ExactLinearProgram.Constraint> rows, BigInteger[] lower, BigInteger[] upper,
                           PlanningBudget budget, long terms) {
        this.rows = rows;
        this.budget = budget;
        if (budget.algorithmEnabled(LCG)) lcg = terms < 0 ? new CountLcg(rows, lower, upper, budget) :
                new CountLcg(rows, lower, upper, budget, terms);
        // Without propagation the proposal sees only the declared box. It
        // checks finite bounds itself and has no authority to reject a tuple.
        else if (budget.algorithmEnabled(AFFINE)) lattice = new CountAffineLattice(rows, lower, upper, budget, true);
        else complete = true;
    }

    private boolean inspectRoot() {
        if (!budget.algorithmEnabled(AFFINE)) return true;
        if (root == null) root = lcg.rootBox();
        while (inspectedBounds < root.size()) {
            budget.charge(1);
            int id = inspectedBounds++;
            var high = root.upper(id);
            if (high == null) return true;
            wide |= high.subtract(root.lower(id)).compareTo(BigInteger.ONE) > 0;
            if (!budget.continueTurn()) return false;
        }
        if (wide) {
            // Propagation may have closed an initially unbounded box. The
            // root snapshot is only a proposal, never a proof.
            lattice = new CountAffineLattice(rows, root.lower(), root.upper(), budget, true);
            competition = new AnytimeQueue(budget);
            competition.add(lcg, LCG, 0, inspected);
            competition.add(lattice, AFFINE);
        }
        return true;
    }

    boolean offerAnotherTuple() {
        return triedRepair && lattice == null && lcg != null;
    }

    boolean step() {
        if (complete) return true;
        budget.checkpoint();
        if (lcg == null) return advance(false);
        if (!triedRepair) {
            if (!lcg.exploredBox()) {
                long before = budget.turnTicks();
                try {
                    return advance(true);
                } finally {
                    inspected += budget.turnTicks() - before;
                }
            }
            if (!inspectRoot()) return false;
            triedRepair = true;
            root = null;
            if (budget.yieldRequested()) return false;
        }
        if (lattice == null) return advance(true);
        var task = competition.select();
        try (var turn = task.begin()) {
            return consume(task.key() == lcg);
        }
    }

    private boolean advance(boolean proving) {
        try (var service = budget.algorithm(proving ? LCG : AFFINE)) {
            return consume(proving);
        }
    }

    private boolean consume(boolean proving) {
        if (proving) {
            if (!lcg.step()) return false;
            counts = lcg.counts();
            infeasible = lcg.infeasible();
            lcg.close();
            lcg = null;
        } else {
            if (!lattice.step()) return false;
            counts = lattice.counts();
            if (counts != null && lcg != null) lcg.publishPartial();
            lattice.close();
            lattice = null;
        }
        CountCursor.produced(counts, budget, null);
        if (competition != null) competition.finish();
        competition = null;
        return complete = counts != null || infeasible || lcg == null && lattice == null;
    }

    boolean infeasible() { return infeasible; }
    BigInteger[] counts() { return counts; }

    @Override public void close() {
        complete = true;
        root = null;
        if (lcg != null) lcg.close();
        if (lattice != null) lattice.close();
        lcg = null;
        lattice = null;
        if (competition != null) competition.finish();
        competition = null;
    }
}
