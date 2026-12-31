// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * Stock and bounded or open purchases share the same primal producers.
 * Each producer gets a private overlay on the same sparse rows. Startup
 * adjustments cannot change another producer's constraints. Only the
 * enclosing order or purchase box can certify proposals and own proofs.
 */
final class CountProposals<K> implements AutoCloseable {
    private final AnytimeQueue queue;
    private final PlanningBudget budget;
    private final AnytimeQueue.Ticket demand, cycle;
    private long demandSpace, cycleSpace;
    private CountModelCompilation<K> compile;
    private RecipeCountModel<K> rows;
    private AnytimeQueue.Ticket tree;
    private Function<RecipeCountModel<K>, IntegerCountSearch<K>> open;
    private IntegerCountSearch<K> counts;
    private CountDemandSearch<K> amounts;
    private CountCyclicStockSearch<K> cycles;
    private AllocationSearch.Candidate<K> assembly;
    private GraphPlan<K> result;

    CountProposals(GraphCompiler<K> compiler, K target, long amount, Map<K, Long> stock, Set<K> supplied,
                   Set<K> physical, Map<K, Long> seeds, Set<String> excluded, boolean preserve,
                   boolean force, boolean cyclic, PlanningBudget budget, long started) {
        this.budget = budget;
        queue = new AnytimeQueue(budget);
        compile = new CountModelCompilation<>(compiler, target, amount, stock, seeds, supplied, excluded, force,
                physical != null, budget);
        demand = queue.optional(CountDemandSearch.class, "count_proposal_demand");
        if (demand != null) {
            amounts = new CountDemandSearch<>(compiler, target, amount, stock, supplied, seeds, excluded,
                    preserve, force, budget, started);
            if (physical != null) amounts.terminalBoundary(physical);
        }
        cycle = cyclic && compiler.mode() == GraphMode.FULL ?
                queue.optional(CountCyclicStockSearch.class, "count_proposal_cycle") : null;
        if (cycle != null) {
            cycles = new CountCyclicStockSearch<>(compiler, target, amount, stock, supplied, seeds, excluded,
                    preserve, force, budget, started);
            if (physical != null) cycles.terminalBoundary(physical, null);
        }
    }

    /** The integer lane sees exactly the same rows as the two projections.
     * They both keep their private overlays. Only the paired owner releases
     * the root model, after every reader has stopped. */
    void addTree(Function<RecipeCountModel<K>, IntegerCountSearch<K>> start) {
        if (compile == null || tree != null) throw new IllegalStateException("Not a new count portfolio");
        tree = queue.optional(IntegerCountSearch.class, "count_proposal_tree");
        if (tree != null) open = start;
    }

    boolean step() {
        if (compile != null) {
            if (amounts == null && cycles == null && tree == null) return true;
            if (!compile.step()) return false;
            rows = compile.take();
            compile.close();
            compile = null;
            if (rows == null) return true;
            if (amounts != null) amounts.shareRows(rows);
            if (cycles != null) cycles.borrow(rows);
            return false;
        }
        if (result != null || rows == null) return true;
        // A sibling can occupy the workspace for the entire visit.
        // Only wake a parked ticket when its actual reservation fits.
        // If all siblings are parked or retired, select() ends this scope.
        if (demandSpace != 0 || cycleSpace != 0) {
            budget.checkpoint();
            long room = budget.availableBytes();
            if (demandSpace != 0 && room >= demandSpace) {
                demandSpace = 0;
                demand.ready(true);
            }
            if (cycleSpace != 0 && room >= cycleSpace) {
                cycleSpace = 0;
                cycle.ready(true);
            }
        }
        var lane = queue.select();
        if (lane == null) {
            // Nobody can release space or make progress in this scope.
            // Drop the private views without closing any proof domain.
            close();
            return true;
        }
        try (var turn = lane.begin()) {
            budget.relay();
            if (lane == demand) {
                if (!amounts.step(this::waitForDemand)) return false;
                result = amounts.result();
                if (result != null) assembly = amounts.assembly();
                else { amounts.close(); amounts = null; }
            } else if (lane == tree) {
                if (counts == null) {
                    counts = open.apply(rows);
                    open = null;
                }
                boolean done = counts.step();
                result = counts.confirmedPlan();
                if (result == null && !done) return false;
                // A proved contradiction closes this purchase box only.
                // An exhausted search leaves both other lanes available.
                if (result == null && counts.confirmedInfeasible()) return true;
                if (result == null) { counts.close(); counts = null; tree = null; }
            } else {
                if (!cycles.step(this::waitForCycle)) return false;
                result = cycles.result();
                if (result != null) assembly = cycles.assembly();
                else {
                    if (cycles.openingBlocked() && amounts != null) {
                        // Only this shared domain is exhausted. No physical word
                        // can satisfy the other projection in this box either.
                        demand.finish();
                        demandSpace = 0;
                        amounts.close();
                        amounts = null;
                    }
                    cycles.close(); cycles = null;
                }
            }
            lane.finish();
        }
        if (result != null) {
            // The caller still has to acquire the checked word. Release
            // unsuccessful siblings before it asks for that reservation.
            queue.finish();
            if (lane != demand && amounts != null) { amounts.close(); amounts = null; }
            if (lane != cycle && cycles != null) { cycles.close(); cycles = null; }
            if (lane != tree && counts != null) { counts.close(); counts = null; }
            open = null;
        }
        return result != null || amounts == null && cycles == null && tree == null;
    }

    private void waitForDemand(long bytes) {
        demandSpace = bytes;
        demand.ready(false);
    }

    private void waitForCycle(long bytes) {
        cycleSpace = bytes;
        cycle.ready(false);
    }

    boolean reordering() { return amounts != null && amounts.reordering() && cycles == null; }

    GraphPlan<K> result() { return result; }
    AllocationSearch.Candidate<K> assembly() { return assembly; }

    @Override public void close() {
        queue.finish();
        if (compile != null) compile.close();
        compile = null;
        if (amounts != null) { amounts.close(); amounts = null; }
        if (cycles != null) { cycles.close(); cycles = null; }
        open = null;
        if (counts != null) { counts.close(); counts = null; }
        if (rows != null) { rows.close(); rows = null; }
    }
}
