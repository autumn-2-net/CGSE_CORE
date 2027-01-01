// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.List;

/** One owned search. Completion without a vector conveys no negative information by itself. */
interface CountCursor extends AutoCloseable {
    boolean step();
    BigInteger[] counts();
    default long progress() { return 0; }
    /** Most specific producing service for a composite cursor, when known. */
    default String candidateOrigin() { return null; }
    @Override void close();

    /** The first producing ticket owns the vector. Equivalent copies keep
     * its probe even after that turn closes or another worker takes over. */
    static void produced(BigInteger[] point, PlanningBudget budget, AnytimeQueue.Ticket service) {
        if (point != null) budget.produced(point, service);
    }

    static BigInteger[] copy(BigInteger[] point, PlanningBudget budget) {
        if (point == null) return null;
        var clone = point.clone();
        budget.inherit(clone, point);
        return clone;
    }

    @FunctionalInterface
    interface Factory {
        CountCursor open(List<ExactLinearProgram.Constraint> rows, BigInteger[] lower,
                         BigInteger[] upper, PlanningBudget budget);
    }

    /** A contradiction for the supplied domain only. Its owner controls lifting. */
    interface Proving extends CountCursor {
        boolean infeasible();
    }

    interface Learning extends Proving {
        List<CountConflict> learnedConflicts();
    }

    /**
     * Attach the inverse map when a cursor is registered. A reduced LP can
     * already return original coordinates. Draining learned facts can yield
     * after the solve is done: keep the terminal output until its consumer
     * acknowledges it and never execute the finished cursor again.
     */
    final class Binding implements AutoCloseable {
        private CountCursor cursor;
        private Factory factory;
        private final CountReduction inverse;
        private boolean finished, closed, contradiction;
        private BigInteger[] point;

        private Binding(CountCursor cursor, CountReduction inverse) {
            this.cursor = java.util.Objects.requireNonNull(cursor);
            this.inverse = inverse;
        }

        static Binding original(CountCursor cursor) { return new Binding(cursor, null); }
        static Binding reduced(CountCursor cursor, CountReduction inverse) {
            return new Binding(cursor, java.util.Objects.requireNonNull(inverse));
        }

        private Binding(CountReduction inverse, Factory factory) {
            this.inverse = java.util.Objects.requireNonNull(inverse);
            this.factory = java.util.Objects.requireNonNull(factory);
        }

        /** Domain copies and solver arenas belong to the first paid visit. */
        static Binding deferred(CountReduction inverse, Factory factory) { return new Binding(inverse, factory); }

        CountCursor cursor() { return cursor; }
        boolean original() { return inverse == null; }
        BigInteger[] counts() { return point; }
        boolean infeasible() { return contradiction; }

        TaskState advance(PlanningBudget budget) {
            if (closed) throw new IllegalStateException("Retired count cursor");
            if (finished) return TaskState.FINISHED;
            if (factory != null) {
                cursor = factory.open(inverse.rows(), inverse.lower(), inverse.upper(), budget);
                factory = null;
                if (budget.yieldRequested()) return TaskState.YIELDED;
            }
            if (!cursor.step()) return budget.yieldRequested() ? TaskState.YIELDED : TaskState.RUNNABLE;
            var vector = cursor.counts();
            if (vector != null) {
                produced(vector, budget, null);
                point = original() ? vector : inverse.expand(vector);
            } else if (cursor instanceof Proving proof && proof.infeasible()) {
                // Local evidence. The owner alone may export this conclusion.
                contradiction = true;
                budget.algorithmEvent(AlgorithmEvent.PROOF);
            }
            finished = true;
            return TaskState.FINISHED;
        }

        private long progress;

        // Only the owner of the original branch knows that a local proof
        // closes it. A projected repair (including its own components) may
        // break service ties on new information, never reprice its ancestors.
        void report(AnytimeQueue.Turn turn, boolean coversBranch) {
            if (inverse == null || !(cursor instanceof CountDomainSearch domain)) return;
            long current = domain.progress();
            if (coversBranch && current > 0) turn.focus(inverse.variables());
            else if (current > progress) turn.progress();
            progress = current;
        }

        Learning reducedConflicts() {
            return inverse != null && cursor instanceof Learning source ? source : null;
        }

        @Override public void close() {
            if (!closed) {
                closed = true;
                factory = null;
                if (cursor != null) cursor.close();
            }
        }
    }
}
