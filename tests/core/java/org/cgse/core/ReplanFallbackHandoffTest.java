// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** A frozen suffix and the recovery attempt borrow the same host memory. */
public final class ReplanFallbackHandoffTest {
    private static final long WORK = 1_000_000, MEMORY = 64L << 20;
    private enum Cut { BEFORE, COMPILATION, DIRECT, SCHEDULED }

    private static void check(boolean ok, Object message) {
        if (!ok) throw new AssertionError(message);
    }

    private static GraphPlan<String> chain(int length) {
        var recipes = new LinkedHashMap<String, GraphRecipe<String>>();
        var batches = new ArrayList<PlanStep>();
        for (int i = 0; i < length; i++) {
            String id = "r" + i;
            recipes.put(id, new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>("X" + i, 1)),
                    Map.of("X" + (i + 1), 1L)));
            batches.add(new PlanStep.Batch(id, 1));
        }
        return new GraphPlan<>("X" + length, 1, false, new PlanStep.Sequence(batches), recipes, Map.of("X0", 1L),
                Map.of(), Map.of(), PlanningStatus.funded(), 0, 0);
    }

    private static long run(GraphPlan<String> source, GraphJobRuntime.Backend backend, boolean reload, Cut cut, long cap,
                            long preparation) {
        var job = new GraphJobRuntime<>(source, source.initial(), Map.of(), Map.of(), backend);
        if (reload) job = new GraphJobRuntime<>(job.snapshot());
        var checkpoint = job.beginReplan();
        var memory = new PlanningMemory(cap);
        var b = new PlanningBudget(0, WORK, WORK, preparation, MEMORY, () -> false, () -> 0L).memory(memory);
        var compiler = new GraphCompiler<>(List.copyOf(source.recipes().values()));
        var work = new RequestPlanningWork<>(compiler, source.target(), 1, Map.of(), Set.of(),
                checkpoint, false, false, "REPLAN", CatalystPolicy.MINIMAL, true, false, b, () -> false,
                report -> check(b.reservedBytes() == 0, "suffix still held at delivery"));
        try {
            if (cut != Cut.BEFORE) {
                // Move into the binding pass with a non-empty partial proposal.
                while (b.compilationWork() < source.recipes().size())
                    check(!work.advance(null), "missed rebind");
                check(b.reservedBytes() > 0 && work.latest().plan() == null, "expected pending proposal");
            }
            b.compilationCharge(b.remainingCompilationWork());
            GraphPlan<String> answer;
            if (cut == Cut.DIRECT) {
                answer = work.limited(new PlanningBudget.Exhausted(PlanningStatus.Stop.SEARCH_LIMIT));
            } else if (cut == Cut.SCHEDULED) {
                try (var scheduler = new PlanningScheduler(1, 2, 2, Long.MAX_VALUE)) {
                    answer = scheduler.submit(work, b).join();
                }
            } else {
                while (!work.advance(null)) {}
                answer = work.result();
            }
            check(work.fallbackMode() && answer.status().executable() && work.latest().plan() == answer, work.attempts());
            check(answer.initial().equals(source.initial()) &&
                    answer.patternTimesExact().equals(source.patternTimesExact()), answer.initial());
            PlanVerifier.verifyRuntimeInventory(answer);
            var quote = job.quoteSuffix(checkpoint.epoch(), answer, Map.of());
            check(quote.wanted().isEmpty() && job.replaceSuffix(quote, Map.of()), "asked for stock twice");
            var restored = new GraphJobRuntime<>(job.snapshot());
            check(restored.owned().equals(source.initial()) && restored.expected().isEmpty() &&
                    restored.pendingRuns().equals(source.patternTimes()), "lost suffix or inventory");
            return work.activeBudget().peakBytes();
        } finally {
            work.close();
            check(b.reservedBytes() == 0 && work.activeBudget().reservedBytes() == 0 && memory.used() == 0,
                    "leaked proposal or recovery memory");
            b.closeMemory();
        }
    }

    public static void main(String[] args) {
        for (var backend : GraphJobRuntime.Backend.values()) for (boolean reload : List.of(false, true)) {
            for (long prep : new long[]{0, 8192}) {
                var source = chain(12);
                // The independent recovery attempt must fit in its own measured peak.
                long peak = run(source, backend, reload, Cut.BEFORE, MEMORY, prep);
                for (var cut : Cut.values()) run(source, backend, reload, cut, peak, prep);
            }
        }
    }
}
