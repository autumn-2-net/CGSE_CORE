// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import org.cgse.core.ExactLinearProgram.Constraint;

import static java.math.BigInteger.*;

/** Check the actual restored coordinates of both finite projection clients. */
public final class CountLpProjectionTest {
    public static void main(String[] args) {
        for (boolean reversed : new boolean[]{false, true}) {
            shifted(reversed);
            wide(reversed);
        }
        unsupported();
    }

    private static void shifted(boolean reversed) {
        var offset = ONE.shiftLeft(40);
        var fixed = ONE.shiftLeft(50);
        var lo = new BigInteger[]{valueOf(-5), offset, fixed};
        var hi = new BigInteger[]{valueOf(-2), offset.add(TEN), fixed};
        var expected = new BigInteger[]{valueOf(-3), offset.add(ONE), fixed};
        var rows = new ArrayList<Constraint>();
        for (var sign : List.of(ONE, ONE.negate())) {
            rows.add(new Constraint(Map.of(0, sign, 2, sign.negate()), expected[0].subtract(fixed).multiply(sign)));
            rows.add(new Constraint(Map.of(1, sign, 2, sign.negate()), expected[1].subtract(fixed).multiply(sign)));
        }
        if (reversed) Collections.reverse(rows);
        var b = budget();
        try (var learner = new CountLpLearning.Session(true);
             var proposal = learner.solve(rows, lo, hi, b);
             var hint = new CountLpHint.Session();
             var direction = hint.start(rows, lo, hi, b)) {
            check(proposal != null && Arrays.equals(proposal.integerPoint, expected), "Exact offset was lost");
            check(direction != null && Arrays.equals(direction.point, proposal.point), "Different finite projections");
            for (int i = 0; i < expected.length; i++)
                check(direction.point[i] == expected[i].doubleValue(), "Wrong shifted coordinate");
        }
        check(b.reservedBytes() == 0, "Leaked finite projection");
    }

    // The intermediate product exceeds a double. Exact subtraction cancels it
    // before the numerical problem is assembled. x=y=offset is a witness.
    private static void wide(boolean reversed) {
        var offset = ONE.shiftLeft(90);
        var scale = ONE.shiftLeft(1000);
        if (reversed) scale = scale.negate();
        var rows = List.of(new Constraint(Map.of(0, scale, 1, scale.negate()), ZERO));
        var lo = new BigInteger[]{offset, offset};
        var hi = new BigInteger[]{offset.add(TEN), offset.add(TEN)};
        var b = budget();
        try (var learner = new CountLpLearning.Session(true);
             var proposal = learner.solve(rows, lo, hi, b);
             var hint = new CountLpHint.Session(); var point = hint.start(rows, lo, hi, b)) {
            check(proposal != null && Arrays.equals(proposal.integerPoint, lo), "Lost exact large witness");
            check(point != null && point.point[0] == point.point[1] && Double.isFinite(point.point[0]),
                    "Exact cancellation was refused");
        }
        check(b.reservedBytes() == 0, "Large projection leaked");
    }

    private static void unsupported() {
        var lo = new BigInteger[]{ZERO, ZERO};
        for (var upper : new BigInteger[]{null, ONE.shiftLeft(1024).subtract(ONE)}) {
            var hi = new BigInteger[]{ONE, upper};
            var rows = List.of(new Constraint(Map.of(0, ONE, 1, TWO), ONE));
            var b = budget();
            try (var learner = new CountLpLearning.Session(true);
                 var proposal = learner.solve(rows, lo, hi, b);
                 var hint = new CountLpHint.Session();
                 var point = hint.start(rows, lo, hi, b)) {
                check(proposal == null && point == null && !learner.pending() && !hint.pending(),
                        "An unrepresentable endpoint was clamped");
            }
            check(b.reservedBytes() == 0, "Unsupported projection leaked");
        }
    }

    private static PlanningBudget budget() {
        return new PlanningBudget(0, 1_000_000, 16L << 20, () -> false, () -> 0);
    }

    private static void check(boolean ok, String why) {
        if (!ok) throw new AssertionError(why);
    }
}
