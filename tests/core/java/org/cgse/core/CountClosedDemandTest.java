// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.math.BigInteger.*;

/** Independent minimum counts and original-row replay for closed production blocks. */
public final class CountClosedDemandTest {
    private static int checks;

    public static void main(String[] args) {
        for (int seed = 0; seed < 6; seed++) {
            for (int size : new int[]{6, 39, 82}) coupled(seed, size);
            twoUnitMargins(seed);
        }
        parameter();
        cancellation();
        System.out.println("CountClosedDemandTest checks=" + checks);
    }

    private static ExactLinearProgram.Constraint row(BigInteger upper, Map<Integer, BigInteger> terms) {
        return new ExactLinearProgram.Constraint(terms, upper);
    }

    private static void coupled(int seed, int size) {
        var random = new Random(seed + 81007L * size);
        var x = new BigInteger[size];
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        for (int i = 0; i < size; i++) {
            x[i] = ONE.shiftLeft(60 + seed * 13).add(valueOf(random.nextInt(4096)));
        }
        // Every inequality is tight at x with positive demand. If a
        // feasible y has min(y_i/x_i) = r < 1, the net output in a row
        // attaining that minimum is at most r times the required amount.
        // Hence x is the unique componentwise least integer vector.
        for (int i = 0; i < size; i++) {
            int j = (i + 1) % size, k = (i + 2 + random.nextInt(size - 2)) % size;
            var a = valueOf(20 + random.nextInt(2000));
            var b = valueOf(20 + random.nextInt(2000));
            var total = x[j].multiply(a).add(x[k].multiply(b));
            var yield = total.divide(x[i]).add(ONE);
            var coefficients = new TreeMap<Integer, BigInteger>();
            coefficients.put(i, yield.negate());
            coefficients.put(j, a);
            coefficients.put(k, b);
            rows.add(row(total.subtract(x[i].multiply(yield)), coefficients));
        }
        Collections.shuffle(rows, random);
        verify(rows, x, 120_000);
    }

    private static void twoUnitMargins(int seed) {
        // (a+1)X >= aY+N and (a+1)Y >= aX+N-a.
        // If X <= Y, then X >= N. Otherwise X-Y >= 1 implies
        // Y >= N-a+a = N. Continuous rounding alone is short by ~a/2.
        var a = ONE.shiftLeft(29 + 24 * seed).add(valueOf(37));
        var n = a.multiply(a).add(valueOf(17));
        var rows = new ArrayList<>(List.of(
                row(n.negate(), Map.of(0, a.add(ONE).negate(), 1, a)),
                row(a.subtract(n), Map.of(1, a.add(ONE).negate(), 0, a))));
        if ((seed & 1) != 0) Collections.reverse(rows);
        verify(rows, new BigInteger[]{n, n}, 4_000);
        rows.add(row(n.subtract(ONE), Map.of(1, ONE)));
        var b = budget(8L << 20, new AtomicBoolean());
        try (var p = new CountDemandProjection(2, rows, b)) {
            while (!p.step()) {}
            require(p.result() == null, "Crossed the stock ceiling");
        }
        require(b.reservedBytes() == 0, "Rejected block retained memory");
    }

    private static void parameter() {
        // The outer freedom u+v >= 8 is fixed by v <= 0 and u <= 8.
        // The internal block must not pivot either boundary coordinate.
        int n = 47;
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        var expected = new BigInteger[n + 2];
        rows.add(row(valueOf(-8), Map.of(n, ONE.negate(), n + 1, ONE.negate())));
        rows.add(row(valueOf(8), Map.of(n, ONE)));
        rows.add(row(ZERO, Map.of(n + 1, ONE)));
        for (int i = 0; i < n; i++) {
            var terms = new TreeMap<Integer, BigInteger>();
            terms.put(i, valueOf(-3));
            terms.put((i + 1) % n, TWO);
            terms.put(n, ONE);
            rows.add(row(valueOf(-9), terms));
            expected[i] = valueOf(17);
        }
        expected[n] = valueOf(8);
        expected[n + 1] = ZERO;
        verify(rows, expected, 100_000);
    }

    private static PlanningBudget budget(long bytes, AtomicBoolean cancel) {
        return new PlanningBudget(0, 2_000_000, 2_000_000, 8192, bytes, cancel::get, System::nanoTime);
    }

    private static void verify(List<ExactLinearProgram.Constraint> rows, BigInteger[] expected,
                               int allowance) {
        var b = budget(16L << 20, new AtomicBoolean());
        try (var p = new CountDemandProjection(expected.length, rows, b)) {
            while (!p.step()) {}
            var x = p.result();
            require(Arrays.equals(x, expected), "Wrong fixed point at " + expected.length + ", work " + p.work());
            // A linear walk to n = a*a + 17 cannot finish inside 4000 units.
            require(b.searchWork() <= allowance, "Exceeded actual work bound " + b.searchWork());
            require(p.work() <= allowance, "Exceeded projection budget");
            for (var row : rows) {
                var rest = row.upper();
                for (var t : row.terms().entrySet()) rest = rest.subtract(t.getValue().multiply(x[t.getKey()]));
                require(rest.signum() >= 0, "Unsatisfied original constraint");
            }
        }
        require(b.reservedBytes() == 0, "Projection retained memory");
    }

    private static void cancellation() {
        int size = 71;
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        for (int i = 0; i < size; i++) {
            rows.add(row(valueOf(-13), Map.of(i, valueOf(-101), (i + 1) % size, valueOf(100))));
        }
        for (int when : new int[]{1, 50, 200, 280, 430}) {
            var cancel = new AtomicBoolean();
            var b = budget(8L << 20, cancel);
            try (var p = new CountDemandProjection(size, rows, b)) {
                for (int i = 0; i < when; i++) if (p.step()) break;
                if (p.result() == null) {
                    cancel.set(true);
                    try {
                        p.step();
                        throw new AssertionError("Swallowed cancellation");
                    } catch (CancellationException expected) {
                        checks++;
                    }
                }
            }
            require(b.reservedBytes() == 0, "Cancelled projection retained memory");
        }
    }

    private static void require(boolean condition, String reason) {
        if (!condition) throw new AssertionError(reason);
        checks++;
    }
}
