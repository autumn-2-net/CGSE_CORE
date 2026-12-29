// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.cgse.core.CapturedRecipeDomainTest.*;

/** Inject actual sibling limits against a live capture and its immutable receipts. */
public final class CapturedHandoffTest {

    public static void main(String[] args) {
        for (var limit : List.of(PlanningBudget.Limit.SEARCH_LIMIT, PlanningBudget.Limit.MEMORY_LIMIT, PlanningBudget.Limit.TIMEOUT)) {
            completedCanonicalProof(limit);
            incompleteSubset(limit);
            incompleteCapture(limit);
            unfinishedProof(limit);
            unprovedMissingPreview(limit);
            conditionalReceipt(limit);
            verifiedWitness(limit, false);
            verifiedWitness(limit, true);
        }
        restrictedAllocationProof();
        restrictedFlowFailure();
        cancellation(false, false);
        cancellation(true, false);
        cancellation(false, true);
        cancellation(true, true);
        System.out.println("CapturedHandoffTest passed");
    }

    private static void completedCanonicalProof(PlanningBudget.Limit limit) {
        // Both sources consume absent raw material. A paid conditional
        // delivery and the independent original shortage must survive together.
        for (boolean reverse : new boolean[]{false, true}) {
            var clock = new AtomicLong();
            var budget = timedBudget(clock);
            var entries = reverse ? List.of(entry("b", "raw-b"), entry("a", "raw-a")) :
                    List.of(entry("a", "raw-a"), entry("b", "raw-b"));
            var catalog = new CapturedCatalog<>(entries);
            try (var work = catalog.begin("out", 1, Map.of(), false, true, budget)) {
                awaitProof(work);
                var paid = work.latest().plan();
                check(paid != null && paid.missingExact().size() == 1 &&
                        paid.missingExact().containsValue(BigInteger.ONE) &&
                        Set.of("raw-a", "raw-b").containsAll(paid.missingExact().keySet()),
                        "no paid physical order at the shortage handoff");
                check(work.coverage().complete(), "canonical capture incomplete");
                var result = work.limited(exhaust(budget, clock, limit));
                check(work.originalProofComplete() && work.latest().originalInfeasible() &&
                        result.plan().result() == GraphPlan.Result.MISSING_INPUT,
                        "completed canonical proof lost at limit handoff: " + limit + "/" + result.plan().result());
                check(result.plan().missingExact().equals(paid.missingExact()) &&
                        result.plan().patternTimesExact().equals(paid.patternTimesExact()),
                        "completed refill missing at " + limit);
                var funded = result.plan().fundedForVerification();
                PlanVerifier.verify(funded);
                PlanVerifier.verifyRuntimeInventory(funded);
                check(work.limited(new PlanningBudget.Exhausted(limit)) == result, "completed result changed");
            }
            clean(budget, "canonical proof " + limit);
            // Changed stock and a new producer invalidate the old contradiction.
            var supplied = catalog.plan("out", 1, Map.of("raw-a", 1L), false, true, budget());
            check(supplied.plan().feasible(), "stock change inherited old proof");
            var changed = new ArrayList<>(entries);
            changed.add(entry("new-producer", "funded"));
            var expanded = new CapturedCatalog<>(changed).plan("out", 1, Map.of("funded", 1L), false, true, budget());
            check(expanded.plan().feasible(), "new producer inherited old proof");
        }
    }

