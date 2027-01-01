// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

import org.cgse.core.ExactLinearProgram.Constraint;

/** Immutable input to one propagation. Keep global rows, branch assumptions and
 * later cuts separate so that adding a cut cannot change a live proof prefix. */
final class CountBranchRows extends AbstractList<Constraint> implements RandomAccess {
    private final List<Constraint> materials, identities, guards;
    final int globals;
    final long entries;

    CountBranchRows(Source source, Identities<?> fixed, List<Constraint> guards, long guardEntries) {
        if (!fixed.ready) throw new IllegalStateException("Incomplete count coordinates");
        materials = source.rows();
        identities = fixed.rows;
        this.guards = guards;
        globals = materials.size() + identities.size();
        entries = source.entries() + identities.size() + guardEntries;
    }

    @Override public int size() { return globals + guards.size(); }

    @Override public Constraint get(int index) {
        if (index >= globals) return guards.get(index - globals);
        if (index >= materials.size()) return identities.get(index - materials.size());
        return materials.get(index);
    }

    /** The owner lends its fixed premises for the life of the search. Each
     * relaxation owns just its cuts and can never modify a sibling's rows. */
    static final class Relaxation extends AbstractList<Constraint> implements RandomAccess {
        private final List<Constraint> initial;
        private final List<Constraint> cuts = new ArrayList<>();

        Relaxation(List<Constraint> initial) { this.initial = initial; }

        @Override public int size() { return initial.size() + cuts.size(); }

        @Override public Constraint get(int index) {
            return index < initial.size() ? initial.get(index) : cuts.get(index - initial.size());
        }

        @Override public boolean add(Constraint cut) {
            cuts.add(cut);
            modCount++;
            return true;
        }
    }

    record Source(List<Constraint> rows, long entries) {}

    /** Some supply views replace the RHS or project a row. Publish exactly
     * the rows present at branch admission, copying only on a later edit. */
    static final class Materials extends AbstractList<Constraint> implements RandomAccess {
        private List<Constraint> rows = new ArrayList<>();
        private long entries;
        private Source published;

        synchronized Source snapshot() {
            if (published == null) published = new Source(Collections.unmodifiableList(rows), entries);
            return published;
        }

        private void edit() {
            if (published == null) return;
            rows = new ArrayList<>(rows);
            published = null;
        }

        @Override public int size() { return rows.size(); }

        @Override public Constraint get(int index) { return rows.get(index); }

        @Override public synchronized void add(int index, Constraint row) {
            edit();
            rows.add(index, row);
            entries += row.terms().size();
            modCount++;
        }

        @Override public synchronized Constraint set(int index, Constraint row) {
            edit();
            var old = rows.set(index, row);
            entries += row.terms().size() - old.terms().size();
            return old;
        }

        @Override public synchronized Constraint remove(int index) {
            edit();
            var old = rows.remove(index);
            entries -= old.terms().size();
            modCount++;
            return old;
        }
    }

    /** A deterministic identity firing can be deleted from any witness.
     * Its zero bound depends only on this model's ordered recipe list. No
     * material projection, guard or learned row is part of this cursor. */
    static final class Identities<K> {
        private final List<Constraint> rows = new ArrayList<>();
        private final AtomicBoolean owned = new AtomicBoolean();
        private volatile boolean ready;
        private int column;
        private Iterator<Map.Entry<K, Long>> inputs;
        private Map<K, Long> outputs;
        private Map.Entry<K, Long> port;

        boolean prepare(List<GraphRecipe<K>> recipes, PlanningBudget budget, Runnable transfer) {
            if (ready) return true;
            budget.checkpoint();
            // A concurrent sibling yields to its owner. Never hold a monitor
            // while calling material keys, cancellation or budget observers.
            if (!owned.compareAndSet(false, true)) return false;
            try {
                while (column < recipes.size()) {
                    if (inspect(recipes, budget, transfer)) column++;
                    if (budget.yieldRequested() && column < recipes.size()) return false;
                }
                return ready = true;
            } finally {
                owned.set(false);
            }
        }

        private boolean inspect(List<GraphRecipe<K>> recipes, PlanningBudget budget, Runnable transfer) {
            int ports = 1;
            if (inputs == null) {
                // Keep the existing unit per column. It covers the header
                // and a bounded number of port scans. A wider comparison
                // pays for each remaining port as it resumes.
                budget.charge(1);
                var recipe = recipes.get(column);
                if (!recipe.isOrdinary() || recipe.inputs().size() != recipe.outputs().size()) return true;
                inputs = recipe.inputs().entrySet().iterator();
                outputs = recipe.outputs();
                ports = PlanningBudget.WORK_SCALE / PlanningBudget.Operation.SCAN.ticks - 1;
            } else budget.operation(PlanningBudget.Operation.SCAN, 0);
            boolean equal = true;
            while (port != null || inputs.hasNext()) {
                if (ports-- == 0) return false;
                if (port == null) port = inputs.next();
                equal = port.getValue().equals(outputs.get(port.getKey()));
                port = null;
                if (!equal) break;
            }
            inputs = null;
            outputs = null;
            if (equal) {
                rows.add(CountConflict.bound(column, BigInteger.ZERO, false));
                transfer.run();
            }
            return true;
        }
    }
}
