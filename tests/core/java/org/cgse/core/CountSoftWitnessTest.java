// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.function.LongSupplier;

/** A completed hard assignment still exists if scoring it cannot finish.
 * This probes the optimizing/internal entry, not the first-witness-only caller. */
public final class CountSoftWitnessTest {
    private static final class Clock implements LongSupplier {
        final boolean armed;
        boolean late;
        Clock(boolean cut) { armed = cut; }
        public long getAsLong() {
            if (armed && !late) for (var frame : Thread.currentThread().getStackTrace()) {
                if (frame.getClassName().equals(CountSoftSearch.class.getName()) && frame.getMethodName().equals("cost") ||
                        frame.getClassName().equals(CountCoreSoft.class.getName()) && frame.getMethodName().equals("satisfies")) {
                    late = true;
                    break;
                }
            }
            return late ? 1_000_001L : 1L;
        }
    }

    private static void run(String mode) {
        BigInteger z = BigInteger.ZERO, o = BigInteger.ONE;
        var hard = List.of(new ExactLinearProgram.Constraint(Map.of(0, o.negate()), o.negate()));
        var preference = new CountSoftSearch.Soft(new ExactLinearProgram.Constraint(Map.of(0, o), o), o);
        var soft = Collections.nCopies(mode.contains("core") ? 8 : 1, preference);
        var clock = new Clock(!mode.startsWith("plain"));
        var b = new PlanningBudget(1, 2_000_000, 1_000_000, 0, 64L << 20, () -> false, clock, !mode.endsWith("old"));
        try (var owner = new CountSoftSearch(hard, new BigInteger[]{z}, new BigInteger[]{o}, soft, b, 65536)) {
            try {
                if (mode.startsWith("first")) {
                    while (!owner.stepForWitness()) {}
                } else {
                    while (!owner.step()) {}
                }
            } catch (PlanningBudget.Exhausted ex) {
                if (!clock.late || ex.limit() != PlanningBudget.Limit.TIMEOUT) throw ex;
            }
            var counts = owner.counts();
            System.out.println(mode + " scoringInterrupted=" + clock.late + " counts=" + Arrays.toString(counts) +
                    " cost=" + owner.cost() + " optimal=" + owner.optimal() + " work=" + b.searchWork());
            if (owner.infeasible() || !Arrays.equals(counts, new BigInteger[]{o}))
                throw new AssertionError("hard witness was valid before the optional soft score");
            if (owner.cost() != null && owner.cost().signum() != 0 || owner.cost() == null && owner.optimal())
                throw new AssertionError("unproved objective");
            if (mode.startsWith("plain") && (!owner.optimal() || !z.equals(owner.cost())))
                throw new AssertionError("ordinary optimization");
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("leak " + b.reservedBytes());
        }
    }

    public static void main(String[] args) {
        if (args.length == 0) args = "first firstcore plain plaincore cut cutcore cutold cutcoreold".split(" ");
        for (String arg : args) run(arg);
    }
}
