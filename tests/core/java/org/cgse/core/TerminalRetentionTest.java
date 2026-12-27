// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Exercise the real terminal child and its exact handoff to the boundary planner.
 * Supply a completed child so a large unrelated catalog is not required. */
public final class TerminalRetentionTest {
    private static void field(Object target, String name, Object value) throws ReflectiveOperationException {
        var f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    private static GraphRecipe<String> recipe(String id, Map<String,Long> in, Map<String,Long> out) {
        return new GraphRecipe<>(id, id, in.entrySet().stream().sorted(Map.Entry.comparingByKey())
                .map(e -> new GraphRecipe.Slot<>(e.getKey(), e.getValue())).toList(), out);
    }

    private static void run(String mode) throws Exception {
        boolean bill = mode.startsWith("bill");
        var finish = recipe("finish", Map.of("B", 1L), Map.of("T", 1L));
        var source = recipe("source", Map.of("X", 1L, "S", 1L), Map.of("S", 1L, "B", 1L));
        var compiler = new GraphCompiler<>(List.of(finish, source));
        var stock = bill ? Map.of("S", 1L) : Map.of("S", 1L, "X", 1L);
        var seeds = Map.of("S", 1L);
        var old = new GraphPlan<>("T", 1, true, new PlanStep.Batch("finish", 1), Map.of("finish", finish),
                Map.of("S", 1L, "B", 1L), seeds, Map.of("B", 1L), GraphPlan.Result.MISSING_INPUT, 0, 0);
        PlanVerifier.verify(old.fundedForVerification());
        var replay = new AtomicBoolean();
        var b = new PlanningBudget(0, 1_000_000, 64L << 20, () -> {
            if (!replay.get() && mode.equals("replay") && Arrays.stream(Thread.currentThread().getStackTrace()).anyMatch(f ->
                    f.getClassName().equals(PlanVerification.class.getName()) && f.getMethodName().equals("step")))
                replay.set(true);
            return false;
        }, System::nanoTime);
        try (var order = new RefillProducerOrder<>(compiler, Set.of("B"), Set.of(), Set.of(), b);
             var child = new RefillTerminalSearch<>(compiler, old, stock, Set.of(), Set.of("X"), Set.of(), true, b)) {
            while (!order.step()) {}
            while (!child.step()) {}
            var p = child.result();
            if (p == null || p.feasible() == bill || !p.missing().equals(bill ? Map.of("X", 1L) : Map.of()))
                throw new AssertionError("missed projected child " + b.diagnostics());
            PlanVerifier.verify(p.fundedForVerification());
            if (mode.equals("replay") && !replay.get()) throw new AssertionError("no original-word replay");
            try (var owner = new RefillPlanningSearch<>(compiler, old, order, stock, Set.of(), Set.of(), true, false, b)) {
                field(owner, "terminalSearch", child);
                field(owner, "terminalTried", true);
                long hold = mode.endsWith("Memory") ? b.availableBytes() : 0;
                b.reserve(hold);
                try {
                    boolean done = owner.step();
                    if (!mode.endsWith("Yield")) while (!done) done = owner.step();
                    var actual = owner.result();
                    System.out.println(mode + " work=" + b.nodes() + " bill=" + actual.missing() + " child=" + p.missing());
                    if (!actual.missing().equals(p.missing()) || actual.feasible() != p.feasible() ||
                            !actual.initial().equals(p.initial()) || actual.steps() != p.steps())
                        throw new AssertionError("lost restored " + (bill ? "terminal bill" : "funded schedule"));
                    PlanVerifier.verify(actual.fundedForVerification());
                } finally { b.release(hold); }
            }
        }
        if (b.reservedBytes() != 0) throw new AssertionError("leak");
    }

    public static void main(String[] args) throws Exception {
        for (String mode : args.length == 0 ? new String[]{"control", "bill", "replay", "paidMemory",
                "billMemory", "paidYield", "billYield"} : args) run(mode);
    }
}
