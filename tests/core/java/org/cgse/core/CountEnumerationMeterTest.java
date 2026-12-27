// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Original-coordinate oracles for candidate-only sphere/box search and retained ownership. */
public final class CountEnumerationMeterTest {
    private record Model(List<ExactLinearProgram.Constraint> rows, BigInteger[] low, BigInteger[] high) {}
    private record Result(List<BigInteger> counts, long work, long peak) {}

    public static void main(String[] args) throws Exception {
        smallOracles();
    }

    private static void smallOracles() {
        var basis = List.of(new BigInteger[]{bi(2), bi(-1), bi(0)}, new BigInteger[]{bi(1), bi(0), bi(-1)});
        var mu = new ExactRational[][]{{ExactRational.ONE, ExactRational.ZERO}, {q(2,5), ExactRational.ONE}};
        var norms = new ExactRational[]{q(5,1), q(6,5)};
        int feasible = 0, empty = 0;
        for (int seed = 0; seed < 48; seed++) {
            var random = new Random(719923 + seed);
            var low = new BigInteger[3]; var high = new BigInteger[3]; var point = new BigInteger[3];
            for (int i = 0; i < 3; i++) {
                var shift = seed % 3 == 0 ? BigInteger.ONE.shiftLeft(70).multiply(bi(i % 2 == 0 ? 1 : -1)) : BigInteger.ZERO;
                point[i] = shift;
                low[i] = shift.add(bi(random.nextInt(7) - 3)); high[i] = low[i].add(bi(random.nextInt(4)));
            }
            var rows = new ArrayList<ExactLinearProgram.Constraint>();
            var normal = Map.of(0, bi(1), 1, bi(2), 2, bi(1));
            var rhs = activity(normal, point);
            rows.add(new ExactLinearProgram.Constraint(normal, rhs));
            rows.add(new ExactLinearProgram.Constraint(Map.of(0, bi(-1), 1, bi(-2), 2, bi(-1)), rhs.negate()));
            // A valid lattice point can still violate an original side row.
            var scale = seed >= 24 ? BigInteger.ONE.shiftLeft(80) : BigInteger.ONE;
            rows.add(new ExactLinearProgram.Constraint(Map.of(0, scale), point[0].multiply(scale)));
            var model = new Model(rows, low, high);
            boolean expected = false;
            for (var a = low[0]; a.compareTo(high[0]) <= 0; a = a.add(BigInteger.ONE))
                for (var b = low[1]; b.compareTo(high[1]) <= 0; b = b.add(BigInteger.ONE))
                    for (var c = low[2]; c.compareTo(high[2]) <= 0; c = c.add(BigInteger.ONE))
                        expected |= valid(model, new BigInteger[]{a,b,c});
            var budget = budget(() -> false);
            try (var search = new CountLatticeEnumeration(rows, low, high, point, basis, mu, norms, budget)) {
                var meter = new PlanningBudget.Meter();
                int index = 0;
                boolean done;
                do {
                    budget.operations(PlanningBudget.Operation.SCAN, 0, 1 + (index++ & 1));
                    try (var active = meter.enter(budget)) { done = search.step(); }
                    if (search.work() != meter.work()) throw new AssertionError(seed + "/" + index + ": " + search.work() + " required " + meter.work());
                } while (!done);
                var found = search.counts();
                check((found != null) == expected, "Small exhaustive oracle mismatch " + seed);
                if (found != null) { check(valid(model, found), "Numerical hint escaped integer verification"); feasible++; }
                else empty++;
            }
            check(budget.reservedBytes() == 0, "Small enumeration retained memory");
        }
        check(feasible > 5 && empty > 5, "Small oracles lack positive or empty boxes");
    }

    private static boolean valid(Model model, BigInteger[] values) {
        for (int i = 0; i < values.length; i++) if (values[i].compareTo(model.low[i]) < 0 || values[i].compareTo(model.high[i]) > 0) return false;
        for (var row : model.rows) if (activity(row.terms(), values).compareTo(row.upper()) > 0) return false;
        return true;
    }
    private static BigInteger activity(Map<Integer,BigInteger> terms, BigInteger[] values) {
        var total = BigInteger.ZERO;
        for (var term : terms.entrySet()) total = total.add(term.getValue().multiply(values[term.getKey()]));
        return total;
    }
    private static PlanningBudget budget(java.util.function.BooleanSupplier cancelled) { return new PlanningBudget(0,8_000_000,64L<<20,cancelled,System::nanoTime); }
    private static BigInteger bi(long value) { return BigInteger.valueOf(value); }
    private static ExactRational q(long a, long b) { return new ExactRational(bi(a),bi(b)); }
    private static void check(boolean condition, String message) { if (!condition) throw new AssertionError(message); }
}
