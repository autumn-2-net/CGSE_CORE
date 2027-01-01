// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/** An old host handle is optional. An expired key must not block a fresh order. */
public final class RequestReuseCacheTest {
    private static final int WIDTH = 4096;

    private static final class Key {
        final int id;
        int accesses, sourceProbes;
        RuntimeException expired;
        Key(int id) { this.id = id; }
        @Override public int hashCode() {
            accesses++;
            if (expired != null) throw expired;
            return id;
        }
        @Override public boolean equals(Object other) {
            if (other instanceof Key k && k.id >= WIDTH) sourceProbes++;
            return other instanceof Key k && id == k.id;
        }
    }

    private static final Key INPUT = new Key(-2), TARGET = new Key(-1);

    private static RequestPlanningWork<Key> order(Key last, PlanningBudget b) {
        var r = new GraphRecipe<>("make", "make", List.of(new GraphRecipe.Slot<>(INPUT, 1)), Map.of(TARGET, 1L));
        var external = new LinkedHashSet<Key>();
        external.add(TARGET);
        for (int i = 0; i < WIDTH - 1; i++) external.add(new Key(i));
        external.add(last);
        return new RequestPlanningWork<>(new GraphCompiler<>(List.of(r)), TARGET, 1L, Map.of(INPUT, 1L), external,
                null, false, false, "DEFAULT", new CatalystPolicy(1, 0), false, false, b, () -> false, null);
    }

    private static void check(boolean valid, String message) {
        if (!valid) throw new AssertionError(message);
    }

    private static void verified(GraphPlan<Key> p) {
        check(p.status().executable() && p.patternTimes().containsKey("make"), "Lost the physical order " + p.status());
        PlanVerifier.verify(p);
        PlanVerifier.verifyRuntimeInventory(p);
    }

    private static PlanningBudget budget(long search, long compile) {
        return new PlanningBudget(0, search, compile, 0, 8L << 20, () -> false, System::nanoTime);
    }

    private static void configureCapture() {
        var entries = new ArrayList<CapturedCatalog.Entry<Key>>();
        for (int i = 0; i < WIDTH; i++) {
            var item = new CapturedRecipe.Amount<>(new Key(i + WIDTH), 1);
            var recipe = new CapturedRecipe<Key>(List.of(), List.of(item), false, false);
            entries.add(new CapturedCatalog.Entry<>("make" + i, "make", recipe));
        }
        var catalog = new CapturedCatalog<>(entries);
        int before = TARGET.sourceProbes;
        var b = budget(1, 1);
        var request = new RequestPlanningWork<>(null, catalog, TARGET, 1L, Map.of(), Set.of(),
                null, false, true, "DEFAULT", CatalystPolicy.MINIMAL, false, false, b, () -> false, null);
        try {
            request.capturedCatalog(catalog);
            check(TARGET.sourceProbes == before && b.nodes() == 0,
                    "Configuration rescanned all captured providers before scheduled indexing");
        } finally { request.close(); }
    }

    public static void main(String[] args) throws Exception {
        configureCapture();
        var cold = budget(1_000_000, 1_000_000);
        var last = new Key(WIDTH - 1);
        var request = order(last, cold);
        verified(PlanRetention.solve(request, cold));
        var handle = request.reuseCandidate();
        check(handle != null, "No transferable plan");

        for (String mode : List.of("changed", "expired", "hit", "cancel")) {
            int before = last.accesses;
            var checks = new AtomicInteger();
            boolean miss = mode.equals("changed") || mode.equals("expired");
            var b = new PlanningBudget(0, miss ? cold.searchWork() : 1_000_000L,
                    miss ? cold.compilationWork() : 1_000_000L, 0, 8L << 20,
                    () -> { checks.incrementAndGet(); return false; }, System::nanoTime);
            if (mode.equals("expired")) last.expired = new IllegalStateException("expired key");
            if (mode.equals("cancel")) last.expired = new CompletionException(new CancellationException("cancel"));
            var trial = order(new Key(mode.equals("changed") ? WIDTH : WIDTH - 1), b).reuseCandidate(handle);
            check(last.accesses == before && checks.get() == 0, "Configuration traversed a retained scope");
            trial.graphMode(GraphMode.FULL);
            try {
                long mark = b.serviceTicks();
                check(!CountFrontierChecks.visit(b, 1, () -> trial.advance(null)), "Whole scope on first visit");
                check(last.accesses == before && b.serviceTicks() > mark && b.nodes() == 0,
                        "Old scope used an order ledger or escaped the turn");
                if (mode.equals("cancel")) {
                    try { PlanRetention.solve(trial, b); throw new AssertionError("Cancelled handle fell through"); }
                    catch (CancellationException expected) {}
                } else if (mode.equals("hit")) {
                    try (var scheduler = new PlanningScheduler(2, 4, 7, 2_000_000)) {
                        verified(scheduler.submit(trial, b).get(15, TimeUnit.SECONDS));
                    }
                    check(b.diagnostics().contains("accepted; recipes=") && b.searchWork() > 0,
                            "Did not verify the retained physical word");
                } else {
                    verified(PlanRetention.solve(trial, b));
                    check(b.searchWork() == cold.searchWork() && b.compilationWork() == cold.compilationWork(),
                            "A failed lookup changed the cold search");
                }
                check(b.cacheAccessWork() >= PlanningBudget.units((long) WIDTH * PlanningBudget.Operation.SCAN.ticks) && b.cachePreparationWork() == 0,
                        "Missing independent read cost");
            } finally { last.expired = null; trial.close(); }
            check(b.reservedBytes() == 0, "Scope retained a reservation");
            System.out.println(mode + " cache=" + b.cacheAccessWork() + " search=" + b.searchWork() +
                    " compile=" + b.compilationWork());
        }
    }
}