    private static void incompleteSubset(PlanningBudget.Limit limit) {
        // Reproduce the historical omitted-candidate boundary explicitly.
        // The restricted child really has all 256 unfunded columns, while
        // the full 300-choice capture still has the funded final binding.
        var omitted = new ArrayList<CapturedCatalog.Entry<String>>();
        for (int i = 0; i < 256; i++) {
            var fixed = entry("r:" + i, "raw" + i);
            omitted.add(new CapturedCatalog.Entry<>(fixed.id(), "r", fixed.recipe()));
        }
        var stock = Map.of("raw299", 1L);
        var local = timedBudget(new AtomicLong());
        try (var completeSubset = new CapturedCatalog<>(omitted).begin("out", 1, stock, false, true, local)
                .conditionalPreviews(false)) {
            awaitProof(completeSubset);
            var blocked = completeSubset.limited(new PlanningBudget.Exhausted(limit));
            check(completeSubset.originalProofComplete() && blocked.plan().result() == GraphPlan.Result.INFEASIBLE,
                    "omitted source subset must have its own proof " + blocked.plan().result());
        }
        clean(local, "complete restricted domain");
        var catalog = new CapturedCatalog<>(omitted, false);
        var clock = new AtomicLong();
        var budget = timedBudget(clock);
        try (var work = catalog.begin("out", 1, stock, false, true, budget)) {
            lastLiveTurn(work, new CapturedCatalog<>(omitted, false), stock);
            check(!work.coverage().complete() && work.coverage().domains().size() == omitted.size() &&
                    work.coverage().domains().stream().allMatch(d -> d.expanded().equals(BigInteger.ONE) && d.additional().isEmpty()),
                    "test did not reach the fixed restricted capture");
            check(!work.latest().originalInfeasible() && work.latest().plan() == null, "local proof escaped");
            check(!budget.failureDetail().startsWith("PROVEN_INFEASIBLE"), "Limited sparse published a global failure detail");
            assertLimit(work.limited(exhaust(budget, clock, limit)), limit, "incomplete sparse");
        }
        clean(budget, "sparse");
        var complete = alternatives().plan("out", 1, stock, false, true, budget());
        check(complete.plan().feasible() && complete.plan().patternTimes().containsKey("r#299"), "omitted witness is not executable");
        PlanVerifier.verify(complete.plan());
    }

    private static void incompleteCapture(PlanningBudget.Limit limit) {
        for (boolean boundedRecipe : new boolean[]{false, true}) {
            var source = entry("r", "raw");
            if (boundedRecipe) source = new CapturedCatalog.Entry<>(source.id(), source.binding(),
                    new CapturedRecipe<>(source.recipe().inputs(), source.recipe().outputs(), true, true));
            var catalog = new CapturedCatalog<>(List.of(source), boundedRecipe);
            var clock = new AtomicLong();
            var budget = timedBudget(clock);
            try (var work = catalog.begin("out", 1, Map.of(), false, true, budget)) {
                var reference = new CapturedCatalog<>(List.of(source), boundedRecipe);
                lastLiveTurn(work, reference, Map.of());
                check(!work.coverage().complete(), "omitted providers/candidates considered complete");
                assertLimit(work.limited(exhaust(budget, clock, limit)), limit, "incomplete capture");
            }
            clean(budget, "capture");
        }
    }

    private static void unfinishedProof(PlanningBudget.Limit limit) {
        var clock = new AtomicLong();
        var budget = timedBudget(clock);
        try (var work = new CapturedCatalog<>(List.of(entry("r", "raw"))).begin("out", 1, Map.of(), false, true, budget)) {
            while (!work.coverage().complete()) check(!work.step(), "settled before full coverage");
            check(work.coverage().complete(), "unfinished test requires full coverage");
            check(!work.latest().originalInfeasible(), "proof unexpectedly completed");
            assertLimit(work.limited(exhaust(budget, clock, limit)), limit, "unfinished proof");
        }
        clean(budget, "unfinished");
    }

