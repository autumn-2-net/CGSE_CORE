// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Restricted-model proofs must not escape the request's capture boundary. */
public final class RequestCoverageTest {
    private static int assertions;

    public static void main(String[] args) throws Exception {
        naturalCounterexample();
        positiveWitnesses();
        missingPreviews();
        completedProofBoundaries();
        resourceLimits();
        capturedRequestDomains();
        capturedProofLimits();
        System.out.println("RequestCoverageTest: " + assertions + " assertions passed");
    }

    private static void naturalCounterexample() throws Exception {
        // Sweep resource, scoped-proof and completed-preview outcomes instead
        // of depending on one exact instruction count. A retained manufacturing
        // certificate can legitimately skip another verification phase; do not
        // require an artificial extra limit between proof and preview.
        // A legal omitted producer is independently shown feasible below.
        var recipes = chain();
        boolean preview = false, limited = false;
        // Establish the omitted domain's strict local result independently.
        // A subset owner cannot expose it as proof at any interruption point.
        var local = budget(1_000_000);
        var subset = new GraphPlanningWork<>(new GraphCompiler<>(recipes), "x0", 1,
                Map.of("funded", 1L), false, true, local).missingPreview(false);
        try {
            while (!subset.step()) {}
            check(subset.originalProofComplete() && subset.result().status().proof() == PlanningStatus.Proof.INFEASIBLE,
                    "no local proof for the restricted domain");
        } finally { subset.close(); }
        check(local.reservedBytes() == 0, "subset account leaked");
        PlanningBudget b;
        // The proof can now precede publication by a single work unit.
        for (long cap = 32; cap <= 512; cap++) {
            b = budget(cap);
            var request = request(recipes, Map.of("funded", 1L), false, true, b, report -> {});
            checkUnpublished(request);
            try {
                var plan = run(request, b);
                check(plan == request.result(), "Completed plan not stable");
                check(plan.status().conditionalPreview() && !plan.status().executable(), "Restricted proof became an executable plan");
                funded(plan);
                preview = true;
            } catch (ExecutionException failure) {
                var reason = PlanningFailure.status(failure);
                check(reason.model() == PlanningStatus.Model.INCOMPLETE || reason.stop() == PlanningStatus.Stop.SEARCH_LIMIT,
                        "Natural restricted proof escaped as " + PlanningFailure.status(failure));
                limited |= reason.stop() == PlanningStatus.Stop.SEARCH_LIMIT;
                checkUnpublished(request);
                check(!request.attempts().primary().status().originalInfeasible(),
                        "An unsuccessful restricted attempt proved the full model infeasible");
                check(!request.latest().status().originalInfeasible(), "Restricted event proved the full order");
            }
            check(!request.latest().status().originalInfeasible() &&
                            !request.attempts().primary().status().originalInfeasible(), "restricted proof escaped");
            check(b.reservedBytes() == 0, "Natural handoff leaked ownership");
        }
        check(preview && limited, "Natural resource/proof/preview boundaries were not exercised");
        var complete = new ArrayList<>(recipes);
        complete.add(recipe("omitted", "funded", "x0"));
        for (boolean reverse : new boolean[]{false, true}) {
            if (reverse) Collections.reverse(complete);
            b = budget(1_000_000);
            var plan = run(request(complete, Map.of("funded", 1L), false, false, b, report -> {}), b);
            check(plan.status().executable(), "Explicit complete-model witness lost after reordering");
            check(plan.patternTimes().equals(Map.of("omitted", 1L)), "Wrong witness");
            PlanVerifier.verify(plan);
        }
    }

    private static void checkUnpublished(RequestPlanningWork<?> request) {
        check(request.result() == null, "Uncommitted candidate escaped through result()");
        check(request.reuseCandidate() == null, "Uncommitted candidate escaped through plan reuse");
    }

    private static void positiveWitnesses() throws Exception {
        for (boolean bounded : new boolean[]{false, true}) {
            var b = budget(1_000_000);
            var request = request(chain(), Map.of("x4", 1L), false, bounded, b, report -> {});
            var plan = run(request, b);
            check(plan.status().executable(), "Capture incompleteness discarded a positive witness");
            if (bounded) {
                check(plan.status().plan() == PlanningStatus.Plan.FUNDED, "Restricted witness claimed optimality");
                check(plan.seedOptimality() == null, "Restricted seed proof escaped");
            }
            check(!request.fallbackMode(), "Positive witness needlessly fell back");
            check(request.reuseCandidate() != null, "Verified restricted witness could not be reused");
            PlanVerifier.verify(plan);
        }
    }

