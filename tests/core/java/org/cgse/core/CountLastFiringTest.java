// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** The last dead ordering of a fixed firing multiset requires no extra poll. */
public final class CountLastFiringTest {
    private static final long WIDE = 1_000_000;
    private record Cut(int step, long paid) {}

    public static void main(String[] args) {
        for (String mode : args.length == 0 ? "control exact reverse partial positive".split(" ") : args) sample(mode);
        System.out.println("CountLastFiringTest PASS");
    }

    private static void sample(String mode) {
        Cut cut = run(mode, null);
        if (!mode.contains("control") && !mode.contains("positive")) run(mode, cut);
    }

    private static Cut run(String mode, Cut cut) {
        var b = new PlanningBudget(0, WIDE, WIDE, 0, 64L << 20, () -> false, System::nanoTime);
        var press = new GraphRecipe<>("press", "press", List.of(new GraphRecipe.Slot<>("blank", 1)), Map.of("die", 1L));
        var roll = new GraphRecipe<>("roll", "roll", List.of(new GraphRecipe.Slot<>("blank", 1)), Map.of("strip", 1L));
        var stamp = new GraphRecipe<>("stamp", "stamp", List.of(new GraphRecipe.Slot<>("die", 1),
                new GraphRecipe.Slot<>("strip", 1)), Map.of("die", 1L, "blank", 1L, "plate", 1L));
        var recipes = mode.contains("reverse") ? List.of(stamp, roll, press) : List.of(press, roll, stamp);
        var one = BigInteger.ONE;
        boolean positive = mode.contains("positive");
        boolean partial = cut != null && mode.contains("partial");
        try (var input = CountScheduleInput.fixed(recipes, Map.of("plate", one), Map.of("blank", positive ? 2L : 1L), Set.of(), b);
             var schedule = new CountSchedule<>(input, new BigInteger[]{one, one, one}, b)) {
            long before = 0;
            int step = 0;
            boolean done = false;
            try {
                while (!done) {
                    step++;
                    if (cut != null && step == cut.step()) b.charge(WIDE - cut.paid() + (partial ? 1 : 0));
                    before = b.searchWork();
                    done = schedule.step();
                }
            } catch (PlanningBudget.Exhausted limit) {
                if (cut == null) throw limit;
            }
            long spent = b.searchWork();
            System.out.println("cut=" + cut + " step=" + step + " last=" + (spent - before) + " spent=" + spent +
                    " result=" + schedule.result() + " " + b.diagnostics());
            if (partial) {
                if (done || schedule.result() != null) throw new AssertionError("incomplete order search proved too much");
                return cut;
            }
            if (positive) {
                if (schedule.result() != CountSchedule.Result.WITNESS || schedule.witness() == null)
                    throw new AssertionError("two blanks pay for both opening jobs");
                var plan = new GraphPlan<>("plate", 1, false, schedule.witness(),
                        Map.of("press", press, "roll", roll, "stamp", stamp),
                        Map.of("blank", 2L), Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
                PlanVerifier.verify(plan);
                if (!plan.patternTimesExact().equals(Map.of("press", one, "roll", one, "stamp", one)))
                    throw new AssertionError("changed the fixed multiset");
                return cut;
            }
            // Either opening recipe consumes the only blank. The stamp would return one,
            // but cannot start until both the die and strip exist.
            if (!done || schedule.result() != CountSchedule.Result.DEAD || schedule.witness() != null)
                throw new AssertionError("lost fixed-multiset rejection after the last dead ordering");
            // Every nonempty leaf tests at least one remaining input beyond the poll.
            // A final turn that only charges one unit therefore had no ordering to inspect.
            return spent - before == 1 ? new Cut(step - 1, before) : new Cut(step, spent);
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("leak " + b.reservedBytes());
        }
    }
}
