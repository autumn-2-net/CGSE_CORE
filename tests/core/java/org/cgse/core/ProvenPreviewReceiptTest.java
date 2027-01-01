// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;

/** A no-stock proof and a verified execution against a specific refill are compatible. */
public final class ProvenPreviewReceiptTest {
    private static final long WORK = 2_000_000, MEMORY = 32L << 20;

    private static GraphCompiler<String> chain(boolean depth) {
        var source = new GraphRecipe<>("r", "r", List.of(new GraphRecipe.Slot<>("ore", 3)), Map.of(depth ? "x" : "g", 1L));
        var step = new GraphRecipe<>("s", "s", List.of(new GraphRecipe.Slot<>("x", 1)), Map.of("g", 1L));
        var other = new GraphRecipe<>("a", "a", List.of(new GraphRecipe.Slot<>("alt", 17)), Map.of("g", 1L));
        return new GraphCompiler<>(depth ? List.of(step, source, other) : List.of(source, other));
    }

    private static final Map<String, Long> STOCK = Map.of("ore", 1L);

    private static void verifyBill(GraphPlan<String> plan) {
        if (!plan.missingExact().equals(Map.of("ore", BigInteger.valueOf(5))) ||
                !plan.initialExact().equals(Map.of("ore", BigInteger.valueOf(6))) ||
                plan.status().executable())
            throw new AssertionError("Lost paid bill: " + plan.status() + " " + plan.missingExact());
        AnytimeCaptureChecks.replay(plan, STOCK, "g", 2);
    }

    private static void verify(GraphPlan<String> plan, boolean bounded, boolean expectBoth) {
        verifyBill(plan);
        if (plan.status().conditionalPreview() != bounded || !bounded && plan.status().plan() != PlanningStatus.Plan.REFILL)
            throw new AssertionError("Wrong proof domain " + plan.status());
        // The original-stock proof and the second verified word can arrive in either order.
        // No other binding in this graph can execute for either bill.
        var bills = new HashSet<Map<String, BigInteger>>();
        bills.add(plan.missingExact());
        for (var other : plan.alternatives()) {
            if (!bills.add(other.missingExact()) || other.status().conditionalPreview() != bounded)
                throw new AssertionError("Duplicated or incorrectly scoped alternative " + other.missingExact());
            AnytimeCaptureChecks.replay(other, STOCK, "g", 2);
        }
        if (expectBoth && !bills.contains(Map.of("alt", BigInteger.valueOf(34))))
            throw new AssertionError("Lost alternative " + bills);
    }

    // The graph has no payable first batch with one ore, no x and no alt.
    // A checked receipt for buying five ore proves the conditional execution
    // independently of the owner's conclusion about the original inventory.
    private static void checkpoint(PlanningSnapshot<String> point, boolean depth, boolean bounded) {
        if (bounded && point.status().originalInfeasible() || point.plan() == null || point.receipt() == null ||
                !point.receipt().matches(point.plan()))
            throw new AssertionError("Missing or incorrectly scoped receipt");
        verifyBill(point.plan());
        var target = CapturedProof.fixedTarget(chain(depth), "g", 2, STOCK, Set.of(), Map.of(),
                false, true, GraphMode.FULL, !bounded, WORK, MEMORY);
        var checked = CapturedProof.verifyAgainst(point.receipt().certificate(WORK, MEMORY), target, WORK, MEMORY);
        if (!checked.anchored() || checked.coverage() != CountProof.Verdict.VERIFIED ||
                checked.conditional() != CountProof.Verdict.VERIFIED || checked.witnessPresent() ||
                checked.evidence() != CountProof.Verdict.VERIFIED || bounded && !checked.checked().isEmpty())
            throw new AssertionError("Conditional execution did not replay " + checked);
    }

