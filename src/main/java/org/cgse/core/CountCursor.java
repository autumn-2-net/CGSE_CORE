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
        private final CountCursor cursor;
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

        CountCursor cursor() { return cursor; }
        boolean original() { return inverse == null; }
        BigInteger[] counts() { return point; }
        boolean infeasible() { return contradiction; }

        TaskState advance(PlanningBudget budget) {
            if (closed) throw new IllegalStateException("Retired count cursor");
            if (finished) return TaskState.FINISHED;
            if (!cursor.step()) return budget.yieldRequested() ? TaskState.YIELDED : TaskState.RUNNABLE;
            var vector = cursor.counts();
            if (vector != null) {
                point = original() ? vector : inverse.expand(vector);
                if (budget.tracingAlgorithms()) budget.attribute(point, cursor.candidateOrigin());
                budget.algorithmEvent(AlgorithmEvent.CANDIDATE);
            } else if (cursor instanceof Proving proof && proof.infeasible()) {
                // Local evidence. The owner alone may export this conclusion.
                contradiction = true;
                budget.algorithmEvent(AlgorithmEvent.PROOF);
            }
            finished = true;
            return TaskState.FINISHED;
        }

        Learning reducedConflicts() {
            return inverse != null && cursor instanceof Learning source ? source : null;
        }

        @Override public void close() {
            if (!closed) {
                closed = true;
                cursor.close();
            }
        }
    }
}
