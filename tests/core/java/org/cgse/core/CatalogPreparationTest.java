// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;

public final class CatalogPreparationTest {
    private static PlanningBudget budget(long optional) {
        return new PlanningBudget(0, 1, 1, optional, 32L << 20, () -> false, System::nanoTime);
    }

    private static void check(boolean valid, String detail) {
        if (!valid) throw new AssertionError(detail);
    }

    private static <K> GraphCatalogIndex<K> prepare(GraphCompiler<K> c, PlanningBudget account) {
        try (var builder = GraphCatalogIndex.Builder.start(c, account)) {
            if (builder == null) return null;
            while (!builder.prepare()) {}
            return builder.result();
        } finally {
            check(account.nodes() == 0 && account.reservedBytes() == 0, "index used an order resource");
        }
    }

    private static void wide() {
        var ports = new ArrayList<GraphRecipe.Slot<Integer>>();
        var returns = new LinkedHashMap<Integer, Long>();
        for (int i = 1; i <= 4096; i++) {
            ports.add(new GraphRecipe.Slot<>(i, Long.MAX_VALUE));
            returns.put(i, Long.MAX_VALUE);
        }
        returns.put(0, 1L);
        var recipe = new GraphRecipe<>("return", "return", ports, returns);
        var c = new GraphCompiler<>(List.of(recipe));
        c.catalogIndex();
        c.catalogIndex();

        var shortRun = budget(2048);
        check(prepare(c, shortRun) == null && shortRun.cachePreparationWork() > 0, "partial index published");
        var repeat = budget(2048);
        check(prepare(c, repeat) == null && repeat.cachePreparationWork() == 0, "repeated unaffordable prefix");
        var full = budget(50_000);
        try (var builder = GraphCatalogIndex.Builder.start(c, full)) {
            check(builder != null, "larger request incorrectly excluded");
            boolean done;
            do {
                long before = full.cachePreparationWork();
                done = CountFrontierChecks.visit(full, 1, builder::prepare);
                // A turn can include the last fractional port of the prior
                // unit and a new material visit. It cannot absorb a full row.
                check(full.cachePreparationWork() - before <= 2, "single turn swallowed a catalog");
            } while (!done);
            var index = builder.result();
            var row = index.ports(recipe);
            check(Arrays.equals(row.changed(), new int[]{index.resourceId(0)})
                    && Arrays.equals(row.changes(), new BigInteger[]{BigInteger.ONE}), "lost exact cancellation");
            check(index == c.catalogIndex(), "unpublished index");
        }
        check(full.nodes() == 0 && full.reservedBytes() == 0, "preparation charged the order");
    }

    private static final class Key {
        final int id;
        RuntimeException failure;
        Key(int id) { this.id = id; }
        @Override public int hashCode() {
            if (failure != null) throw failure;
            return id;
        }
    }

    private static void unrelated() {
        for (var fault : List.of(new IllegalStateException("stale supplier"),
                new CompletionException(new CancellationException()),
                new IllegalArgumentException(new PlanningBudget.Exhausted(PlanningBudget.Limit.TIMEOUT)))) {
            var expired = new Key(10);
            var goal = new Key(1);
            var valid = new GraphRecipe<>("make", "make", List.of(new GraphRecipe.Slot<>(new Key(2), 1)), Map.of(goal, 1L));
            var other = new GraphRecipe<>("unrelated", "unrelated", List.of(new GraphRecipe.Slot<>(expired, 1)), Map.of(new Key(3), 1L));
            var c = new GraphCompiler<>(List.of(valid, other));
            c.catalogIndex();
            expired.failure = fault;
            var account = new PlanningBudget(0, 1, 1024, 1024, 1L << 20, () -> false, System::nanoTime);
            try {
                var graph = c.compile(goal, Map.of(), Set.of(), account);
                check(fault instanceof IllegalStateException && graph.selected().get(goal) == valid, "stop became a miss");
                check(account.diagnostics().contains("declined_cache_write"), "did not reach the stale writer");
            } catch (CancellationException stop) {
                check(stop == fault.getCause(), "wrong cancellation");
            } catch (PlanningBudget.Exhausted stop) {
                check(stop == fault.getCause(), "wrong limit");
            } finally {
                expired.failure = null;
            }
            check(account.reservedBytes() == 0 && c.catalogIndex() == null, "partial index retained");
            check(prepare(c, budget(1024)) != null, "abandoned lease did not reopen");
        }
    }

    public static void main(String[] args) {
        wide();
        unrelated();
    }
}
