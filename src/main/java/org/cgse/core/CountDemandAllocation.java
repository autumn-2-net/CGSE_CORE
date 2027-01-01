// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Request-local capacity propagation and reversible source allocation.
 * Only proposes counts: neither failed choices nor a cutoff prove infeasibility. */
final class CountDemandAllocation implements AlgorithmRequests.Task<BigInteger[]> {
    static final String ID = "count_demand_allocation";
    private record Edge(int row, BigInteger coefficient) {}
    private record Change(int variable, boolean minimum, BigInteger old, int previousDepth) {}
    private record Choice(int mark, int variable, BigInteger value) {}

    private static final long CHANGE_BYTES = 256;
    private final List<ExactLinearProgram.Constraint> rows;
    private final List<int[]> producers;
    private final PlanningBudget budget;
    private final List<List<Edge>> columns = new ArrayList<>();
    private final ArrayDeque<Integer> queue = new ArrayDeque<>();
    private final BitSet queued = new BitSet(), consumed = new BitSet();
    private final ArrayList<Change> trail = new ArrayList<>();
    private final ArrayDeque<Choice> choices = new ArrayDeque<>();
    private BigInteger[] low, high, deficits, result;
    private int[] lowDepth, highDepth;
    private long memory, trailMemory;
    private CountLowerCycle feedback;
    private long sequence;
    private BigInteger[] priorDebts;
    private int checkpointDepth = -1;
    private boolean done;
    private final int variables;
    private long entries;
    private int measured, indexed, scan, producer, available, selected, width, saved;
    private int pass;
    private boolean choosing, progress;
    private Choice undoing;
    private Iterator<Map.Entry<Integer, BigInteger>> terms;

    CountDemandAllocation(int variables, List<ExactLinearProgram.Constraint> rows, List<int[]> producers,
                          PlanningBudget budget) {
        this.rows = rows; this.producers = producers; this.budget = budget;
        this.variables = variables;
        done = variables > (Integer.MAX_VALUE - 8) / 2 || !budget.algorithmEnabled(ID);
    }

    private boolean prepare() {
        while (measured < rows.size()) {
            budget.charge(1);
            entries += rows.get(measured++).terms().size();
            if (budget.yieldRequested()) return false;
        }
        if (low == null) {
            long fixed = 4096L + 648L * variables + 512L * rows.size() + CountLowerCycle.bytes(variables);
            if (entries > (Long.MAX_VALUE - fixed) / 64L || !budget.tryReserve(fixed + 64L * entries))
                return done = true;
            memory = fixed + 64L * entries;
            low = new BigInteger[variables]; high = new BigInteger[variables];
            lowDepth = new int[variables]; highDepth = new int[variables];
            Arrays.fill(low, BigInteger.ZERO);
            feedback = new CountLowerCycle(rows, low, high, budget, () -> budget.charge(1), null);
            deficits = new BigInteger[rows.size()];
        }
        while (columns.size() < variables) {
            budget.wordOperations(0, 1);
            columns.add(new ArrayList<>());
            if (budget.yieldRequested()) return false;
        }
        while (indexed < rows.size()) {
            if (terms == null) {
                budget.charge(1);
                deficits[indexed] = rows.get(indexed).upper().negate();
                terms = rows.get(indexed).terms().entrySet().iterator();
            }
            while (terms.hasNext()) {
                budget.charge(1);
                var term = terms.next();
                if (term.getValue().signum() > 0) consumed.set(indexed);
                columns.get(term.getKey()).add(new Edge(indexed, term.getValue()));
                if (budget.yieldRequested()) return false;
            }
            indexed++;
            terms = null;
            if (budget.yieldRequested()) return false;
        }
        // Install raw capacities first, then the other rows in source order.
        while (pass < 2) {
            while (scan < rows.size()) {
                budget.charge(1);
                if (pass != 0 || producers.get(scan).length == 0) enqueue(scan);
                scan++;
                if (budget.yieldRequested()) return false;
            }
            scan = 0;
            pass++;
        }
        return false;
    }

    @Override public boolean step() {
        if (done) return true;
        if (undoing != null) { backtrack(); return done; }
        if (pass < 2) return prepare();
        if (choosing) return choose();
        // One sparse row per slice also bounds cancellation latency on long
        // upstream chains. The owner accounts all work against its scout cap.
        if (!queue.isEmpty()) {
            budget.charge(1);
            int r = queue.removeFirst(); queued.clear(r);
            if (!propagate(r) && !done) backtrack();
            return done;
        }
        choosing = true;
        selected = -1;
        width = Integer.MAX_VALUE;
        progress = checkpointDepth < 0;
        producer = -1;
        saved = scan = 0;
        return choose();
    }

