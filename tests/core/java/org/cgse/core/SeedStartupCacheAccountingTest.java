// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicBoolean;

/** A completed startup index can shorten a check, never change its inventory or charge for a handoff. */
public final class SeedStartupCacheAccountingTest {
    private static final GraphRecipe<String> MAKE = recipe("make", "R", "T");
    private static final GraphRecipe<String> USE = recipe("use", "T", "U");
    private static final Map<String, Long> RAW = Map.of("R", 1L);

    private static GraphRecipe<String> recipe(String id, String input, String output) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(input, 1)), Map.of(output, 1L));
    }

    private static GraphCompiler<String> graph() {
        var rules = new ArrayList<>(List.of(MAKE, USE));
        for (int i = 0; i < 256; i++) rules.add(recipe("x" + i, "raw" + i, "key" + i));
        return new GraphCompiler<>(rules);
    }

    private static void check(boolean ok, String reason) {
        if (!ok) throw new AssertionError(reason);
    }

    private static PlanningBudget budget(long limit, long writes) {
        return new PlanningBudget(0, limit, 1_000_000, writes, 64L << 20, () -> false, System::nanoTime);
    }

    private static void guard(GraphCompiler<String> c, PlanningBudget b, boolean use) {
        var rule = use ? USE : MAKE;
        try (var guard = new SeedStartupGuard<>(c.verificationCatalog(), SequenceSummary.recipe(rule),
                use ? Map.of("T", 1L) : RAW, Map.of(), Set.of(), use ? "U" : "T", 1L, b)) {
            while (!guard.step()) {}
            check(guard.lost().isEmpty(), "invented startup loan");
        } finally { check(b.reservedBytes() == 0, "startup reservation leak"); }
    }

    private static long replay(GraphCompiler<String> c, long limit, boolean accepted) {
        var plan = new GraphPlan<>("T", 1, true, new PlanStep.Batch("make", 1), Map.of("make", MAKE),
                RAW, Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        PlanVerifier.verify(plan);
        PlanVerifier.verifyRuntimeInventory(plan);
        var b = budget(limit, 0);
        try (var candidate = new PlanReuseVerification<>(plan, c, "T", 1, RAW, Set.of(), Map.of(),
                true, false, b, System.nanoTime())) {
            while (!candidate.step()) {}
            check(accepted && candidate.result() != null, "invalid replay boundary");
            PlanVerifier.verify(candidate.result());
            PlanVerifier.verifyRuntimeInventory(candidate.result());
            return b.searchWork();
        } catch (PlanningBudget.Exhausted exhausted) {
            if (accepted || exhausted.limit() != PlanningBudget.Limit.SEARCH_LIMIT) throw exhausted;
            return 0;
        } finally { check(b.reservedBytes() == 0, "replay leak"); }
    }

    private static void handoff() {
        var c = graph();
        long cut = replay(c, 10_000, true);
        var cold = budget(10_000, 0);
        guard(c, cold, false);
        var writer = budget(10_000, 1);
        guard(c, writer, true);
        var warm = budget(cold.searchWork(), 0);
        guard(c, warm, false);
        check(replay(c, cut, true) == cut, "index added a replay step");
        replay(c, cut - 1, false);
        check(warm.searchWork() == cold.searchWork() && warm.compilationWork() == 0 &&
                warm.cacheAccessWork() > 0 && warm.cachePreparationWork() == 0, "borrow used the wrong account");
        // A terminal-only word can finish before consulting a scoped
        // table. Exercise a spent producer from the retained support too.
        var borrowed = budget(writer.searchWork(), 0);
        long hits = c.cacheMetrics().caches().get("startup_index").hits();
        guard(c, borrowed, true);
        var cache = c.cacheMetrics().caches().get("startup_index");
        check(cache.hits() > hits && borrowed.searchWork() < writer.searchWork(),
                "a covered material failed to borrow the published basis");
        check(cache.entries() == 1 && cache.hits() > 0 && cache.misses() > 0 && writer.cachePreparationWork() == 1,
                "missing publication or access metrics");
        System.out.println("Startup search " + warm.searchWork() + ", replay cut " + cut);
    }

    private static void disabled() {
        var c = graph();
        var noWrites = budget(10_000, 0);
        guard(c, noWrites, true);
        check(c.cacheMetrics().caches().get("startup_index").entries() == 0, "published with no preparation allowance");
        var writer = budget(10_000, 8192);
        guard(c, writer, true);
        var cold = budget(10_000, 8192).disableAlgorithms(Set.of("startup_index"));
        guard(c, cold, true);
        var reader = budget(10_000, 0);
        guard(c, reader, true);
        check(cold.cacheManagementWork() == 0 && cold.searchWork() == writer.searchWork() &&
                noWrites.searchWork() == writer.searchWork(), "private index construction changed accounts");
        check(reader.searchWork() > 0 && reader.searchWork() < cold.searchWork() &&
                reader.cacheAccessWork() > 0, "cached stock decision or lost donor");
    }

    private static void failure(boolean cancel) {
        var armed = new AtomicBoolean();
        var b = new PlanningBudget(1, 10_000, 64L << 20, () -> false, () -> {
            if (armed.getAndSet(false)) {
                if (cancel) throw new CompletionException(new CancellationException());
                throw new IllegalStateException("optional index lookup");
            }
            return 1L;
        });
        var c = graph();
        guard(c, budget(10_000, 8192), true);
        b.start();
        armed.set(true);
        try {
            guard(c, b, false);
            check(!cancel && b.diagnostics().contains("declined_cache_read"), "lookup failure swallowed a stop");
        } catch (CancellationException stopped) {
            if (!cancel) throw stopped;
        }
        check(!armed.get(), "missing fault injection");
    }

    public static void main(String[] args) {
        handoff();
        disabled();
        failure(false);
        failure(true);
    }
}