    private static void missingPreviews() throws Exception {
        for (boolean bounded : new boolean[]{false, true}) {
            for (boolean fallback : new boolean[]{false, true}) {
                var b = budget(1_000_000);
                var observed = new AtomicReference<RequestPlanningWork.FallbackReport<String>>();
                var request = request(chain(), Map.of(), fallback, bounded, b, observed::set);
                try {
                    var plan = run(request, b);
                    check(plan.status().conditionalPreview() == (bounded)
                            && !plan.missingExact().isEmpty(), "Missing preview lost or mislabeled");
                    check(!request.fallbackMode() && observed.get() == null, "Verified main preview triggered ACYCLIC");
                    funded(plan);
                    check(request.reuseCandidate() == null, "Missing preview exported as reusable solution");
                } catch (ExecutionException failure) {
                    throw new AssertionError("Verified missing preview was discarded", failure);
                }
            }
        }
    }

    private static void completedProofBoundaries() {
        for (boolean fallback : new boolean[]{false, true}) {
            // The complete model has a visible contradiction before its verified bill.
            // Stop the bounded copy at exactly the same search prefix.
            var b = budget(1_000_000);
            var restrictedBudget = budget(1_000_000);
            var complete = request(chain(), Map.of(), fallback, false, b, report -> {});
            var restricted = request(chain(), Map.of(), fallback, true, restrictedBudget, report -> {});
            try {
                while (!complete.latest().status().originalInfeasible()) {
                    check(!complete.advance(null) && !restricted.advance(null), "ended before proof handoff");
                }
                check(complete.latest().plan() == null && restricted.latest().plan() == null,
                        "Expected a live proof before either receipt");
                check(!restricted.latest().status().originalInfeasible(), "Restricted proof became global");
                var stop = new PlanningBudget.Exhausted(PlanningStatus.Stop.SEARCH_LIMIT);
                try {
                    complete.limited(stop);
                    throw new AssertionError("Complete contradiction returned a plan");
                } catch (PlanningFailure proof) {
                    check(proof.status().proof() == PlanningStatus.Proof.INFEASIBLE &&
                            complete.attempts().primary().status().originalInfeasible() &&
                            complete.attempts().fallback() == null, "Full proof lost or retried");
                }
                try {
                    var bill = restricted.limited(stop);
                    check(fallback && restricted.fallbackMode() && bill.status().conditionalPreview(),
                            "Expected scoped recovery after restricted proof");
                    funded(bill);
                } catch (PlanningBudget.Exhausted limit) {
                    check(!fallback && limit == stop, "Wrong restricted attempt outcome");
                }
                check(!restricted.attempts().primary().status().originalInfeasible() &&
                        !restricted.latest().status().originalInfeasible(), "Incomplete support proved a shortage");
            } finally {
                complete.close();
                restricted.close();
            }
            check(b.reservedBytes() == 0 && restrictedBudget.reservedBytes() == 0, "Proof handoff leaked");
        }
    }

    private static void resourceLimits() {
        for (var limit : PlanningStatus.Stop.values()) if (limit.resourceLimit()) {
            for (boolean bounded : new boolean[]{false, true}) {
                var b = budget(1_000_000);
                var request = request(chain(), Map.of(), false, bounded, b, report -> {});
                var exhausted = new PlanningBudget.Exhausted(limit);
                try {
                    request.limited(exhausted);
                    throw new AssertionError("Resource failure escaped");
                } catch (PlanningBudget.Exhausted failure) {
                    check(failure == exhausted, "Capture guard replaced actual resource limit " + limit);
                    check(request.attempts().primary().status().stop() == limit && !request.latest().status().originalInfeasible(),
                            "Lost resource reason or claimed proof");
                } finally { request.close(); }
                check(b.reservedBytes() == 0, "Request account leaked");
            }
        }
    }