    private static void verifiedWitness(PlanningBudget.Limit limit, boolean sparse) {
        var catalog = sparse ? alternatives() : new CapturedCatalog<>(List.of(entry("r", "raw")));
        var stock = Map.of(sparse ? "raw0" : "raw", 1L);
        var clock = new AtomicLong();
        var budget = timedBudget(clock);
        try (var work = catalog.begin("out", 1, stock, false, true, budget)) {
            while (work.latest().plan() == null) {
                boolean done = work.step();
                check(!done || work.latest().plan() != null, "no verified delivery");
            }
            var paid = work.latest().plan();
            if (!sparse) check(paid.result() == GraphPlan.Result.FEASIBLE, "expected settled fixed delivery");
            check(paid != null && paid.feasible(), "child did not verify its witness");
            var result = work.limited(exhaust(budget, clock, limit));
            check(result.plan().result() == (sparse ? GraphPlan.Result.FEASIBLE_NOT_PROVEN_OPTIMAL : paid.result()),
                    "wrong scope on completed witness");
            check(Objects.equals(result.plan().seedOptimality(), sparse ? null : paid.seedOptimality()),
                    "wrong seed proof scope");
            check(result.plan().patternTimesExact().equals(paid.patternTimesExact()), "changed recipe counts");
            check(result.coverage().complete() != sparse, "witness scope changed");
            if (sparse) {
                var scope = result.coverage().domains().get(0);
                check(scope.total().equals(BigInteger.valueOf(300)) && scope.expanded().signum() == 0 &&
                        scope.additional().equals(List.of(BigInteger.ZERO)) &&
                        result.plan().patternTimesExact().equals(Map.of("r#0", BigInteger.ONE)), "lost paid sparse ordinal");
            }
            PlanVerifier.verify(result.plan());
            PlanVerifier.verifyRuntimeInventory(result.plan());
            check(result.plan().initial().equals(stock), "witness inventory changed during handoff");
            budget.cancel();
            check(work.limited(new PlanningBudget.Exhausted(limit)) == result, "cancellation revoked a settled receipt");
            work.close();
            check(work.result() == result, "closing lost published witness");
        }
        clean(budget, "witness " + limit);
    }

    private static void unprovedMissingPreview(PlanningBudget.Limit limit) {
        var clock = new AtomicLong();
        var b = timedBudget(clock);
        var control = timedBudget(new AtomicLong());
        var rows = List.of(entry("a", "raw-a"), entry("b", "raw-b"));
        try (var work = new CapturedCatalog<>(rows).begin("out", 1, Map.of(), false, true, b);
             var replica = new CapturedCatalog<>(rows).begin("out", 1, Map.of(), false, true, control)) {
            while (true) {
                boolean done = replica.step();
                if (replica.latest().plan() != null) break;
                check(!done && !work.step(), "no proposal before settlement");
            }
            check(work.latest().plan() == null && !work.latest().originalInfeasible(), "not a pre-receipt prefix");
            assertLimit(work.limited(exhaust(b, clock, limit)), limit, "unverified proposal");
        }
        clean(control, "proposal control");
        clean(b, "unverified proposal");
    }

    private static void conditionalReceipt(PlanningBudget.Limit limit) {
        var clock = new AtomicLong();
        var budget = timedBudget(clock);
        try (var work = new CapturedCatalog<>(List.of(entry("a", "raw-a"), entry("b", "raw-b")))
                .begin("out", 1, Map.of(), false, true, budget)) {
            while (work.latest().plan() == null) check(!work.step(), "no early receipt");
            var candidate = work.latest().plan();
            check(!candidate.feasible() && !candidate.missingExact().isEmpty(), "not a paid conditional proposal");
            check(!work.latest().originalInfeasible(), "missing candidate already has full proof");
            var result = work.limited(exhaust(budget, clock, limit));
            check(!work.originalProofComplete() && !work.latest().originalInfeasible(), "receipt proved a shortage");
            check(result.plan().result() == GraphPlan.Result.INCOMPLETE_MODEL &&
                    result.plan().missingExact().equals(candidate.missingExact()), "lost the paid conditional proposal");
            var funded = result.plan().fundedForVerification();
            PlanVerifier.verify(funded);
            PlanVerifier.verifyRuntimeInventory(funded);
        }
        clean(budget, "unproved missing candidate");
    }

    private static void restrictedAllocationProof() {
        var clock = new AtomicLong();
        var budget = timedBudget(clock);
        var stock = Map.of("raw299", 1L);
        // Returning the only raw299 forbids the apparently funded variant. Stop the
        // live support before the last proof compilation debit of a cold replica.
        long prefix = -1;
        var sample = timedBudget(new AtomicLong());
        try (var reference = alternatives().begin("out", 1, stock, Set.of(), stock, false, true, sample)
                .conditionalPreviews(false)) {
            boolean done;
            do {
                long before = sample.compilationWork();
                done = reference.step();
                if (sample.compilationWork() > before) prefix = before;
            } while (!done);
            check(reference.result().plan().result() == GraphPlan.Result.INFEASIBLE &&
                    reference.latest().originalInfeasible(), "missing full allocation proof");
        }
        clean(sample, "support control");
        try (var work = alternatives().begin("out", 1, stock, Set.of(), stock, false, true, budget)
                .conditionalPreviews(false)) {
            check(prefix > 0, "allocation control had no live prefix");
            while (budget.compilationWork() < prefix) check(!work.step(), "allocation already settled");
            check(!work.coverage().complete() && !work.latest().originalInfeasible(), "unexpected support scope");
            assertLimit(work.limited(exhaust(budget, clock, PlanningBudget.Limit.SEARCH_LIMIT)), PlanningBudget.Limit.SEARCH_LIMIT,
                    "allocation support");
        }
        clean(budget, "allocation support");
    }

