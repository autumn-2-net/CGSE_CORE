// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** One bounded finite-domain relaxation supplies a preferred branch direction, never an integer fact. */
final class CountLpHint {

    /** The point remains owned until copied by a caller or this result is closed. */
    static final class Result implements AutoCloseable {

        final double[] point;
        private final PlanningBudget budget;
        private long memory;

        Result(double[] point, PlanningBudget budget, long memory) {
            this.point = point;
            this.budget = budget;
            this.memory = memory;
        }

        @Override
        public void close() {
            budget.release(memory);
            memory = 0;
        }
    }

    /** A frozen branch direction. Later branch bounds may change while this
     * LP progresses. Its coordinates only guide ordering in the new box. */
    static final class Session implements AutoCloseable {
        private CountNumericRelaxation.Projection numerical;
        private PlanningBudget budget;
        private CountLpProjection projection;
        private CountLpProjection.Size size;
        private CountLpProjection.Build build;
        private List<ExactLinearProgram.Constraint> premises;
        private BigInteger[] offsets, ceiling;
        private CountNumericRelaxation.Result ready;
        private double[] point;
        private int lifted;
        private long memory;

        boolean pending() { return budget != null; }

        /** Keep exact projection and coordinate delivery separate from optional pivots. */
        boolean transferring() { return size != null || build != null || ready != null; }

        Result start(List<ExactLinearProgram.Constraint> rows, BigInteger[] low, BigInteger[] high,
                     PlanningBudget budget) {
            return start(rows, low, high, budget, false);
        }

        /** The owner keeps this exact immutable prefix alive while the hint runs.
         * Live branch bounds still need a private snapshot before yielding. */
        Result startFrozen(List<ExactLinearProgram.Constraint> rows, BigInteger[] low, BigInteger[] high,
                           PlanningBudget budget) {
            return start(rows, low, high, budget, true);
        }

        private Result start(List<ExactLinearProgram.Constraint> rows, BigInteger[] low, BigInteger[] high,
                             PlanningBudget budget, boolean frozen) {
            if (pending()) throw new IllegalStateException("Hint already started");
            budget.checkpoint();
            if (low.length < 2 || high.length != low.length) return null;
            long snapshot = 256L + 16L * low.length + (frozen ? 0L : 8L * rows.size());
            if (!budget.tryReserveAfterCache(snapshot)) return null;
            this.budget = budget;
            memory = snapshot;
            try {
                premises = frozen ? rows : new ArrayList<>(rows);
                offsets = low.clone();
                ceiling = high.clone();
                size = new CountLpProjection.Size(premises, low.length);
                return resume();
            } catch (RuntimeException | Error failure) {
                close();
                throw failure;
            }
        }

        Result resume() {
            if (!pending()) throw new IllegalStateException("No pending hint");
            try {
                budget.checkpoint();
                if (size != null) {
                    if (!size.step(budget, true)) return null;
                    long bytes = size.bytes();
                    if (bytes == Long.MAX_VALUE || !budget.tryReserveAfterCache(bytes - memory)) {
                        close();
                        return null;
                    }
                    memory = bytes;
                    build = new CountLpProjection.Build(premises, offsets, ceiling, true, null, budget);
                    size = null;
                    premises = null;
                    ceiling = null;
                    if (budget.yieldRequested()) return null;
                }
                if (build != null) {
                    if (!build.step(true)) return null;
                    projection = build.result();
                    build = null;
                    if (projection == null) { close(); return null; }
                    numerical = new CountNumericRelaxation.Projection(budget, false);
                    if (budget.yieldRequested()) return null;
                }
                if (ready == null) {
                    ready = numerical.solve(projection.reduced(), projection.cost(), projection.entries());
                    if (ready == null) {
                        if (!numerical.pending()) close();
                        return null;
                    }
                    if (ready.point() == null) { close(); return null; }
                    if (budget.yieldRequested()) return null;
                }
                if (point == null) point = new double[offsets.length];
                while (lifted < point.length) {
                    budget.charge(1);
                    int i = lifted++;
                    int id = projection.map()[i];
                    point[i] = offsets[i].doubleValue() + (id < 0 ? 0 : ready.point()[id]);
                    if (lifted < point.length && budget.yieldRequested()) return null;
                }
                // A later exact check may suspend. Only its direction array
                // survives the projection and tableau, even on a tiny grant.
                long retained = 64L + 8L * point.length;
                var result = new Result(point, budget, retained);
                memory -= retained;
                close();
                return result;
            } catch (RuntimeException | Error failure) {
                close();
                throw failure;
            }
        }

        @Override public void close() {
            if (numerical != null) numerical.close();
            numerical = null;
            size = null;
            build = null;
            premises = null;
            projection = null;
            offsets = null;
            ceiling = null;
            ready = null;
            point = null;
            lifted = 0;
            if (budget != null) budget.release(memory);
            memory = 0;
            budget = null;
        }
    }
}