    private static void capturedRequestDomains() throws Exception {
        var candidates = new ArrayList<CapturedRecipe.Candidate<String>>();
        for (int i = 0; i < 300; i++) candidates.add(new CapturedRecipe.Candidate<>(
                new CapturedRecipe.Amount<>("a" + i, 1), null, false));
        var captured = new CapturedRecipe<>(List.of(new CapturedRecipe.Input<>(1, candidates)),
                List.of(new CapturedRecipe.Amount<>("x0", 1)), true, false);
        var entry = new CapturedCatalog.Entry<>("r", "binding", captured);
        var catalog = new CapturedCatalog<>(List.of(entry));
        var prefix = new ArrayList<GraphRecipe<String>>();
        var expansion = captured.expand(budget(1_000_000));
        for (int ordinal = 0; expansion.hasNext(); ordinal++) {
            var value = expansion.next();
            prefix.add(new GraphRecipe<>("r#" + ordinal, "binding", value.slots(), value.outputs()));
        }
        check(prefix.size() == 256 && prefix.stream().noneMatch(r -> r.inputs().containsKey("a299")),
                "Test prefix already contains late candidate");

        for (long amount : new long[]{1, 100, Long.MAX_VALUE}) {
            var b = budget(2_000_000);
            var request = domainRequest(prefix, catalog, amount, Map.of("a299", amount), Set.of(), null, false, b);
            var plan = run(request, b);
            check(plan.status().executable() && plan.patternTimesExact().get("r#299").equals(java.math.BigInteger.valueOf(amount)),
                    "Public request lost later candidate at amount " + amount);
            check(!request.fallbackMode(), "Complete-domain witness came from fallback");
            check(plan.status().plan() == PlanningStatus.Plan.FUNDED, "Sparse-domain witness claimed full proof");
            check(b.reservedBytes() == 0, "Captured request leaked ownership");
            PlanVerifier.verify(plan);
        }

        var b = budget(2_000_000);
        var reduced = run(domainRequest(prefix, catalog, 10, Map.of("a299", 4L), Set.of(), null, true, b), b);
        check(reduced.status().executable() && reduced.amount() == 4, "Craft-less probes did not use retained candidate domain");
        check(reduced.status().plan() == PlanningStatus.Plan.PARTIAL && reduced.seedOptimality() == null,
                "Later complete negative probe promoted an earlier restricted positive witness");

        b = budget(2_000_000);
        var checkpoint = new GraphJobRuntime.ReplanCheckpoint<>(1, "x0", 3, Map.of(), Map.of("a299", 2L));
        var replanned = run(domainRequest(prefix, catalog, 3, Map.of("a299", 1L), Set.of(), checkpoint, false, b), b);
        check(replanned.status().executable() && replanned.patternTimes().get("r#299") == 3, "Domain replan lost owned forecast");

        b = budget(2_000_000);
        var external = run(domainRequest(prefix, catalog, 2, Map.of(), Set.of("a299"), null, false, b), b);
        check(external.status().executable(), "Domain request lost external supply");

        b = budget(2_000_000);
        var missing = run(domainRequest(prefix, catalog, 1, Map.of(), Set.of(), null, false, b), b);
        check(missing.status().plan() == PlanningStatus.Plan.REFILL, "Complete catalog inherited prefix incompleteness");

        b = budget(2_000_000);
        var omitted = domainRequest(prefix, new CapturedCatalog<>(List.of(entry), false), 1, Map.of(), Set.of(), null, false, b);
        var conditional = run(omitted, b);
        check(conditional.status().model() == PlanningStatus.Model.INCOMPLETE && conditional.status().conditionalPreview() && !conditional.status().executable(),
                "Incomplete registry published a proof or lost its verified refill");
        check(conditional.seedOptimality() == null && omitted.reuseCandidate() == null && !omitted.fallbackMode(),
                "Conditional refill gained optimality, feasibility reuse or fallback provenance");
        PlanVerifier.verify(new GraphPlan<>(conditional.target(), conditional.amount(), conditional.preserveSeeds(), conditional.steps(),
                conditional.recipes(), conditional.initialExact(), conditional.seeds(), Map.of(), PlanningStatus.funded(),
                conditional.searchNodes(), conditional.planningNanos()));

        // A return outside the 256-window can itself be the requested target.
        // The empty prefix must not make this a direct emitter/unavailable goal.
        candidates.set(299, new CapturedRecipe.Candidate<>(new CapturedRecipe.Amount<>("a299", 1), "x0", false));
        var returns = new CapturedRecipe<>(List.of(new CapturedRecipe.Input<>(1, candidates)),
                List.of(new CapturedRecipe.Amount<>("other", 1)), true, false);
        var returnCatalog = new CapturedCatalog<>(List.of(new CapturedCatalog.Entry<>("return", "return", returns)));
        b = budget(2_000_000);
        var returnRequest = domainRequest(List.of(), returnCatalog, 1, Map.of("a299", 1L, "x0", 5L), Set.of("x0"), null, false, b);
        check(returnRequest.availability().get("x0") == 5, "Installing complete domain failed to restore captured target stock");
        var returned = run(returnRequest, b);
        check(returned.status().executable() && returned.patternTimes().getOrDefault("return#299", 0L) == 1,
                "Late return producer was bypassed by direct-emission shortcut");

        b = budget(1_000_000);
        var empty = domainRequest(List.of(), new CapturedCatalog<String>(List.of()), 5, Map.of("x0", 9L), Set.of("x0"), null, false, b);
        check(!empty.availability().containsKey("x0"), "True direct emission retained target stock");
        var emitted = run(empty, b);
        check(emitted.status().executable() && emitted.initial().get("x0") == 5, "Complete-domain direct emission changed semantics");

        b = budget(1_000_000);
        var cancelled = domainRequest(prefix, catalog, 1, Map.of(), Set.of(), null, false, b);
        b.cancel();
        try {
            run(cancelled, b);
            throw new AssertionError("Cancelled captured request completed");
        } catch (ExecutionException failure) {
            check(failure.getCause() instanceof java.util.concurrent.CancellationException, "Capture reclassified cancellation");
        } catch (java.util.concurrent.CancellationException expected) {
            check(true, "Cancellation reached caller");
        }
        check(b.reservedBytes() == 0, "Cancelled captured request leaked ownership");
    }

