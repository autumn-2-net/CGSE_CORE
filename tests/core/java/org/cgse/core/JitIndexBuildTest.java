// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

/** Indexing is optional even when a verified result changes owner mid-build. */
public final class JitIndexBuildTest {
    static <K> void prepare(GraphPlan<K> plan, PlanningBudget budget) {
        try (var work = new JitIndexBuild<>(plan, budget)) {
            while (!work.step()) {}
        }
    }

    private static PlanningBudget budget(long memory, AtomicBoolean stop) {
        return new PlanningBudget(0, 1, 1, 8192, memory, stop::get, System::nanoTime);
    }

    public static void main(String[] args) {
        verifyTurns(false);
        verifyTurns(true);
        withdraw();
        stopOnKey(false);
        stopOnKey(true);
        settledRequest();
        System.out.println("Sliced JIT reads, optional admission and settled request lifetime passed");
    }

    private static GraphPlan<Integer> cold(boolean wide) {
        var recipes = new LinkedHashMap<String, GraphRecipe<Integer>>();
        var steps = new ArrayList<PlanStep>();
        for (int i = 0; i < 512; i++) {
            String id = "stage" + i;
            var inputs = new ArrayList<GraphRecipe.Slot<Integer>>();
            inputs.add(new GraphRecipe.Slot<>(i > 0 ? 0 : -1, 1));
            if (wide && i == 0)
                for (int k = 0; k < 512; k++) inputs.add(new GraphRecipe.Slot<>(-2 - k, 1));
            if (wide && i == 511)
                for (int k = 1; k < i; k++) inputs.add(new GraphRecipe.Slot<>(k, 1));
            recipes.put(id, new GraphRecipe<>(id, id, inputs, Map.of(i, i == 0 ? 511L : 1L)));
            steps.add(new PlanStep.Batch(id, 2L));
        }
        var word = new PlanStep.Sequence(steps);
        var stock = PlanVerifier.initialExact(word, recipes, 511, 2, Map.of());
        return new GraphPlan<>(511, 2, false, word, recipes, stock, Map.of(), Map.of(),
                PlanningStatus.funded(), 0, 0);
    }

    private static void verifyTurns(boolean wide) {
        var plan = cold(wide);
        var annotated = plan.restrictedChoice();
        var stop = new AtomicBoolean();
        var b = budget(2 << 20, stop);
        try (var index = new JitIndexBuild<>(plan, b)) {
            boolean done;
            do {
                long before = b.serviceTicks();
                done = CountFrontierChecks.visit(b, 1, index::step);
                check(b.serviceTicks() - before <= PlanningBudget.WORK_SCALE, "monolithic read");
            } while (!done);
        }
        check(b.reservedBytes() == 0 && b.cachePreparationWork() > 0, "unpaid or leaked");
        check(b.searchWork() == 0 && b.compilationWork() == 0, "index charged to solver");
        var next = budget(2 << 20, stop);
        prepare(annotated, next);
        check(next.cacheAccessWork() > 0 && next.cachePreparationWork() == 0, "annotation lost handoff");
        var graph = plan.executionGraph();
        check(annotated.executionGraph() == graph && graph.sharedFeed(0) && graph.singleSource(511),
                "port ownership lost");
        PlanVerifier.verify(plan);
        PlanVerifier.verifyRuntimeInventory(plan);
    }

    private static void withdraw() {
        var stop = new AtomicBoolean();
        var plan = cold(true);
        var b = budget(2 << 20, stop);
        try (var index = new JitIndexBuild<>(plan, b)) {
            check(!CountFrontierChecks.visit(b, 1, index::step) && b.reservedBytes() > 0, "no live reader");
            var other = budget(1 << 20, stop);
            prepare(plan.restrictedChoice(), other);
            check(other.cachePreparationWork() == 0 && other.peakBytes() == 0, "concurrent duplicate");
            stop.set(true);
            try {
                index.step();
                throw new AssertionError("ignored cancellation");
            } catch (CancellationException expected) {}
        }
        check(b.reservedBytes() == 0, "cancel leaked");
        stop.set(false);
        var busy = budget(2048, stop);
        busy.reserve(1800);
        try (var retained = busy.retained((bytes, pressure) -> {
            throw new AssertionError("optional readers must not reclaim");
        })) {
            prepare(plan, busy);
            check(busy.reservedBytes() == 1800, "partial publication");
        } finally {
            busy.release(1800);
        }
        var retry = budget(2 << 20, stop);
        prepare(plan, retry);
        check(retry.cachePreparationWork() > 0 && retry.reservedBytes() == 0, "writer lease lost");
    }

