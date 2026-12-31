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
    @Override void close();

    /** A contradiction for the supplied domain only. Its owner controls lifting. */
    interface Proving extends CountCursor {
        boolean infeasible();
    }

    interface Learning extends Proving {
        List<CountConflict> learnedConflicts();
    }

    /** Bind the returned vector's coordinates at registration. In particular
     * the LP may consume reduced rows but already returns an original point. */
    record Binding(CountCursor cursor, CountReduction inverse) implements AutoCloseable {
        static Binding original(CountCursor cursor) { return new Binding(cursor, null); }
        static Binding reduced(CountCursor cursor, CountReduction inverse) {
            return new Binding(cursor, java.util.Objects.requireNonNull(inverse));
        }

        BigInteger[] counts() {
            var vector = cursor.counts();
            return inverse == null ? vector : inverse.expand(vector);
        }

        boolean infeasible() { return cursor instanceof Proving proof && proof.infeasible(); }

        Learning reducedConflicts() {
            return inverse != null && cursor instanceof Learning source ? source : null;
        }

        @Override public void close() { cursor.close(); }
    }
}