    private static void restrictedFlowFailure() {
        var main = new CapturedRecipe<>(List.of(input("raw", 300, 1)), List.of(new CapturedRecipe.Amount<>("out", 1)), true, false);
        var seed = new CapturedRecipe.Candidate<>(new CapturedRecipe.Amount<>("out", 1), null, false);
        var supply = new CapturedRecipe<>(List.of(new CapturedRecipe.Input<>(1, List.of(seed))),
                List.of(new CapturedRecipe.Amount<>("raw299", 2)), true, false);
        var rows = List.of(new CapturedCatalog.Entry<>("r", "r", main),
                new CapturedCatalog.Entry<>("supply", "supply", supply));
        var catalog = new CapturedCatalog<>(rows);
        var clock = new AtomicLong();
        var budget = timedBudget(clock);
        try (var work = catalog.begin("out", 1, Map.of(), false, true, budget).conditionalPreviews(false)) {
            // Exercise exactly the balanced 2:1 vector without bypassing the capture cursor.
            try (var r = main.domain(budget); var s = supply.domain(budget)) {
                var take = r.resolve(BigInteger.valueOf(299));
                var give = s.resolve(BigInteger.ZERO);
                var recipes = List.of(new GraphRecipe<>("r#299", "r", take.slots(), take.outputs()),
                        new GraphRecipe<>("supply", "supply", give.slots(), give.outputs()));
                var counts = Map.of("r#299", BigInteger.TWO, "supply", BigInteger.ONE);
                for (boolean funded : new boolean[]{false, true}) {
                    var stock = funded ? Map.of("raw299", 1L) : Map.<String, Long>of();
                    try (var flow = new CapturedFlowWitness<>(recipes, counts, "out", 1, stock, Set.of(),
                            Map.of(), false, true, budget)) {
                        while (!flow.step()) {}
                        if (!funded) check(flow.result() == null, "startup-free flow falsely executed");
                        else {
                            check(flow.result() != null && flow.result().patternTimesExact().equals(counts), "funded flow lost");
                            PlanVerifier.verify(flow.result());
                            PlanVerifier.verifyRuntimeInventory(flow.result());
                        }
                    }
                }
            }
            var replica = timedBudget(new AtomicLong());
            try (var control = new CapturedCatalog<>(rows).begin("out", 1, Map.of(), false, true, replica)
                    .conditionalPreviews(false)) {
                while (!control.step()) {
                    if (control.latest().originalInfeasible()) break;
                    check(!work.step(), "support ended before the independent request");
                }
                check(control.latest().originalInfeasible(), "no full stock proof on the control");
            }
            clean(replica, "flow control");
            check(!work.latest().originalInfeasible(), "rejected vector proved a global shortage");
            // Balanced recipe counts alone do not prove executable startup.
            assertLimit(work.limited(exhaust(budget, clock, PlanningBudget.Limit.SEARCH_LIMIT)), PlanningBudget.Limit.SEARCH_LIMIT,
                    "recovered flow");
        }
        clean(budget, "flow");
    }

