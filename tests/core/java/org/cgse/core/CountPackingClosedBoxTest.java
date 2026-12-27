// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;
import static org.cgse.core.ExactLinearProgram.Constraint;

/** Exhausting the current Boolean face need not exhaust the whole box. */
public final class CountPackingClosedBoxTest {
    private static void check(int free) {
        var lower = new BigInteger[65];
        Arrays.fill(lower, ZERO);
        var upper = lower.clone();
        Arrays.fill(upper, 0, free, ONE);
        // Only the last item fits alone. The LP prefers a fraction of
        // item zero. Every other overweight item has a smaller price loss
        // than the sole feasible choice, outside the first 64 variables.
        var capacity = new LinkedHashMap<Integer, BigInteger>();
        var demand = new LinkedHashMap<Integer, BigInteger>();
        for (int i = 0; i < free; i++) {
            capacity.put(i, valueOf(i == 0 ? 100 : i == 64 ? 49 : 50));
            demand.put(i, valueOf(i == 0 ? -100 : i == 64 ? -45 : -49));
        }
        var rows = List.of(new Constraint(capacity, valueOf(49)), new Constraint(demand, valueOf(-45)));
        var budget = new PlanningBudget(0, 2_000_000, 4L << 20, () -> false, System::nanoTime);
        try (var owner = CountModelViews.create(rows, lower, upper, budget);
             var core = CountPackingCore.create(owner.packingStructure(owner.original()), budget, Long.MAX_VALUE)) {
            while (!core.step()) {}
            if (core.paused() || core.counts() != null || CountContinuation.WithProof.class.isInstance(core))
                throw new AssertionError("A local search exported a result");
            try (var population = core.continuedPopulation()) {
                if ((population != null) != (free > Long.SIZE)) throw new AssertionError("Wrong face scope");
                if (population != null) {
                    population.resume(32768);
                    while (!population.step()) {}
                    var x = owner.restoreAndCheck(owner.original(), population.counts());
                    if (x == null || !ONE.equals(x[64])) throw new AssertionError("Lost unique outside assignment");
                }
            }
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Packing storage leaked");
    }

    public static void main(String[] args) {
        check(2);
        check(65);
        System.out.println("Only full Boolean exhaustion suppresses an identical population");
    }
}