    private static long direct(String mode, long allowance) {
        var now = new AtomicLong();
        boolean depth = mode.contains("Chain");
        var b = new PlanningBudget(1, allowance, WORK, 0, MEMORY, () -> false, now::get);
        var gp = new GraphPlanningWork<>(chain(depth), "g", 2, STOCK, false, true, b)
                .catalysts(CatalystPolicy.MINIMAL);
        try {
            while (!gp.originalProofComplete()) if (gp.step()) throw new AssertionError("no checkpoint");
            long proofWork = b.searchWork();
            if (!gp.latest().status().originalInfeasible()) throw new AssertionError("unpublished inventory proof");
            if (mode.endsWith("Both")) {
                while (gp.latest().plan().alternatives().isEmpty())
                    if (gp.step() && gp.latest().plan().alternatives().isEmpty())
                        throw new AssertionError("No second receipt");
            }
            boolean both = !gp.latest().plan().alternatives().isEmpty();
            checkpoint(gp.latest(), depth, false);
            if (mode.startsWith("cancel")) {
                b.cancel();
                try { gp.limited(new PlanningBudget.Exhausted(PlanningStatus.Stop.SEARCH_LIMIT)); }
                catch (CancellationException ok) { return proofWork; }
                throw new AssertionError("masked cancellation");
            }
            if (mode.startsWith("memory")) gp.limited(new PlanningBudget.Exhausted(PlanningStatus.Stop.MEMORY_LIMIT));
            else {
                if (mode.startsWith("clock")) now.set(2_000_000);
                while (!gp.step()) {}
                if (mode.startsWith("work") && b.lastObservedLimit() != PlanningStatus.Stop.SEARCH_LIMIT ||
                        mode.startsWith("clock") && b.lastObservedLimit() != PlanningStatus.Stop.TIMEOUT)
                    throw new AssertionError("Expected a real cutoff, got " + b.lastObservedLimit());
            }
            var answer = gp.result();
            verify(answer, false, both || mode.startsWith("full"));
            if (!gp.originalProofComplete() || b.failureDetail().contains("MISSING_PREVIEW_UNAVAILABLE"))
                throw new AssertionError("proof and bill disagree");
            if (answer != gp.limited(new PlanningBudget.Exhausted(PlanningStatus.Stop.GRAPH_LIMIT)))
                throw new AssertionError("late overwrite");
            return proofWork;
        } finally {
            gp.close();
            if (b.reservedBytes() != 0) throw new AssertionError("leak");
        }
    }

    private static long throughRequest(boolean bounded, long proofTicks) throws Exception {
        var b = new PlanningBudget(0, WORK, WORK, 0, MEMORY, () -> false, System::nanoTime);
        var rq = new RequestPlanningWork<>(chain(true), "g", 2, STOCK, Set.of(), null, false, false, "DEFAULT",
                CatalystPolicy.MINIMAL, true, bounded, b, () -> false, ignored -> {});
        try (var scheduler = new PlanningScheduler(1, 2, 1, 1000000)) {
            var test = new PlanningScheduler.Work<GraphPlan<String>>() {
                long paid;
                PlanningSnapshot<String> interrupted;

                public boolean advance(PlanningScheduler.Slice slice) {
                    if (rq.advance(slice)) throw new AssertionError("no proof checkpoint");
                    var point = rq.latest();
                    if (bounded && point.status().originalInfeasible()) throw new AssertionError("Leaked a restricted claim");
                    // Measure the successful proof event first, then interrupt
                    // full and restricted twins as soon as that work was paid.
                    // This includes proof settlement before owner publication.
                    if (proofTicks == 0 ? !point.status().originalInfeasible() : b.searchTicks() < proofTicks) return false;
                    interrupted = point;
                    paid = b.searchTicks();
                    long compile = b.compilationWork();
                    var result = rq.limited(new PlanningBudget.Exhausted(PlanningStatus.Stop.MEMORY_LIMIT));
                    if (paid != b.searchTicks() || compile != b.compilationWork())
                        throw new AssertionError("Publication consumed more solver work");
                    return result != null;
                }

                public GraphPlan<String> result() { return rq.result(); }
                public void close() { rq.close(); }
            };
            var answer = scheduler.submit(test, b).get(20, TimeUnit.SECONDS);
            checkpoint(test.interrupted, true, bounded);
            verify(answer, bounded, !test.interrupted.plan().alternatives().isEmpty());
            checkpoint(rq.latest(), true, bounded);
            var report = rq.attempts().primary();
            if (rq.attempts().fallback() != null || rq.latest().status().originalInfeasible() == bounded ||
                    report == null || report.status().originalInfeasible() == bounded ||
                    report.status().stop() != PlanningStatus.Stop.MEMORY_LIMIT ||
                    bounded && b.failureDetail().startsWith("PROVEN_INFEASIBLE:") || b.reservedBytes() != 0)
                throw new AssertionError("wrong proof scope " + rq.attempts() + " " + b.failureDetail());
            return test.paid;
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 0) args = "clock clockChain workChain work memory memoryChain memoryBoth memoryChainBoth cancel full fullChain request bounded".split(" ");
        long requestTicks = 0;
        for (String mode : args) {
            if (mode.startsWith("request") || mode.startsWith("bounded")) {
                if (requestTicks == 0) requestTicks = throughRequest(false, 0);
                throughRequest(mode.startsWith("bounded"), requestTicks);
            } else {
                // Set a real request limit at the measured proof cost.
                long limit = mode.startsWith("work") ? direct(mode.replace("work", "full"), WORK) : WORK;
                direct(mode, limit);
            }
        }
    }
}
