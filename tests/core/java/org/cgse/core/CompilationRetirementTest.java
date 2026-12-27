// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

/** Releasing unrelated work cannot make an incomplete traversal a valid cached graph. */
public final class CompilationRetirementTest {
    private static final long MAX = 1L << 20;
    private static PlanningBudget budget(AtomicBoolean stop) {
        return new PlanningBudget(0, 1_000_000, MAX, stop::get, System::nanoTime);
    }

    public static void main(String[] args) {
        for (String mode : args.length == 0 ? new String[]{"pending", "ports", "closed", "yield", "finished"} : args)
            run(mode);
    }

    private static void run(String mode) {
        var r = new GraphRecipe<>("press", "press", List.of(new GraphRecipe.Slot<>("blank", 1)), Map.of("die", 2L));
        var s = new GraphRecipe<>("roll", "roll", List.of(new GraphRecipe.Slot<>("die", 1)), Map.of("blank", 1L));
        var compiler = new GraphCompiler<>(List.of(r, s));
        var stop = new AtomicBoolean();
        var b = budget(stop);
        if (mode.equals("finished")) {
            try (var fold = new SummaryComputation<>(new PlanStep.Batch("press", 1), Map.of("press", r), b)) {
                while (!fold.step()) {}
                var paid = fold.result();
                long work = b.nodes();
                if (!fold.step() || fold.result() != paid || b.nodes() != work) throw new AssertionError("repayment");
                stop.set(true);
                try { fold.step(); throw new AssertionError("ignored cancellation"); }
                catch (CancellationException expected) {}
            }
            return;
        }
        var work = compiler.begin("die", Map.of(), Set.of(), b);
        try (work) {
            if (mode.equals("yield")) {
                while (!work.step()) {}
                if (work.result().regions().size() != 1 || work.result().recipes().size() != 2)
                    throw new AssertionError("broken closure");
            } else {
                if (mode.equals("closed")) work.close();
                else {
                    if (mode.equals("ports")) work.step();
                    long hold = b.availableBytes();
                    b.reserve(hold);
                    try { work.step(); throw new AssertionError("expected pressure"); }
                    catch (PlanningBudget.Exhausted ex) {
                        if (ex.limit() != PlanningBudget.Limit.MEMORY_LIMIT) throw ex;
                    } finally { b.release(hold); }
                }
                try {
                    while (!work.step()) {}
                    throw new AssertionError("published abandoned compiler " + work.result().recipes().keySet());
                } catch (IllegalStateException expected) {}
                try { work.result(); throw new AssertionError("abandoned result"); }
                catch (IllegalStateException expected) {}
                if (compiler.cacheMetrics().caches().get("topology").entries() != 0)
                    throw new AssertionError("poisoned topology");
            }
        }
        if (b.reservedBytes() != 0) throw new AssertionError("leaked " + b.reservedBytes());
        var next = compiler.compile("die", Map.of(), Set.of(), budget(stop));
        if (next.regions().size() != 1 || next.recipes().size() != 2) throw new AssertionError("retry lost cycle");
    }
}
