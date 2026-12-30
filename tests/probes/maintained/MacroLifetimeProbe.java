// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
// Maintained from MacroLifetimeProbe-92c455c6ba3b. The original is archived in probes/java.
package org.cgse.core;

import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

public final class MacroLifetimeProbe {
    static int checks;

    private static void check(boolean ok, String why) {
        checks++;
        if (!ok) throw new AssertionError(why);
    }

    private static Map<String, GraphRecipe<String>> chain(int size) {
        var result = new LinkedHashMap<String, GraphRecipe<String>>();
        for (int i = 0; i < size; i++) {
            String id = "r" + i;
            result.put(id, new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>("X" + i, 2 + i % 3)),
                    Map.of("X" + (i + 1), 3L + i % 2)));
        }
        return result;
    }

    private static void direct() {
        var originals = chain(8);
        for (int stop : new int[]{1, 2, 4, 8, 16, 32, 64, 128}) {
            var calls = new AtomicInteger();
            var budget = new PlanningBudget(0, 1_000_000, 64L << 20,
                    () -> calls.incrementAndGet() > stop, System::nanoTime);
            try (var macro = new LinearMacroCompilation<>(originals, "X8", Set.of(), budget)) {
                while (!macro.step()) {}
            } catch (CancellationException expected) {
                check(calls.get() > stop, "Spurious cancellation");
            }
            check(budget.reservedBytes() == 0, "Macro compilation leak at " + stop);
        }
        for (int stop : new int[]{1, 2, 4, 8, 16, 32, 64}) {
            var calls = new AtomicInteger();
            var limit = new AtomicInteger(Integer.MAX_VALUE);
            var budget = new PlanningBudget(0, 1_000_000, 64L << 20,
                    () -> calls.incrementAndGet() > limit.get(), System::nanoTime);
            try (var macro = new LinearMacroCompilation<>(originals, "X8", Set.of(), budget)) {
                while (!macro.step()) {}
                String id = macro.recipes().keySet().stream().filter(s -> !originals.containsKey(s))
                        .findFirst().orElseThrow();
                var kept = macro.expand(new PlanStep.Batch(id, 1));
                long once = budget.reservedBytes();
                var original = GraphFixtureRegression.summary(kept, originals, new IdentityHashMap<>());
                macro.expand(new PlanStep.Batch(id, 2));
                check(budget.reservedBytes() == once, "Abandoned expansion accumulates");
                limit.set(calls.get() + stop);
                try {
                    macro.expand(new PlanStep.Sequence(Collections.nCopies(16, new PlanStep.Batch(id, 3))));
                } catch (CancellationException expected) {
                    check(calls.get() > limit.get(), "Spurious expansion cancellation");
                }
                var replay = GraphFixtureRegression.summary(kept, originals, new IdentityHashMap<>());
                check(replay.equals(original) && replay.delta().get("X8").signum() > 0,
                        "Old witness damaged by replacement");
            }
            check(budget.reservedBytes() == 0, "Expansion leak at " + stop);
        }
    }

    // Also called by the original AllocationLifetimeProbe. Measure the first
    // owned workspace rather than assigning a numeric phase to the macro.
    static void allocation() {
        var rules = List.copyOf(chain(40).values());
        for (boolean inWorkspace : List.of(false, true)) for (int extra : new int[]{0, 1, 4, 12, 30}) {
            var cancel = new AtomicBoolean();
            var budget = new PlanningBudget(0, 5_000_000, 64L << 20, cancel::get, System::nanoTime);
            var search = new AllocationSearch<>(new GraphCompiler<>(rules), "X40", 1,
                    Map.of("X0", 100000L), Set.of(), Map.of(), false, true, Set.of(), budget, System.nanoTime());
            try {
                if (inWorkspace) {
                    while (budget.reservedBytes() == 0) check(!search.step(), "No owned workspace");
                }
                for (int i = 0; i < extra; i++) check(!search.step(), "Premature terminal");
                cancel.set(true);
                try {
                    search.step();
                    throw new AssertionError("Cancellation ignored");
                } catch (CancellationException expected) {
                    check(search.verifiedResult() == null, "Cancelled prefix escaped");
                }
            } finally {
                search.discard();
                search.discard();
            }
            check(budget.reservedBytes() == 0, "Allocation leak at offset " + extra);
        }
    }

    public static void main(String[] args) {
        direct();
        allocation();
        System.out.println("Macro compilation, expansion and allocation cleanup checks=" + checks);
    }
}
