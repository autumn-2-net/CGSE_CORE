// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

/** A producer can be encountered twice, or paused at any individual input. */
public final class CountClosureCompilationTest {
    private static final int WIDTH = 257;
    private static final Set<String> SEEDS = new LinkedHashSet<>(List.of("extra", "r3", "T"));
    private static final Set<String> EXCLUDED = Set.of("skip");

    public static void main(String[] args) {
        for (boolean supplied : new boolean[] {false, true}) compare(supplied);
        for (boolean cancel : new boolean[] {false, true}) interrupted(cancel);
        wideKey();
        bindingLimit();
    }

    private static GraphCompiler<String> graph() {
        var inputs = new ArrayList<GraphRecipe.Slot<String>>();
        for (int i = 0; i < WIDTH; i++) inputs.add(new GraphRecipe.Slot<>("r" + i, 1));
        return new GraphCompiler<>(List.of(
                new GraphRecipe<>("main", "main", inputs, Map.of("T", 1L, "extra", 1L)),
                new GraphRecipe<>("skip", "skip", List.of(new GraphRecipe.Slot<>("undiscovered", 2)), Map.of("T", 2L)),
                new GraphRecipe<>("feed", "feed", List.of(new GraphRecipe.Slot<>("ore", 1)), Map.of("r0", 1L, "r1", 1L))));
    }

    private static PlanningBudget budget(AtomicBoolean stop) {
        return new PlanningBudget(0, 4096, 4096, 0, 1L << 20, stop::get, System::nanoTime);
    }

    private static void compare(boolean supplied) {
        var compiler = graph();
        var b = budget(new AtomicBoolean());
        var external = supplied ? Set.of("r0", "r1", "extra") : Set.<String>of();
        try (var cursor = new CountClosureCompilation<>(compiler, "T", SEEDS, EXCLUDED, b, external)) {
            int turns = CountFrontierChecks.finish(b, 1, cursor::step);
            var result = cursor.result();
            var expected = new ArrayList<String>();
            expected.add("T");
            if (!supplied) expected.add("extra");
            expected.add("r3");
            for (int i = supplied ? 2 : 0; i < WIDTH; i++) if (i != 3) expected.add("r" + i);
            if (!supplied) expected.add("ore");
            check(turns >= WIDTH && result.keys().equals(expected), "Wrong order or restart");
            for (int i = 0; i < expected.size(); i++) check(result.ids().get(expected.get(i)) == i, "Lost key position");
            check(result.recipes().size() == (supplied ? 1 : 2) &&
                    new ArrayList<>(result.bindings().values()).equals(result.recipes()), "Repeated or skipped recipe");
            int column = 0;
            for (var entry : result.bindings().entrySet()) {
                check(result.bindings().columns.get(entry.getKey()) == column &&
                        entry.getValue() == result.recipes().get(column++) &&
                        result.bindings().get(entry.getKey()) == entry.getValue(), "Lost binding coordinates");
                try {
                    entry.setValue(entry.getValue());
                    throw new AssertionError("Mutable binding");
                } catch (UnsupportedOperationException expectedFailure) { /* Published as one immutable index. */ }
            }
            check(column == result.recipes().size() && result.bindings().get("skip") == null, "Bad lookup");
            try {
                result.bindings().columns.clear();
                throw new AssertionError("Mutable proof coordinates");
            } catch (UnsupportedOperationException expectedFailure) { /* Borrowed by the order. */ }
            check(result.incidences() == WIDTH + (supplied ? 2 : 5), "Wrong incidence count");
            long scans = SEEDS.size() + WIDTH + (supplied ? 0 : 1);
            long expectedTicks = scans * PlanningBudget.Operation.SCAN.ticks +
                    (long) (expected.size() + (supplied ? 2 : 5)) * PlanningBudget.WORK_SCALE;
            check(b.threadTicks() == expectedTicks && b.searchWork() == 0, "Lost or repeated closure work");
            var hit = budget(new AtomicBoolean());
            if (!supplied) hit.compilationCharge(hit.remainingCompilationWork());
            var full = compiler.countClosure("T", SEEDS, EXCLUDED, hit);
            if (supplied) check(full.bindings().containsKey("feed") && full != result, "Leaked terminal domain");
            else check(full == result && hit.peakBytes() == 0 && hit.cachePreparationWork() == 0, "Missed donor");
        }
        check(b.reservedBytes() == 0, "Closure leaked");
    }