    private static void capturedProofLimits() throws Exception {
        var entries = new ArrayList<CapturedCatalog.Entry<String>>();
        for (int i = 0; i < 4; i++) {
            var input = new CapturedRecipe.Input<>(1, List.of(new CapturedRecipe.Candidate<>(
                    new CapturedRecipe.Amount<>("x" + (i + 1), 1), null, false)));
            entries.add(new CapturedCatalog.Entry<>("r" + i, "r" + i,
                    new CapturedRecipe<>(List.of(input), List.of(new CapturedRecipe.Amount<>("x" + i, 1)), true, false)));
        }
        var catalog = new CapturedCatalog<>(entries);
        boolean proofSeen = false;
        // Keep the original equal-budget sweep. A faster verifier can finish
        // the preview at the very first allowance that admits compilation.
        // Independently tighten search to exercise the proof-only handoff.
        for (int divisor : new int[] {1, 2, 4}) {
            boolean resourceLimitSeen = false, previewSeen = false;
            for (int allowance = 64; allowance <= 768; allowance += 8) {
                var b = divisor == 1 ? budget(allowance) :
                        new PlanningBudget(0, allowance / divisor, allowance, PlanningBudget.CACHE_PREPARATION_WORK,
                                64L << 20, () -> false, System::nanoTime);
                var request = domainRequest(chain(), catalog, 1, Map.of(), Set.of(), null, false, b);
                try {
                    var plan = run(request, b);
                    check(plan.status().plan() == PlanningStatus.Plan.REFILL, "Complete catalog returned wrong negative preview");
                    check(plan.missing().equals(Map.of("x4", 1L)), "Completed chain returned the wrong bill");
                    previewSeen = true;
                } catch (ExecutionException failure) {
                    var result = PlanningFailure.status(failure);
                    check(result.proof() == PlanningStatus.Proof.INFEASIBLE || result.stop() == PlanningStatus.Stop.SEARCH_LIMIT,
                            "Complete captured proof lost its scope: " + result);
                    if (result.proof() == PlanningStatus.Proof.INFEASIBLE) {
                        check(request.latest().status().originalInfeasible() &&
                                request.attempts().primary().status().originalInfeasible(), "missing proof event " + request.latest().status() + " " + request.attempts() + " actual=" + result);
                        proofSeen = true;
                    } else {
                        check(!request.latest().status().originalInfeasible(), "resource limit hid a completed proof");
                    }
                    resourceLimitSeen |= result.stop() == PlanningStatus.Stop.SEARCH_LIMIT;
                }
                check(b.reservedBytes() == 0, "Limited captured request leaked ownership");
            }
            check(resourceLimitSeen, "Unfinished proof was incorrectly promoted at budget handoff");
            check(previewSeen, "Complete catalog lost its preview");
        }
        check(proofSeen, "Completed complete-domain proof was discarded at budget handoff");

        // A larger craft-less probe can finish a negative proof just as it
        // reaches the budget. That must not overwrite an earlier funded amount.
        var b = budget(1_000_000);
        var request = domainRequest(chain(), new CapturedCatalog<>(entries), 10, Map.of("x4", 1L), Set.of(), null, true, b);
        var reference = domainRequest(chain(), new CapturedCatalog<>(entries), 10, Map.of("x4", 1L),
                Set.of(), null, true, budget(1_000_000));
        try {
            long first = -1;
            while (!reference.advance(null)) {
                check(!request.advance(null), "request settled before control");
                var plan = request.latest().plan();
                if (plan != null && plan.status().executable() && first == -1) first = b.nodes();
            }
            check(first >= 0 && first < b.nodes(), "missing larger probe after funded small delivery");
            var retained = request.limited(new PlanningBudget.Exhausted(PlanningStatus.Stop.SEARCH_LIMIT));
            check(retained.status().executable() && retained.amount() == 1 && retained.initial().equals(Map.of("x4", 1L)),
                    "Negative larger probe overwrote funded smaller plan");
            PlanVerifier.verify(retained);
            PlanVerifier.verifyRuntimeInventory(retained);
        } finally {
            request.close();
            reference.close();
        }
        check(b.reservedBytes() == 0 && reference.activeBudget().reservedBytes() == 0, "Reduced order leaked");
    }

