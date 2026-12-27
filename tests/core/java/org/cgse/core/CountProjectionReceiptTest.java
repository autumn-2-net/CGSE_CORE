// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Two resource budgets. The sixth nearest production point rounds to one requested plate. */
public final class CountProjectionReceiptTest {
    public static void main(String[] args) {
        for (String mode : args.length == 0 ? "control final controlwide wide".split(" ") : args) sample(mode);
        System.out.println("CountProjectionReceiptTest PASS");
    }

    private static void sample(String mode) {
        int press = mode.contains("control") ? 1 : 2;
        var low = new BigInteger[5];
        var high = new BigInteger[5];
        var start = new ExactRational[5];
        Arrays.fill(low, BigInteger.ZERO);
        Arrays.fill(high, BigInteger.ONE);
        Arrays.fill(start, ExactRational.ZERO);
        low[press] = BigInteger.ONE;
        high[press] = BigInteger.TWO;
        start[press] = new ExactRational(BigInteger.valueOf(5), BigInteger.valueOf(3));
        var ore = Map.of(press, BigInteger.valueOf(3), 0, BigInteger.ONE, 3, BigInteger.ONE);
        var flux = Map.of(3 - press, BigInteger.TWO, 4, BigInteger.TWO, 0, BigInteger.ONE, 3, BigInteger.ONE);
        var rows = List.of(new ExactLinearProgram.Constraint(ore, BigInteger.valueOf(5)),
                new ExactLinearProgram.Constraint(flux, BigInteger.ONE));
        var b = new PlanningBudget(0, 20_000_000, 1_000_000, 0, 64L << 20, () -> false, System::nanoTime, true);
        long allowance = mode.contains("wide") ? 1_000_000 : 32_768;
        try (var pump = new CountFeasibilityPump(rows, low, high, start, b, allowance)) {
            while (!pump.step()) {}
            System.out.println("press=" + press + " spent=" + b.searchWork() + " " + b.diagnostics());
            // Round 5 perturbs column 1 to one and column 2 from two to one.
            // This overspends flux. Projecting fixes press=1, column 1=1/2.
            // All other columns are 0, so rounding ties downwards gives low.
            if (!Arrays.equals(pump.counts(), low))
                throw new AssertionError("last funded projection never tested");
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("leak " + b.reservedBytes());
        }
    }
}
