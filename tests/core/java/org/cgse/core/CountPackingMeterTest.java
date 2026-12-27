// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.lang.reflect.Field;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.List;
import java.util.TreeMap;
import java.util.concurrent.Executors;

/** Even a declined exchange pays for the projection built before index admission. */
public final class CountPackingMeterTest {
    public static void main(String[] args) throws Exception {
        for (String name : args.length == 0 ? new String[]{"same", "handoff"} : args) check(name);
    }

    private static Field field(String name) throws ReflectiveOperationException {
        var field = CountPackingCore.class.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static void check(String name) throws Exception {
        var low = new BigInteger[64];
        var high = new BigInteger[64];
        Arrays.fill(low, BigInteger.ZERO);
        Arrays.fill(high, BigInteger.ONE);
        var capacity = new TreeMap<Integer, BigInteger>();
        var demand = new TreeMap<Integer, BigInteger>();
        for (int i = 0; i < low.length; i++) {
            capacity.put(i, BigInteger.ONE);
            demand.put(i, BigInteger.ONE.negate());
        }
        var rows = List.of(new ExactLinearProgram.Constraint(capacity, BigInteger.TEN),
                new ExactLinearProgram.Constraint(demand, BigInteger.valueOf(-8)));
        var view = new CountModelViews.View("exchange-accounting", rows, low, high,
                new CountModelViews.Shape(64, 128, 1, 1), null, CountModelViews.Semantics.EQUIVALENT, null);
        var b = new PlanningBudget(0, 40_000_000, 64L << 20, () -> false, System::nanoTime);
        var worker = Executors.newSingleThreadExecutor();
        try (var core = CountPackingCore.create(view, new CountModelViews.Domains(low, high, 0), b, Long.MAX_VALUE)) {
            var meter = new PlanningBudget.Meter();
            long initial = core.work();
            int visits = 0;
            while (true) {
                int i = ++visits;
                java.util.concurrent.Callable<Boolean> call = () -> {
                    b.operations(PlanningBudget.Operation.SCAN, 0, 1 + i % 3);
                    try (var active = meter.enter(b)) { return core.step(); }
                };
                boolean complete = name.equals("handoff") && (i & 1) != 0 ? worker.submit(call).get() : call.call();
                if (core.work() != initial + meter.work())
                    throw new AssertionError("charged " + core.work() + " for " + (initial + meter.work()) + " after visit " + i);
                if (complete) break;
                if (i > 1000000) throw new AssertionError("stall");
            }
            if (core.counts() == null) throw new AssertionError("No packing solution");
            System.out.println(name + " visits=" + visits + " service=" + meter.work());
        } finally { worker.shutdownNow(); }
        if (b.reservedBytes() != 0) throw new AssertionError("leaked");
    }
}