    private static void cancellation(boolean witness, boolean duringHarvest) {
        var armed = new AtomicReference<PlanningBudget>();
        var clock = new AtomicLong();
        var budget = new PlanningBudget(1, 20_000_000, 512L << 20,
                () -> {
                    var owner = armed.getAndSet(null);
                    if (owner != null) CompletableFuture.runAsync(owner::cancel).join();
                    return false;
                }, clock::get);
        var stock = witness ? Map.of("raw0", 1L) : Map.<String, Long>of();
        var catalog = witness ? alternatives() : new CapturedCatalog<>(List.of(entry("r", "raw")));
        var work = catalog.begin("out", 1, stock, false, true, budget);
        try {
            if (witness) {
                while (work.latest().plan() == null) check(!work.step(), "no live delivery receipt");
                check(work.latest().plan().feasible(), "cancel witness not complete");
            } else awaitProof(work);
            var exhausted = exhaust(budget, clock, PlanningBudget.Limit.TIMEOUT);
            if (duringHarvest) armed.set(budget); // sibling cancels inside the first caller poll
            else budget.cancel();
            try {
                var stale = work.limited(exhausted);
                throw new AssertionError("Cancelled=" + budget.requestCancelled() + " published " + stale.plan().result());
            } catch (CancellationException expected) {
                check(budget.requestCancelled(), "cancellation not received");
            }
            expect(IllegalStateException.class, work::result);
        } finally {
            work.close();
            work.close();
        }
        clean(budget, "cancellation");
    }

    private static void awaitProof(CapturedCatalog<String>.Work work) {
        while (!work.latest().originalInfeasible()) check(!work.step(), "no live original-stock proof");
    }

    // Follow an independent cold replica one turn behind. The restricted
    // capture must not export its final local contradiction as a FULL proof.
    private static void lastLiveTurn(CapturedCatalog<String>.Work work, CapturedCatalog<String> catalog,
                                     Map<String, Long> stock) {
        var b = timedBudget(new AtomicLong());
        try (var reference = catalog.begin("out", 1, stock, false, true, b)) {
            while (!reference.step()) check(!work.step(), "settled before the control");
            check(reference.result().plan().result() == GraphPlan.Result.UNKNOWN && !reference.latest().originalInfeasible(),
                    "invalid restricted control");
        }
        clean(b, "restricted control");
    }

    private static PlanningBudget timedBudget(AtomicLong clock) {
        return new PlanningBudget(1, 20_000_000, 512L << 20, () -> false, clock::get);
    }

    private static PlanningBudget.Exhausted exhaust(PlanningBudget budget, AtomicLong clock, PlanningBudget.Limit kind) {
        var exhausted = new AtomicReference<PlanningBudget.Exhausted>();
        // A sibling sharing its budget hits an independent resource cap.
        CompletableFuture.runAsync(() -> {
            try {
                if (kind == PlanningBudget.Limit.SEARCH_LIMIT) budget.charge(budget.remainingWork() + 1);
                else if (kind == PlanningBudget.Limit.MEMORY_LIMIT) budget.reserve(Long.MAX_VALUE);
                else if (kind == PlanningBudget.Limit.TIMEOUT) { clock.set(2_000_000); budget.checkpoint(); }
                else throw new AssertionError("unsupported fault kind");
            } catch (PlanningBudget.Exhausted limit) { exhausted.set(limit); }
        }).join();
        check(exhausted.get() != null && exhausted.get().limit() == kind, "wrong injected limit");
        return exhausted.get();
    }

    private static void assertLimit(CapturedCatalog.Result<String> result, PlanningBudget.Limit limit, String name) {
        check(result.plan().result().name().equals(limit.name()), name + " promoted local failure: " + result.plan().result());
        check(result.plan().missingExact().isEmpty(), name + " retained a restricted missing preview");
    }

    private static void clean(PlanningBudget budget, String scope) {
        check(budget.reservedBytes() == 0, scope + " memory leak: " + budget.reservedBytes());
    }

    private static CapturedCatalog.Entry<String> entry(String id, String input) {
        var candidate = new CapturedRecipe.Candidate<>(new CapturedRecipe.Amount<>(input, 1), null, false);
        var recipe = new CapturedRecipe<>(List.of(new CapturedRecipe.Input<>(1, List.of(candidate))),
                List.of(new CapturedRecipe.Amount<>("out", 1)), true, false);
        return new CapturedCatalog.Entry<>(id, id, recipe);
    }

    private static CapturedCatalog<String> alternatives() {
        var recipe = new CapturedRecipe<>(List.of(input("raw", 300, 1)), List.of(new CapturedRecipe.Amount<>("out", 1)), true, false);
        return new CapturedCatalog<>(List.of(new CapturedCatalog.Entry<>("r", "r", recipe)));
    }
}