    private static RequestPlanningWork<Integer> request(GraphCompiler<Integer> c, PlanningBudget b) {
        return new RequestPlanningWork<>(c, 31, 2, Map.of(-1, 2L), Set.of(), null, false, false,
                "DEFAULT", CatalystPolicy.MINIMAL, true, false, b, () -> false,
                report -> { throw new AssertionError("unexpected new solve"); });
    }

    private static void settledRequest() {
        var recipes = new ArrayList<GraphRecipe<Integer>>();
        for (int i = 0; i < 32; i++) recipes.add(new GraphRecipe<>("r" + i, "r" + i,
                List.of(new GraphRecipe.Slot<>(i - 1, 1)), Map.of(i, 1L)));
        var compiler = new GraphCompiler<>(recipes);
        var cold = new PlanningBudget(0, 1000000, 1000000, 0, 8 << 20, () -> false, System::nanoTime);
        RequestPlanningWork.ReuseCandidate<Integer> previous;
        var first = request(compiler, cold);
        try {
            while (!first.advance(null)) {}
            previous = first.reuseCandidate();
            check(previous != null, "missing original receipt");
        } finally { first.close(); }
        var stop = new AtomicBoolean();
        var interrupted = budget(2 << 20, stop);
        var cancelled = request(compiler, interrupted).reuseCandidate(previous);
        try {
            while (interrupted.cachePreparationWork() == 0) check(!cancelled.advance(null), "no pending build");
            stop.set(true);
            expectCancel(() -> cancelled.advance(null));
            stop.set(false);
            expectCancel(() -> cancelled.advance(null));
            expectCancel(() -> cancelled.limited(new PlanningBudget.Exhausted()));
            check(cancelled.result() == null && interrupted.reservedBytes() == 0, "cancelled index retained");
        } finally { cancelled.close(); }
        var b = budget(2 << 20, new AtomicBoolean());
        var second = request(compiler, b).reuseCandidate(previous);
        try {
            while (b.cachePreparationWork() == 0) check(!second.advance(null), "index blocked publication");
            var settled = second.latest().plan();
            check(settled != null && settled.status().executable(), "verified result not published before optional build");
            var retained = second.limited(new PlanningBudget.Exhausted(PlanningStatus.Stop.MEMORY_LIMIT));
            check(retained == settled && second.result() == settled && !second.fallbackMode(), "index changed answer");
            PlanVerifier.verify(retained);
            PlanVerifier.verifyRuntimeInventory(retained);
        } finally { second.close(); }
        check(b.searchWork() == 0 && b.compilationWork() == 0 && b.reservedBytes() == 0, "replayed exact hit");
    }

    private static final class Key {
        PlanningBudget stop;
        int probes;
        @Override public int hashCode() {
            if (stop != null && ++probes == 1) stop.cancel();
            return System.identityHashCode(this);
        }
    }

    private static void stopOnKey(boolean terminal) {
        var stock = new LinkedHashMap<Key, Long>();
        var inputs = new ArrayList<GraphRecipe.Slot<Key>>();
        for (int i = 0; i < 256; i++) {
            var key = new Key();
            stock.put(key, 1L);
            inputs.add(new GraphRecipe.Slot<>(key, 1));
        }
        var goal = new Key();
        var recipe = new GraphRecipe<>("r", "r", inputs, Map.of(goal, 1L));
        var word = new PlanStep.Sequence(List.of(new PlanStep.Batch("r", 1)));
        var plan = new GraphPlan<>(goal, 1, false, word, Map.of("r", recipe), stock, Map.of(), Map.of(),
                PlanningStatus.funded(), 0, 0);
        if (terminal) {
            var paid = new PlanningBudget(0, 100000, () -> false);
            try (var fold = new SummaryComputation<>(word, plan.recipes(), paid, true)) {
                while (!fold.step()) {}
                plan.retainBatches(fold);
            }
            check(plan.executionShape().path(), "missing path certificate");
        } else plan.patternTimesExact();
        var b = budget(1 << 20, new AtomicBoolean());
        if (terminal) goal.stop = b;
        else stock.keySet().forEach(key -> key.stop = b);
        try (var reader = new JitIndexBuild<>(plan, b)) {
            expectCancel(() -> CountFrontierChecks.visit(b, 8192, reader::step));
        }
        check(b.cachePreparationWork() == 1 && b.reservedBytes() == 0, "unvisited keys prepaid");
        var retry = budget(1 << 20, new AtomicBoolean());
        prepare(plan, retry);
        check(retry.cachePreparationWork() > 0 && plan.executionGraph().singleSource(goal),
                "cancelled publication replaced the next complete index");
        PlanVerifier.verify(plan);
    }

    private static void expectCancel(Runnable call) {
        try {
            call.run();
            throw new AssertionError("cancelled request continued");
        } catch (CancellationException expected) {}
    }

    private static void check(boolean valid, String reason) {
        if (!valid) throw new AssertionError(reason);
    }
}