    private static void interrupted(boolean cancel) {
        var compiler = graph();
        var stop = new AtomicBoolean();
        var b = budget(stop);
        try (var cursor = new CountClosureCompilation<>(compiler, "T", SEEDS, EXCLUDED, b, Set.of())) {
            check(!CountFrontierChecks.visit(b, 8, cursor::step), "Expected partial input");
            long held = cancel ? 0 : b.availableBytes();
            b.reserve(held);
            stop.set(cancel);
            try {
                CountFrontierChecks.finish(b, 1, cursor::step);
                check(!cancel && cursor.result() == null, "Partial result escaped");
            } catch (CancellationException expected) { check(cancel, "Unexpected cancellation"); }
            finally { b.release(held); }
        }
        check(b.reservedBytes() == 0 && compiler.cacheMetrics().caches().get("count_closure").entries() == 0,
                "Partial closure retained");
        var retry = budget(new AtomicBoolean());
        check(compiler.countClosure("T", SEEDS, EXCLUDED, retry).bindings().size() == 2, "Failed retry");
    }

    private static void bindingLimit() {
        var sources = new ArrayList<GraphRecipe<String>>();
        for (int i = 0; i < WIDTH; i++)
            sources.add(new GraphRecipe<>("r" + i, "r" + i, List.of(new GraphRecipe.Slot<>("p" + i, 1)), Map.of("T", 1L)));
        long workspace = 512L + 96L * (1 + 2 * WIDTH);
        for (long limit : new long[] { workspace - 1, workspace }) {
            var compiler = new GraphCompiler<>(sources);
            var b = new PlanningBudget(0, 4096, 4096, 0, limit, () -> false, System::nanoTime);
            try (var work = new CountClosureCompilation<>(compiler, "T", Set.of(), Set.of(), b, Set.of())) {
                check(CountFrontierChecks.finish(b, 1, work::step) > WIDTH, "Lost column pauses");
                var value = work.result();
                check((value != null) == (limit == workspace), "Changed binding admission");
                if (value != null)
                    check(value.bindings().columns.get("r256") == WIDTH - 1 &&
                            value.bindings().get("r256") == sources.get(WIDTH - 1), "Truncated column");
            }
            check(b.reservedBytes() == 0 && b.peakBytes() <= limit, "Binding workspace leaked");
        }
    }

    private static void wideKey() {
        var compiler = graph();
        var additional = new LinkedHashSet<String>();
        for (int i = 0; i < 128; i++) additional.add("key" + i);
        var saved = compiler.countClosure("T", additional, EXCLUDED, budget(new AtomicBoolean()));
        var b = budget(new AtomicBoolean());
        b.compilationCharge(b.remainingCompilationWork());
        try (var cursor = new CountClosureCompilation<>(compiler, "T", additional, EXCLUDED, b, Set.of())) {
            int visits = 0;
            while (true) {
                long before = b.serviceTicks();
                boolean done = CountFrontierChecks.visit(b, 1, cursor::step);
                check(b.serviceTicks() - before <= PlanningBudget.WORK_SCALE, "Unsplit cache lookup");
                visits++;
                if (done) break;
            }
            check(cursor.result() == saved && visits > 1 && b.peakBytes() == 0 && b.searchWork() == 0, "Key missed");
        }
    }

    private static void check(boolean ok, String message) { if (!ok) throw new AssertionError(message); }
}