    private static RequestPlanningWork<String> domainRequest(List<GraphRecipe<String>> prefix, CapturedCatalog<String> catalog,
            long amount, Map<String, Long> stock, Set<String> external, GraphJobRuntime.ReplanCheckpoint<String> checkpoint,
            boolean craftLess, PlanningBudget b) {
        return new RequestPlanningWork<>(new GraphCompiler<>(prefix), "x0", amount, stock, external, checkpoint,
                false, craftLess, "DEFAULT", CatalystPolicy.MINIMAL, false, true, b, () -> false, report -> {})
                .capturedCatalog(catalog);
    }

    private static void funded(GraphPlan<String> plan) {
        var supplied = plan.fundedForVerification();
        PlanVerifier.verify(supplied);
        PlanVerifier.verifyRuntimeInventory(supplied);
    }

    private static List<GraphRecipe<String>> chain() {
        var recipes = new ArrayList<GraphRecipe<String>>();
        for (int i = 0; i < 4; i++) recipes.add(recipe("r" + i, "x" + (i + 1), "x" + i));
        return recipes;
    }

    private static GraphRecipe<String> recipe(String id, String input, String output) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(input, 1)), Map.of(output, 1L));
    }

    private static RequestPlanningWork<String> request(List<GraphRecipe<String>> recipes, Map<String, Long> stock,
            boolean fallback, boolean bounded, PlanningBudget budget,
            java.util.function.Consumer<RequestPlanningWork.FallbackReport<String>> reporter) {
        return new RequestPlanningWork<>(new GraphCompiler<>(recipes), "x0", 1, stock, Set.of(), null,
                false, false, "DEFAULT", CatalystPolicy.MINIMAL, fallback, bounded, budget, () -> false, reporter);
    }

    private static GraphPlan<String> run(RequestPlanningWork<String> request, PlanningBudget budget) throws Exception {
        try (var scheduler = new PlanningScheduler(1, 2, 1000, 2_000_000)) {
            return scheduler.submit(request, budget).get(15, TimeUnit.SECONDS);
        }
    }

    private static PlanningBudget budget(long work) {
        return new PlanningBudget(0, work, () -> false);
    }

    private static void check(boolean condition, String message) {
        assertions++;
        if (!condition) throw new AssertionError(message);
    }
}
