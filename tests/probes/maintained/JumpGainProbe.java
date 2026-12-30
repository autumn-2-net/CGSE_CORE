// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
// Maintained from JumpGainProbe-49f1b893f7dd. The untouched source is in probes/java.
package org.cgse.core;

import java.math.*;
import java.util.*;

import static org.cgse.core.HistoricalCountAssertions.row;

public final class JumpGainProbe {
    private static final BigInteger Z = BigInteger.ZERO, O = BigInteger.ONE;
    private static long assertions, cacheChecks, systems, witnesses, oracleSat, oracleUnsat, declined;

    private static BigInteger b(long n) {
        return BigInteger.valueOf(n);
    }

    private static void check(boolean ok, String message) {
        assertions++;
        if (!ok) throw new AssertionError(message);
    }

    /** Reconstruct the hinge of each proposed move directly from the original rows. */
    private static void checkGains(CountJumpActivity point, double[] weights) {
        var gains = new double[point.values.length];
        for (int r = 0; r < point.neighbors.size(); r++) {
            var row = point.rows.get(r);
            var residual = row.upper().negate();
            var scale = O;
            for (var e : row.terms().entrySet()) {
                residual = residual.add(e.getValue().multiply(point.values[e.getKey()]));
                scale = scale.max(e.getValue().abs());
            }
            check((residual.signum() > 0) == point.violated.get(r), "Wrong violation state");
            for (var edge : point.neighbors.get(r)) {
                int id = edge.variable;
                check(!point.lower[id].equals(point.upper[id]) && edge.coefficient.signum() != 0,
                        "Fixed or zero term retained");
                if (scale.bitLength() <= 52) {
                    check(edge.gain == null, "Unexpected retained narrow gain");
                    declined++;
                }
                var target = point.target(id);
                if (target == null) continue;
                var changed = residual.add(row.terms().get(id).multiply(target.subtract(point.values[id])));
                var exact = changed.max(Z).subtract(residual.max(Z));
                if (edge.gain != null) {
                    check(exact.equals(edge.gain), "Stale clean gain");
                    cacheChecks++;
                }
                double change = scale.bitLength() < 1024 ? exact.doubleValue() / scale.doubleValue()
                        : new BigDecimal(exact).divide(new BigDecimal(scale), MathContext.DECIMAL64).doubleValue();
                gains[id] += weights[r] * change;
            }
        }
        for (int i = 0; i < gains.length; i++) {
            if (point.target(i) == null) continue;
            check(Math.abs(gains[i] - point.gain(i)) <= 1e-7 * (1 + Math.abs(gains[i])), "Wrong priced move");
        }
    }

    private static void run(List<ExactLinearProgram.Constraint> rows, BigInteger[] lo, BigInteger[] hi,
                            boolean exact, long memory, int steps) {
        boolean sat = exact && HistoricalCountAssertions.possible(rows, lo, hi);
        if (exact) {
            if (sat) oracleSat++;
            else oracleUnsat++;
        }
        systems++;
        var budget = new PlanningBudget(0, 10_000_000, memory, () -> false, System::nanoTime);
        var point = new CountJumpActivity(rows, lo, hi, budget, null);
        var penalties = new CountJumpChecks(point);
        try (var jump = new CountJump(point)) {
            for (int k = 0; k < steps; k++) {
                boolean done = penalties.step(jump);
                checkGains(point, penalties.weights);
                if (!done) continue;
                if (jump.counts() != null) {
                    check(!exact || sat, "Oracle UNSAT witness");
                    HistoricalCountAssertions.verify(rows, lo, hi, jump.counts());
                    witnesses++;
                    break;
                }
                if (!jump.paused()) break;
                jump.resume();
            }
        }
        check(budget.reservedBytes() == 0, "Leak");
    }

    public static void main(String[] args) {
        Random random = new Random(0x634db891L);
        for (int t = 0; t < 600; t++) {
            int n = 2 + random.nextInt(5);
            BigInteger[] lo = new BigInteger[n], hi = new BigInteger[n];
            for (int i = 0; i < n; i++) {
                lo[i] = b(random.nextInt(7) - 3);
                hi[i] = lo[i].add(b(t % 3 == 0 ? random.nextInt(4) : random.nextInt(2)));
            }
            var rows = new ArrayList<ExactLinearProgram.Constraint>();
            for (int r = 0; r < 2 + random.nextInt(8); r++) {
                long[] a = new long[n];
                for (int i = 0; i < n; i++) a[i] = random.nextInt(9) - 4;
                rows.add(row(random.nextInt(21) - 10, a));
            }
            if (t % 10 == 0) {
                var m = new LinkedHashMap<Integer, BigInteger>();
                for (int i = 0; i < n; i++) m.put(i, Z);
                rows.add(new ExactLinearProgram.Constraint(m, b(3)));
            }
            run(rows, lo, hi, true, 64L << 20, 180);
        }
        var unsat = List.of(row(-1, -1, -1, 0), row(-1, 0, -1, -1), row(-1, -1, 0, -1), row(1, 1, 1, 1));
        BigInteger[] lo = {Z, Z, Z}, hi = {O, O, O};
        run(unsat, lo, hi, true, 64L << 20, 6000); // Pair restart, tentative first moves and rollback.
        // Narrow hinges are computed directly. Scale both sides of the same
        // binary system so its retained trajectory also exercises cached gains.
        long q = 1L << 60;
        var wide = List.of(row(-q, -q, -q, 0), row(-q, 0, -q, -q), row(-q, -q, 0, -q), row(q, q, q, q));
        run(wide, lo, hi, true, 64L << 20, 6000);
        for (int bytes = 5000; bytes < 12000; bytes += 17) run(unsat, lo, hi, true, bytes, 110);
        BigInteger huge = O.shiftLeft(2048), base = O.shiftLeft(160);
        run(List.of(new ExactLinearProgram.Constraint(Map.of(0, huge, 1, huge.negate()), huge.negate())),
                new BigInteger[] {base, base}, new BigInteger[] {base.add(O), base.add(O)}, true, 64L << 20, 300);
        run(List.of(row(-7, -2, 1), row(-4, 1, -2)), new BigInteger[] {Z, Z}, new BigInteger[] {null, null}, false,
                64L << 20, 500);
        check(cacheChecks > 1000 && declined > 1000 && oracleSat > 0 && oracleUnsat > 0, "missing coverage");
        System.out.println("PASS systems=" + systems + " oracle_sat=" + oracleSat + " oracle_unsat=" + oracleUnsat
                + " witnesses=" + witnesses + " exact_gain_checks=" + cacheChecks + " declined_checks=" + declined
                + " assertions=" + assertions);
    }
}
