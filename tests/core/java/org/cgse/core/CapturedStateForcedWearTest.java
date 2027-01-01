// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/** Already stocked targets do not excuse fresh production. Long manufacture /
 * wear witnesses must finish the same local trial without redundant counting. */
public final class CapturedStateForcedWearTest {
    private static int checks, positives;
    private static long maxWork, maxBytes;

    public static void main(String[] args) throws Exception {
        for (int n : new int[]{7, 15, 31, 47, 63}) for (long q : new long[]{2, 3, 16}) for (int order = 0; order < 12; order++)
            for (boolean force : n >= 47 ? List.of(false, true) : List.of(true)) {
            var f = fixture(n, q, order, force); CapturedStateMatchingCostsTest.oracle(f); var budget = budget(); GraphPlan<String> plan;
            try (var work = new CapturedCatalog<>(f.entries()).begin("product", f.amount(), f.stock(), Set.of(), Map.of(), false, force, budget)) {
                while (!work.step()) {} plan = work.result().plan();
                check(plan.status().executable() && !work.result().coverage().complete(), "Lost forced wear n=" + n + "; q=" + q + "; order=" + order + "; " + budget.diagnostics());
            }
            CapturedStateMatchingCostsTest.verify(plan, f, Map.of());
            if ((n == 31 || n == 47 || n == 63) && q == 3 && order == 0 && force) CapturedStateMatchingCostsTest.runtime(plan, f.amount());
            PlanningCostTraceTest.conserved(budget);
            check(budget.reservedBytes() == 0 && budget.searchWork() < 600_000 && budget.peakBytes() < (48L << 20), "Forced proof leaked / inflated work");
            maxWork = Math.max(maxWork, budget.searchWork()); maxBytes = Math.max(maxBytes, budget.peakBytes()); positives++;
        }
        completionHandoff();
        System.out.println("CapturedStateForcedWearTest: positives=" + positives + "; assertions=" + checks + "; max_work=" + maxWork +
                "; max_bytes=" + maxBytes + "; longer_known_feasible=72/72; completion_handoffs=3");
    }

    static CapturedStateMatchingCostsTest.Fixture fixture(int n, long q, int order, boolean force) {
        var base = CapturedStateManufacturingSupportTest.fixture(n, 2, q, order);
        var stock = new LinkedHashMap<>(base.stock()); if (force) stock.put("product", base.amount());
        return new CapturedStateMatchingCostsTest.Fixture(base.entries(), stock, base.n(), base.mode(), base.cohort(), base.amount(), base.manufactured());
    }

    /** Measure a real verified handoff, then transfer a live cursor to another
     * thread after unrelated request work. Exact completion, one less unit,
     * and cancellation must remain distinguishable without stage-name probes. */
    private static void completionHandoff() throws Exception {
        var f = fixture(63, 3, 0, true);
        var baseline = budget();
        int visits = 0, finalPaidVisit = -1;
        try (var work = new CapturedStatePlanning<>(f.entries(), "product", f.amount(), f.stock(), Set.of(), Map.of(), false, true, baseline)) {
            while (true) {
                long before = baseline.searchWork();
                boolean done = work.step();
                if (before != baseline.searchWork()) finalPaidVisit = visits;
                if (done) break;
                visits++;
            }
            check(work.result() != null && work.result().status().executable(), "Missing manufacture witness");
            CapturedStateMatchingCostsTest.verify(work.result(), f, Map.of());
        }
        check(baseline.reservedBytes() == 0 && finalPaidVisit > 0 && baseline.searchWork() > 0, "Invalid completion reference");
        var worker = java.util.concurrent.Executors.newSingleThreadExecutor();
        final long cap = 40_000_000;
        try {
            for (int ending = 0; ending < 3; ending++) {
                var cancelled = new AtomicBoolean();
                var b = new PlanningBudget(0, cap,
                        40_000_000, 8192, 64L << 20, cancelled::get, System::nanoTime);
                b.enableMetrics();
                try (var work = new CapturedStatePlanning<>(f.entries(), "product", f.amount(), f.stock(), Set.of(), Map.of(), false, true, b)) {
                    for (int i = 0; i < (ending == 2 ? visits : finalPaidVisit); i++)
                        check(!work.step() && work.result() == null, "Published before final validation");
                    long sibling = cap - baseline.searchWork() + (ending == 1 ? 1 : 0);
                    b.charge(sibling);
                    if (ending == 2) cancelled.set(true);
                    try {
                        worker.submit(() -> { while (!work.step()) {} }).get();
                        check(ending == 0 && work.result() != null && work.result().status().executable(), "Completion escaped or missed request boundary");
                        check(b.searchWork() == sibling + baseline.searchWork() && b.compilationWork() == baseline.compilationWork(),
                                "Handoff changed paid work");
                        CapturedStateMatchingCostsTest.verify(work.result(), f, Map.of());
                    } catch (java.util.concurrent.ExecutionException wrapped) {
                        var cause = wrapped.getCause();
                        if (ending == 1 && cause instanceof PlanningBudget.Exhausted failure) {
                            check(failure.limit() == PlanningStatus.Stop.SEARCH_LIMIT && b.workRejected(),
                                    "One-unit shortage escaped search limit");
                        } else if (ending != 2 || !(cause instanceof java.util.concurrent.CancellationException)) throw wrapped;
                        check(work.result() == null, "Interrupted verification released an incomplete plan");
                    }
                }
                check(b.reservedBytes() == 0, "Completion handoff leaked");
                PlanningCostTraceTest.conserved(b);
            }
        } finally { worker.shutdownNow(); }
    }

    private static PlanningBudget budget() {
        var budget = new PlanningBudget(0, 40_000_000, 64L << 20, () -> false, System::nanoTime);
        budget.enableMetrics();
        return budget;
    }
    private static void check(boolean value, String message) { checks++; if (!value) throw new AssertionError(message); }
}
