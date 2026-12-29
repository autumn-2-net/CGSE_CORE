// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/**
 * An exact optimal projection has already produced a binary point at the
 * request work limit. This is only a count witness, not an executable plan.
 */
public final class CountPumpBudgetTest {
    static final BigInteger Z = BigInteger.ZERO, O = BigInteger.ONE;
    static Object read(Object holder, String name) throws Exception {
        var field = holder.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(holder);
    }
    static long sample(String mode, int n, long cap) throws Exception {
        boolean half = mode.startsWith("half");
        var b = new PlanningBudget(0, cap, 1_000_000, 0, 64L << 20,
                () -> false, System::nanoTime, !mode.endsWith("old"));
        var low = new BigInteger[n];
        var high = new BigInteger[n];
        var point = new ExactRational[n];
        Arrays.fill(low, Z);
        Arrays.fill(high, O);
        var weight = half ? BigInteger.TWO : O;
        Arrays.fill(point, new ExactRational(O, BigInteger.valueOf(n).multiply(weight)));
        var terms = new LinkedHashMap<Integer, BigInteger>();
        for (int i = 0; i < n; i++) terms.put(i, weight.negate());
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        rows.add(new ExactLinearProgram.Constraint(terms, O.negate()));
        if (half) {
            terms.replaceAll((k, v) -> weight);
            rows.add(new ExactLinearProgram.Constraint(terms, O));
        }
        try (var pump = new CountFeasibilityPump(rows, low, high, point, b)) {
            boolean done = false;
            long before = 0;
            while (!done && (int) read(pump, "rounds") == 0) {
                before = (long) read(pump, "work");
                done = pump.step();
            }
            long paid = (long) read(pump, "work");
            if ((int) read(pump, "rounds") != 1 && pump.counts() == null)
                throw new AssertionError("Did not complete projection, n=" + n + " " + b.diagnostics());
            var optimum = (ExactRational[]) read(pump, "point");
            if (pump.counts() == null) {
                boolean integral = Arrays.stream(optimum).allMatch(ExactRational::integral);
                if (integral == half) throw new AssertionError("unexpected projection");
                if (!half) check(Arrays.stream(optimum).map(ExactRational::numerator).toArray(BigInteger[]::new));
            }
            // Use only unmodified public step results for the final assertion.
            try {
                while (!done) done = pump.step();
            } catch (PlanningBudget.Exhausted stop) {
                if (!half || stop.limit() != PlanningBudget.Limit.SEARCH_LIMIT) throw stop;
            }
            var answer = pump.counts();
            System.out.println(mode + " n=" + n + " requestCap=" + cap + " prior=" + before +
                    " firstProjection=" + paid + " counts=" + Arrays.toString(answer) + " " + b.diagnostics());
            if (half && answer != null) throw new AssertionError("2*sum(x)=1 cannot be integral");
            if (!half) check(answer);
            return paid;
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("leak " + b.reservedBytes());
        }
    }
    static void check(BigInteger[] answer) {
        if (answer == null || !Arrays.stream(answer).allMatch(x -> O.equals(x) || Z.equals(x))
                || Arrays.stream(answer).filter(O::equals).count() != 1)
            throw new AssertionError("exact optimal binary projection lost");
    }
    public static void main(String[] args) throws Exception {
        for (String mode : args.length == 0 ? "plain cap capold half halfold small smallold halfsmall halfsmallold".split(" ") : args) {
            boolean small = mode.contains("small");
            int n = small ? 8 : 16;
            long first = sample(mode, n, small ? 32_768 : 120_000);
            if (!mode.equals("plain")) {
                sample(mode, n, first);
            }
        }
    }
}
