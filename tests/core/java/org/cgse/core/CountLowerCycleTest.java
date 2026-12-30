// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

public final class CountLowerCycleTest {
    private static final BigInteger ONE = BigInteger.ONE;
    private static int checks;

    public static void main(String[] args) {
        endpoints();
        signedIntervals();
        var rnd = new Random(427517);
        for (int i = 0; i < 500; i++) {
            int size = rnd.nextInt(2, 19);
            int bits = new int[]{11, 39, 62, 66, 99, 301, 472}[rnd.nextInt(7)];
            var a = ONE.shiftLeft(bits);
            var demand = a.shiftLeft(2).add(BigInteger.valueOf(rnd.nextInt(20)));
            int offset = i % 2 == 0 ? -1 : rnd.nextInt(2);
            ring(size, a, demand, offset, rnd);
        }
        System.out.println("CountLowerCycleTest PASS checks=" + checks);
    }

    private static void signedIntervals() {
        // Both ends and the slack fit in a long, their difference need not.
        var max = BigInteger.valueOf(Long.MAX_VALUE);
        for (var lo : List.of(BigInteger.valueOf(Long.MIN_VALUE), ONE.negate())) {
            for (var slack : List.of(ONE, max)) {
                check(lo.add(slack).equals(CountBounds.tightenedEnd(slack, ONE, lo, max)),
                        "Wide signed range lost its upper tightening");
                check(max.subtract(slack).equals(CountBounds.tightenedEnd(slack, ONE.negate(), lo, max)),
                        "Wide signed range lost its lower tightening");
            }
        }
    }

    private static void endpoints() {
        // Independent signed floor/ceil using the actual row residual, with
        // a finite minimizing corner and optionally no upper bound.
        var random = new Random(70739);
        for (int i = 0; i < 10000; i++) {
            int bits = new int[]{8, 62, 63, 64, 97, 186}[i % 6];
            BigInteger lo = new BigInteger(bits, random);
            BigInteger hi = lo.add(new BigInteger(bits, random));
            BigInteger a = new BigInteger(random.nextInt(bits), random).add(ONE);
            if ((i & 1) != 0) a = a.negate();
            if (i % 47 == 1) a = BigInteger.valueOf(Long.MIN_VALUE);
            if (i % 37 == 0) a = ONE;
            if (i % 13 == 0 && a.signum() > 0) hi = null;
            BigInteger slack = (i % 73 == 0) ? BigInteger.valueOf(Long.MAX_VALUE) :
                    new BigInteger(random.nextInt(2 * bits), random);
            BigInteger corner = a.signum() > 0 ? lo : hi;
            BigInteger rhs = a.multiply(corner).add(slack);
            var qr = rhs.divideAndRemainder(a);
            BigInteger expected = qr[0];
            if (a.signum() > 0) {
                if (hi != null && expected.compareTo(hi) >= 0) expected = null;
            } else {
                if (qr[1].signum() < 0) expected = expected.add(ONE);
                if (expected.compareTo(lo) <= 0) expected = null;
            }
            check(Objects.equals(expected, CountBounds.tightenedEnd(slack, a, lo, hi)), "Wrong moving endpoint");
        }
    }

    private static void ring(int size, BigInteger a, BigInteger demand, int offset, Random rnd) {
        // x0 <= x1 <= ... <= xLast and a*x0 >= (a+offset)*xLast + demand.
        // The least feasible point for offset -1 is identically demand. No
        // nonnegative point can satisfy this system for a nonnegative offset.
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        for (int i = 1; i < size; i++)
            rows.add(new ExactLinearProgram.Constraint(Map.of(i - 1, ONE, i, ONE.negate()), BigInteger.ZERO));
        rows.add(new ExactLinearProgram.Constraint(Map.of(0, a.negate(), size - 1, a.add(BigInteger.valueOf(offset))),
                demand.negate()));
        Collections.shuffle(rows, rnd);
        var b = new PlanningBudget(0, 20_000, 64L << 10, () -> false, System::nanoTime);
        try (var p = new CountDemandProjection(size, rows, b)) {
            while (!p.step()) {}
            if (offset < 0) {
                check(p.result() != null, "Missed integer fixed point");
                for (var v : p.result()) check(v.equals(demand), "Wrong least point");
            } else {
                check(p.result() == null, "Inconsistent feedback accepted");
                // An absent proposal can also mean the projection merely stopped.
                check(b.diagnostics().contains("contradiction"), "Stopped without a checked cycle");
            }
        }
        check(b.reservedBytes() == 0 && b.nodes() < 20_000, "Leaked or exhausted propagation");
        if (offset >= 0) {
            // Deleting any link opens the ring. A conflict in the original
            // coordinates must therefore name every assumption, in shuffled order.
            var proof = new PlanningBudget(0, 20_000, 64L << 10, () -> false, System::nanoTime);
            try (var bounds = new CountBounds(size, rows, proof, 0)) {
                while (!bounds.step()) {}
                var reasons = bounds.conflictingAssumptions();
                check(bounds.blocked() && reasons != null && reasons.nextClearBit(0) == size && reasons.length() == size,
                        "A feedback conflict dropped a necessary premise");
            }
            check(proof.reservedBytes() == 0, "Leaked feedback conflict");
        }
    }

    private static void check(boolean condition, String reason) {
        checks++;
        if (!condition) throw new AssertionError(reason);
    }
}