    private boolean choose() {
        while (scan < deficits.length) {
            if (producer < 0) {
                budget.charge(1);
                if (!progress && (consumed.get(scan) || priorDebts[scan].signum() > 0) &&
                        deficits[scan].compareTo(priorDebts[scan]) < 0) progress = true;
                if (deficits[scan].signum() <= 0) scan++;
                else producer = available = 0;
            } else {
                int[] options = producers.get(scan);
                while (producer < options.length) {
                    budget.charge(1);
                    int variable = options[producer++];
                    if (high[variable] == null || high[variable].compareTo(low[variable]) > 0) available++;
                    if (budget.yieldRequested()) return false;
                }
                if (available == 0) { backtrack(); return done; }
                if (available < width) { selected = scan; width = available; }
                producer = -1;
                scan++;
            }
            if (budget.yieldRequested()) return false;
        }
        if (selected < 0) { result = low.clone(); return done = true; }
        // Along this branch lower bounds have only increased. If none of
        // the original inequalities improved, the whole increment has
        // nonnegative net cost. Extra production in an already satisfied
        // row without consumers cannot help. Any completion minus that
        // increment is count-feasible at the ancestor. Only this proposal
        // moves to a sibling, never the physical search.
        if (!progress) { backtrack(); return done; }
        int depth = choices.size();
        if (checkpointDepth < 0 || (depth & (depth + 1)) == 0) {
            if (priorDebts == null) {
                long bytes = 128L + 320L * deficits.length;
                if (!budget.tryReserveSpare(bytes)) return done = true;
                memory += bytes;
                priorDebts = new BigInteger[deficits.length];
            }
            while (saved < deficits.length) {
                budget.charge(1);
                priorDebts[saved] = deficits[saved];
                saved++;
                if (budget.yieldRequested()) return false;
            }
            checkpointDepth = depth;
        }
        choosing = false;
        return branch(selected);
    }

    private boolean propagate(int id) {
        var row = rows.get(id);
        BigInteger minimum = BigInteger.ZERO;
        int unknown = -1;
        feedback.beginRow();
        sequence++;
        for (var term : row.terms().entrySet()) {
            budget.charge(1);
            int v = term.getKey();
            var a = term.getValue();
            if (a.signum() == 0) continue;
            var bound = a.signum() > 0 ? low[v] : high[v];
            if (bound == null) {
                if (unknown >= 0) return true;
                unknown = v;
            } else {
                feedback.observe(v, a.signum() < 0);
                minimum = CountBounds.addProduct(minimum, a, bound);
            }
        }
        BigInteger slack = row.upper().subtract(minimum);
        if (unknown >= 0)
            return slack.signum() >= 0 ||
                    tighten(unknown, true, CountBounds.lowerQuotient(slack, row.terms().get(unknown)), id);
        if (slack.signum() < 0) return false;
        for (var term : row.terms().entrySet()) {
            budget.charge(1);
            int v = term.getKey();
            var a = term.getValue();
            var next = CountBounds.tightenedEnd(slack, a, low[v], high[v]);
            if (next != null && !tighten(v, a.signum() < 0, next, id)) return false;
        }
        return true;
    }

    private boolean branch(int row) {
        int best = -1, coverage = -1;
        BigInteger runs = null;
        for (int variable : producers.get(row)) {
            budget.charge(1);
            BigInteger available = high[variable] == null ? null : high[variable].subtract(low[variable]);
            if (available != null && available.signum() <= 0) continue;
            BigInteger gain = rows.get(row).terms().get(variable).negate();
            BigInteger next = CheckedAmounts.ceilDiv(deficits[row], gain);
            if (available != null) next = next.min(available);
            int covers = 0;
            for (var edge : columns.get(variable)) {
                budget.charge(1);
                if (edge.coefficient.signum() < 0 && deficits[edge.row].signum() > 0 &&
                        edge.coefficient.negate().multiply(next).compareTo(deficits[edge.row]) >= 0) covers++;
            }
            // Joint outputs get credit against all live debts, including ones
            // opened by a different path. Stable source order breaks ties.
            if (covers > coverage) { best = variable; runs = next; coverage = covers; }
        }
        if (best < 0) { backtrack(); return done; }
        if (!budget.tryReserve(CHANGE_BYTES)) return done = true;
        trailMemory += CHANGE_BYTES;
        BigInteger next = low[best].add(runs);
        choices.push(new Choice(trail.size(), best, next));
        if (!tighten(best, true, next, -1) && !done) backtrack();
        return done;
    }

