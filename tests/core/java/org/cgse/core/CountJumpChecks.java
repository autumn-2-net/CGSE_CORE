// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.Arrays;
import java.util.Objects;

/** Independently reconstruct each price vector from the pre-move point.
 * One call can penalize a row and perturb the point in the same visit. */
final class CountJumpChecks {
    private final CountJumpActivity point;
    final double[] weights;

    CountJumpChecks(CountJumpActivity point) {
        this.point = point;
        weights = new double[point.rows.size()];
        Arrays.fill(weights, 1.0);
    }

    /** The reached point, observed progress and pending moves must agree even
     * if the two walks have different turn sizes or optional cache space. */
    static void sameState(CountJumpActivity left, CountJumpActivity right) {
        if (!Arrays.equals(left.values, right.values) || !left.violated.equals(right.violated) ||
                left.violation != right.violation || left.pendingScores() != right.pendingScores() ||
                left.moves != right.moves || left.last != right.last || left.bumps != right.bumps ||
                left.indexing() != right.indexing() || left.work != right.work)
            throw new AssertionError("Divergent jump trajectory");
        for (int i = 0; i < left.values.length; i++) {
            if (!Objects.equals(left.target(i), right.target(i)) ||
                    left.target(i) != null && left.gain(i) != right.gain(i))
                throw new AssertionError("Different move for coordinate " + i);
        }
    }

    boolean step(CountJump search) {
        int previous = point.bumps;
        var old = point.values.clone();
        boolean done = search.step();
        if (point.bumps != previous) {
            if (point.bumps != previous + 1) throw new AssertionError("multiple penalty epochs per visit");
            for (int r = 0; r < weights.length; r++) {
                var row = point.rows.get(r);
                var delta = row.upper().negate();
                for (var item : row.terms().entrySet())
                    delta = delta.add(item.getValue().multiply(old[item.getKey()]));
                if (delta.signum() > 0) weights[r]++;
            }
        }
        return done;
    }
}
