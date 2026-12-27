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
public final class CountPackingCostEventTest {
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
            while (field("search").get(core) == null)
                if (core.step()) throw new AssertionError("Fixture closed before enumeration");
            long maximum = field("maximumWork").getLong(core);
            // Match CountPackingScoutTest: advance only the private phase clock.
            field("work").setLong(core, field("normalWork").getLong(core));
            core.resume(Long.MAX_VALUE);
            core.step();
            if (core.phase() != CountPackingCore.Phase.CONFLICT_REPAIR)
                throw new AssertionError("Expected an active repair");
            var frontier = field("search").get(core);
            int epoch = core.completionEpoch();
            field("work").setLong(core, field("wideScoutAt").getLong(core));
            core.resume(Long.MAX_VALUE);
            long before = core.work(), reserved = b.availableBytes();
            if (!b.tryReserve(reserved)) throw new AssertionError("Failed to occupy free budget");
            try {
                if (name.equals("handoff")) worker.submit(core::step).get();
                else core.step();
            } finally { b.release(reserved); }
            if (!field("wideScoutAttempted").getBoolean(core) || field("scouting").getBoolean(core) ||
                    field("search").get(core) != frontier)
                throw new AssertionError("Exchange denial did not restore the original frontier");
            long spent = core.work() - before;
            if (spent <= 0 || core.restoredScoutWork() != spent || core.completionEpoch() != epoch + 1)
                throw new AssertionError(name + " spent=" + spent + " restored=" + core.restoredScoutWork() +
                        " events=" + (core.completionEpoch() - epoch));
            if (maximum != field("maximumWork").getLong(core) || core.remainingAllowance() != maximum - core.work())
                throw new AssertionError("Local cap changed or total work was refunded");
        } finally { worker.shutdownNow(); }
        if (b.reservedBytes() != 0) throw new AssertionError("Leaked reservation " + b.reservedBytes());
    }
}