    private boolean tighten(int variable, boolean minimum, BigInteger value, int row) {
        BigInteger old = minimum ? low[variable] : high[variable];
        if (old != null && (minimum ? value.compareTo(old) <= 0 : value.compareTo(old) >= 0)) return true;
        if (!choices.isEmpty()) {
            int[] depth = minimum ? lowDepth : highDepth;
            // Undo needs the value at this decision's entry, not every
            // intermediate bound reached while propagating around feedback.
            // Restoring the previous depth also permits a sibling decision
            // at the same depth to record its own first change.
            if (depth[variable] != choices.size()) {
                if (!budget.tryReserve(CHANGE_BYTES)) { done = true; return false; }
                trailMemory += CHANGE_BYTES;
                trail.add(new Change(variable, minimum, old, depth[variable]));
                depth[variable] = choices.size();
            }
        }
        // CountLowerCycle reconstructs the signed inequality from the
        // current box. A jump and the row's own tightening form one trail
        // change. Even a rejected branch must undo their combined debit.
        (minimum ? low : high)[variable] = value;
        if (row < 0) {
            feedback.beginRow();
            sequence++;
        }
        boolean conflict = feedback.update(variable, !minimum, row, sequence);
        if (minimum) updateDebts(variable, old);
        if (conflict) return false;
        if ((minimum ? low : high)[variable].bitLength() > 1024) { done = true; return false; }
        for (var edge : columns.get(variable)) {
            budget.charge(1);
            // Only lower bounds of consumers and upper bounds of producers
            // participate in a row minimum.
            if (minimum == (edge.coefficient.signum() > 0)) enqueue(edge.row);
        }
        return !done && (high[variable] == null || low[variable].compareTo(high[variable]) <= 0);
    }

    private void updateDebts(int variable, BigInteger previous) {
        BigInteger difference = low[variable].subtract(previous);
        for (var edge : columns.get(variable)) {
            budget.charge(1 + (difference.bitLength() + edge.coefficient.bitLength()) / 64);
            deficits[edge.row] = deficits[edge.row].add(edge.coefficient.multiply(difference));
            if (deficits[edge.row].bitLength() > 2048) done = true;
        }
    }

    private void backtrack() {
        if (undoing == null) {
            choosing = false;
            if (choices.isEmpty()) { done = true; return; }
            undoing = choices.pop();
            if (choices.size() <= checkpointDepth) checkpointDepth = -1;
            trailMemory -= CHANGE_BYTES; budget.release(CHANGE_BYTES);
        }
        var choice = undoing;
        for (int i = trail.size() - 1; i >= choice.mark; i--) {
            budget.charge(1); var change = trail.remove(i);
            (change.minimum ? lowDepth : highDepth)[change.variable] = change.previousDepth;
            if (change.minimum) {
                var previous = low[change.variable];
                low[change.variable] = change.old;
                updateDebts(change.variable, previous);
            } else high[change.variable] = change.old;
            trailMemory -= CHANGE_BYTES; budget.release(CHANGE_BYTES);
            if (budget.yieldRequested()) return;
        }
        undoing = null;
        feedback.restore(sequence);
        queue.clear(); queued.clear();
        // Reverse the allocation, not the whole recipe. This preserves mixed
        // solutions using fewer runs of this source plus another finite feed.
        if (!tighten(choice.variable, false, choice.value.subtract(BigInteger.ONE), -1)) { done = true; return; }
        pass = scan = 0;
    }

    /** A rejected physical word may try another allocation, never become UNSAT. */
    boolean reject() {
        if (result == null) return false;
        result = null; done = false; backtrack();
        return !done;
    }

    private void enqueue(int row) {
        if (!queued.get(row)) { queued.set(row); queue.addLast(row); }
    }

    @Override public BigInteger[] result() { return result; }

    @Override public void close() {
        budget.release(memory + trailMemory); memory = 0; trailMemory = 0;
        done = true;
        trail.clear(); choices.clear();
    }
}
