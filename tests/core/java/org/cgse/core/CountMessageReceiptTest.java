// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** One requested part, three interchangeable batch sizes; stock also caps the sum at the order. */
public final class CountMessageReceiptTest {
    private record Meter(long global, long local) {}
    public static void main(String[] args) {
        for (String mode : args.length == 0 ? "control global local partial oldcontrol oldglobal oldlocal oldpartial".split(" ") : args) sample(mode);
        System.out.println("CountMessageReceiptTest PASS");
    }

    private static void sample(String mode) {
        boolean next = !mode.contains("old");
        Meter full = run(1_000_000, 1_000_000, next, false);
        if (mode.contains("control")) return;
        if (mode.contains("global")) run(full.global, 1_000_000, next, false);
        else if (mode.contains("partial")) run(1_000_000, full.local - 7, next, true);
        else run(1_000_000, full.local, next, false);
    }

    private static Meter run(long limit, long allowance, boolean next, boolean partial) {
        var b = new PlanningBudget(0, limit, 1_000_000, 0, 64L << 20, () -> false, System::nanoTime, next);
        BigInteger[] low = {BigInteger.ZERO, BigInteger.ZERO, BigInteger.ZERO};
        BigInteger[] high = {BigInteger.valueOf(3), BigInteger.ONE, BigInteger.ONE};
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        for (int sign : new int[]{1, -1})
            rows.add(new ExactLinearProgram.Constraint(Map.of(0, BigInteger.valueOf(sign), 1, BigInteger.valueOf(2 * sign),
                    2, BigInteger.valueOf(3 * sign)), BigInteger.valueOf(3 * sign)));
        try (var arm = CountMessageSearch.create(rows, low, high, b, 1_000_000)) {
            if (arm == null || !arm.paused()) throw new AssertionError("missing batch arm");
            long start = arm.work();
            arm.resume(allowance);
            while (!arm.step()) {}
            System.out.println("limit=" + limit + " allowance=" + allowance + " global=" + b.searchWork() +
                    " local=" + (arm.work() - start) + " paused=" + arm.paused() + " lots=" + Arrays.toString(arm.counts()));
            if (partial) {
                // One row: three terms at two units each, then one comparison.
                if (!arm.paused() || arm.counts() != null) throw new AssertionError("unverified lot counts");
                arm.resume(7);
                while (!arm.step()) {}
            }
            var v = arm.counts();
            if (arm.paused() || v == null || v.length != 3) throw new AssertionError("paid lot counts withheld");
            int total = 0;
            for (int i = 0; i < v.length; i++) {
                if (v[i].signum() < 0 || v[i].compareTo(high[i]) > 0) throw new AssertionError("outside inventory");
                total += (i + 1) * v[i].intValueExact();
            }
            if (total != 3) throw new AssertionError("unbalanced order");
            return new Meter(b.searchWork(), arm.work() - start);
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("leak " + b.reservedBytes());
        }
    }
}
