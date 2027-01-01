// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.cgse.core.CapturedRecipe.*;

public final class CapturedFixedBindingTest {
    private static final int SIZE = 48;

    private static CapturedCatalog<String> catalog(String raw) {
        var entries = new ArrayList<CapturedCatalog.Entry<String>>();
        for (int i = 0; i < SIZE; i++) {
            var ingredient = i == 0 ? raw : "part" + (i - 1);
            var inputs = new ArrayList<Input<String>>();
            inputs.add(new Input<>(1, List.of(item(ingredient))));
            if (i == SIZE / 2) inputs.add(new Input<>(1, List.of(item("a"), item("b"))));
            var id = "id" + i;
            var recipe = new CapturedRecipe<>(inputs, List.of(new Amount<>("part" + i, 1)), true, false);
            entries.add(new CapturedCatalog.Entry<>(id, id, recipe));
        }
        return new CapturedCatalog<>(entries);
    }

    private static Candidate<String> item(String name) {
        return new Candidate<>(new Amount<>(name, 1), null, false);
    }

    private static long solve(CapturedCatalog<String> catalog, String raw, String choice, int count, long cache) {
        var b = new PlanningBudget(0, 100_000, 100_000, cache, 8L << 20, () -> false, System::nanoTime);
        var stock = Map.of(raw, (long) count, choice, (long) count);
        try (var work = catalog.begin("part" + (SIZE - 1), count, stock, Set.of(), Map.of(), false, true, b)) {
            while (!work.step()) {}
            var result = work.result();
            var plan = result.plan();
            check(plan.status().executable() && plan.initial().equals(stock), "borrowed a stale choice or captured input");
            PlanVerifier.verify(plan);
            PlanVerifier.verifyRuntimeInventory(plan);
            var scopes = result.coverage().domains();
            check(scopes.size() == SIZE, "missing reachable source");
            for (var scope : scopes) if (scope.total().equals(BigInteger.ONE))
                check(scope.expanded().equals(BigInteger.ONE), "lost singleton ordinal coverage");
        }
        check(b.reservedBytes() == 0 && b.cachePreparationWork() <= cache, "capture workspace or preparation leak");
        return b.compilationWork();
    }

    public static void main(String[] args) throws Exception {
        var shared = catalog("raw");
        solve(shared, "raw", "a", 1, 8192);
        solve(shared, "raw", "b", 2, 0);
        check(shared.retainedCacheBytes() == 0, "cache credit ignored");
        solve(shared, "raw", "a", 3, 1);
        var index = shared.producerIndexMetrics();
        check(index.estimatedBytes() > 0 && shared.retainedCacheBytes() == index.estimatedBytes(),
                "binding retained without credit");
        long cold = solve(shared, "raw", "a", 3, 8192);
        long bytes = shared.retainedCacheBytes();
        check(bytes > index.estimatedBytes() && bytes <= index.maximumBytes(), "binding accounting");
        check(solve(shared, "raw", "a", 3, 0) < cold, "recompiled singleton graph");
        var replacement = catalog("other");
        solve(replacement, "other", "a", 3, 8192);
        var jobs = new ArrayList<Future<?>>();
        var executor = Executors.newFixedThreadPool(2);
        try {
            for (int i = 1; i <= 24; i++) {
                int count = i;
                jobs.add(executor.submit(() -> {
                    String choice = count % 2 == 0 ? "a" : "b";
                    solve(shared, "raw", choice, count, 8192);
                    solve(replacement, "other", choice, count, 8192);
                }));
            }
            for (var job : jobs) job.get();
        } finally {
            executor.shutdownNow();
        }
        check(shared.retainedCacheBytes() == bytes, "grew on new stock");
        check(replacement.retainedCacheBytes() == bytes, "lost or double-counted concurrent bindings");
        System.out.println("Reused physical singletons with changing quantities, stock and captures");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
