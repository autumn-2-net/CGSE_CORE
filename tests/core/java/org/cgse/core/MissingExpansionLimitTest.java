// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/** Real planning reaches refill expansion before resource failure is induced. */
public final class MissingExpansionLimitTest {
    private static int checks;
    private static final List<PlanningBudget.Limit> LIMITS = List.of(PlanningBudget.Limit.SEARCH_LIMIT,
            PlanningBudget.Limit.TIMEOUT, PlanningBudget.Limit.MEMORY_LIMIT);
    private static List<GraphRecipe<String>> recipes() {
        return List.of(MissingMaterialExpansionTest.recipe("grow", Map.of("A", 1000L, "raw", 1L), Map.of("A", 1001L)),
                MissingMaterialExpansionTest.recipe("finish", Map.of("A", 1001L), Map.of("G", 1L)));
    }
    private static final class Limits implements AutoCloseable {
        final AtomicLong time = new AtomicLong();
        final AtomicBoolean cancel = new AtomicBoolean();
        final PlanningBudget budget;
        long held;
        Limits() { this(64L << 20); }
        Limits(long bytes) { this(bytes, 4_000_000); }
        Limits(long bytes, long work) { budget = new PlanningBudget(1, work, bytes, cancel::get, time::get); }
        void arm(PlanningBudget.Limit limit) {
            switch (limit) {
                case SEARCH_LIMIT -> budget.charge(budget.remainingWork());
                case TIMEOUT -> time.set(2_000_000);
                case MEMORY_LIMIT -> { held = budget.availableBytes(); budget.reserve(held); }
                default -> throw new AssertionError(limit);
            }
        }
        @Override public synchronized void close() { budget.release(held); held = 0; }
    }
    // Observation only. No proof flag, child, result or state-machine phase is injected.
    private static Object read(Object work, String name) throws ReflectiveOperationException {
        var field = work.getClass().getDeclaredField(name); field.setAccessible(true); return field.get(work);
    }
    private static void reach(GraphPlanningWork<String> work) throws Exception {
        for (int i = 0; i < 1_000_000; i++) {
            if (read(work, "missingExpansion") != null) return;
            check(!work.step(), "Fixture never entered refill expansion");
        }
        throw new AssertionError("Expansion fixture did not terminate");
    }
    public static void main(String[] args) throws Exception {
        rootProofs(); activationBoundary(false); activationBoundary(true); ordinaryChainCutoff(); completedPublication(); capturedScope();
        bootstrapScope();
        ordinaryOwner(CatalystPolicy.STOCK);
        ordinaryOwner(CatalystPolicy.MINIMAL);
        cancelled();
        System.out.println("MissingExpansionLimitTest: assertions=" + checks);
    }
    private static void bootstrapScope() throws Exception {
        // Two splits and a shipment pay the whole request, including the last
        // B and fuel. A bootstrap that excludes the cyclic region cannot use
        // that execution to make its proposed starter.
        var recipes = List.of(
                new GraphRecipe<>("return", "return", List.of(new GraphRecipe.Slot<>("Fuel", 1),
                        new GraphRecipe.Slot<>("A", 2), new GraphRecipe.Slot<>("Target", 1)), Map.of("C", 1L, "Target", 1L)),
                new GraphRecipe<>("convert", "convert", List.of(new GraphRecipe.Slot<>("Fuel", 1),
                        new GraphRecipe.Slot<>("Target", 2)), Map.of("A", 1L, "Target", 1L)),
                new GraphRecipe<>("split", "split", List.of(new GraphRecipe.Slot<>("Fuel", 1),
                        new GraphRecipe.Slot<>("A", 1)), Map.of("A", 1L, "B", 1L, "C", 1L)),
                new GraphRecipe<>("ship", "ship", List.of(new GraphRecipe.Slot<>("Fuel", 1),
                        new GraphRecipe.Slot<>("B", 1), new GraphRecipe.Slot<>("C", 1)), Map.of("Target", 2L)));
        var stock = Map.of("Fuel", 5L, "A", 2L, "C", 2L, "Target", 2L);
        var required = Map.of("Fuel", 1L, "B", 1L);
        var word = new PlanStep.Sequence(List.of(new PlanStep.Batch("split", 2), new PlanStep.Batch("ship", 1)));
        MissingMaterialExpansionTest.verify(new GraphPlan<>("Target", 3, false, word,
                MissingMaterialExpansionTest.index(recipes), stock, required, Map.of(), GraphPlan.Result.FEASIBLE, 0, 0), stock);
        for (var limit : LIMITS) {
            var limits = new Limits(64L << 20, 1200);
            var b = limits.budget;
            var work = new GraphPlanningWork<>(new GraphCompiler<>(recipes), "Target", 3,
                    stock, Set.of(), required, false, false, b);
            try {
                GraphPlanningWork<?> child;
                while (true) {
                    var bootstrap = read(work, "bootstrap");
                    child = bootstrap == null ? null : (GraphPlanningWork<?>) read(bootstrap, "seedWork");
                    if (child != null && read(child, "missingExpansion") != null) break;
                    check(!work.step(), "Bootstrap never reached its local refill");
                }
                check(!child.originalProofComplete() && Boolean.TRUE.equals(read(child, "quantityBlocked")),
                        "Expected a restricted quantity proof");
                limits.arm(limit);
                try {
                    if (limit == PlanningBudget.Limit.MEMORY_LIMIT) b.reserve(1);
                    else b.check();
                    throw new AssertionError("Expected " + limit);
                } catch (PlanningBudget.Exhausted exhausted) {
                    String stopped = b.failureDetail();
                    check(exhausted.limit() == limit && !stopped.isEmpty(), "Wrong interruption");
                    check(child.limited(exhausted).result() == GraphPlan.Result.INFEASIBLE, "Lost local proof");
                    check(work.limited(exhausted).result() == GraphPlan.Result.valueOf(limit.name()) &&
                            !work.latest().originalInfeasible(), "Local proof escaped to the original inventory");
                    check(b.failureDetail().equals(stopped), "Bootstrap replaced the order limit with " + b.failureDetail());
                    check(b.diagnostics().contains("restricted_inventory") &&
                            b.diagnostics().contains("MISSING_EXPANSION_INCOMPLETE: " + limit), "No local failure trace");
                }
            } finally { limits.close(); work.close(); }
            check(b.reservedBytes() == 0, "Bootstrap limit handoff leaked");
        }
    }
    private static void rootProofs() throws Exception {
        for (var limit : LIMITS) {
            var limits = new Limits(); var b = limits.budget;
            var work = new GraphPlanningWork<>(new GraphCompiler<>(recipes()), "G", 1, Map.of(), false, false, b);
            try {
                reach(work);
                check(Boolean.TRUE.equals(read(work, "quantityBlocked")), "Original proof was not completed");
                limits.arm(limit);
                while (!work.step()) {}
                check(work.result().result() == GraphPlan.Result.INFEASIBLE, "Preview limit erased the completed root proof: " + limit);
                check(work.result().missingExact().isEmpty() && work.result().recipes().isEmpty(), "Published unfinished refill");
                check(b.failureDetail().contains("PROVEN_INFEASIBLE:") && b.failureDetail().contains("MISSING_EXPANSION_INCOMPLETE: " + limit), "Lost result/preview distinction");
            } finally { limits.close(); work.close(); work.close(); }
            check(b.reservedBytes() == 0, "Root proof handoff leaked");
        }
    }
    private static void completedPublication() throws Exception {
        for (var limit : LIMITS) {
            var limits = new Limits(); var b = limits.budget;
            var work = new GraphPlanningWork<>(new GraphCompiler<>(recipes()), "G", 1, Map.of(), false, false, b);
            try {
                reach(work);
                @SuppressWarnings("unchecked") var child = (MissingMaterialExpansion<String>) read(work, "missingExpansion");
                while (!child.step()) {}
                var expected = child.result();
                check(expected != null && !expected.missingExact().isEmpty(), "No completed child refill");
                var retained = work.limited(new PlanningBudget.Exhausted(limit));
                check(retained == expected && work.limited(new PlanningBudget.Exhausted(limit)) == expected, "Completed child lost at publication");
                MissingMaterialExpansionTest.verify(retained, Map.of());
            } finally { limits.close(); work.close(); }
            check(b.reservedBytes() == 0, "Completed refill handoff leaked");
        }
    }
    private static void activationBoundary(boolean complete) throws Exception {
        // Net balances can be funded, but neither recipe can fire first.
        // Refusal of an optional count proof must not erase a separately
        // completed activation proof, or create one before the closure settles.
        for (long workLimit : new long[] {8192, 4_000_000}) for (long bytes : new long[] {32L << 10, 256L << 10}) for (var limit : LIMITS) {
            var limits = new Limits(bytes, workLimit); var b = limits.budget;
            var work = new GraphPlanningWork<>(new GraphCompiler<>(recipes()), "G", 1, Map.of("raw", 1001L), false, false, b);
            try {
                if (complete) reach(work);
                else while (read(work, "missingAnalysis") == null)
                    check(!work.step(), "Closure not started");
                check(!Boolean.TRUE.equals(read(work, "quantityBlocked")), "Expected a paused count proof");
                check(Boolean.TRUE.equals(read(work, "stockBlocked")) == complete &&
                        work.originalProofComplete() == complete, "Wrong closure checkpoint");
                limits.arm(limit);
                while (!work.step()) {}
                var plan = work.result();
                if (read(work, "positiveRefillVerified") != null) {
                    check(PlanRetention.sameWitness((GraphPlan<?>) read(work, "positiveRefillVerified"), plan) &&
                            plan.conditionalPreview() != complete,
                            "Unexpanded suffix replaced the independently completed conditional witness");
                    check(plan.patternTimes().equals(Map.of("grow", 1L, "finish", 1L)) && plan.missing().equals(Map.of("A", 1000L)),
                            "Retained incomplete-boundary suffix instead of the complete positive program");
                    MissingMaterialExpansionTest.verify(plan, Map.of("raw", 1001L));
                    check(SequenceSummary.of(plan.steps(), plan.recipes()).delta("G").equals(java.math.BigInteger.ONE),
                            "Conditional witness lost its manufacturing proof");
                } else {
                    check(plan.result() == (complete ? GraphPlan.Result.INFEASIBLE : GraphPlan.Result.valueOf(limit.name())),
                            "Lost closure proof or promoted unfinished probe");
                    check(plan.missingExact().isEmpty(), "Unfinished preview escaped without a completed boundary");
                }
                check(b.failureDetail().startsWith("PROVEN_INFEASIBLE:") == complete, "Wrong activation evidence");
                check(work.originalProofComplete() == complete, "Wrong proof scope");
            } finally { limits.close(); work.close(); }
            check(b.reservedBytes() == 0, "Unproved refill handoff leaked");
        }
    }
    private static void ordinaryChainCutoff() throws Exception {
        var chain = List.of(MissingMaterialExpansionTest.recipe("source", Map.of("raw", 1L), Map.of("middle", 1L)),
                MissingMaterialExpansionTest.recipe("finish", Map.of("middle", 1L), Map.of("G", 1L)));
        for (var limit : LIMITS) {
            var limits = new Limits(); var b = limits.budget;
            var work = new GraphPlanningWork<>(new GraphCompiler<>(chain), "G", 1, Map.of(), false, false, b);
            try {
                reach(work);
                check(Boolean.TRUE.equals(read(work, "refillBoundaryPending")), "ordinary chain did not mark pending expansion");
                @SuppressWarnings("unchecked") var expansion = (MissingMaterialExpansion<String>) read(work, "missingExpansion");
                if (expansion.result() != null) {
                    check(expansion.result().missing().equals(Map.of("raw", 1L)), "ordinary boundary contained an unexpanded intermediate");
                    MissingMaterialExpansionTest.verify(expansion.result(), Map.of());
                }
                limits.arm(limit);
                while (!work.step()) {}
                if (!work.result().missingExact().isEmpty()) {
                    check(work.result().missing().equals(Map.of("raw", 1L)), "ordinary chain published an intermediate shopping leaf");
                    MissingMaterialExpansionTest.verify(work.result(), Map.of());
                } else check(work.result().result() == GraphPlan.Result.INFEASIBLE,
                        "ordinary chain lost its separately completed root proof");
                var repeated = work.limited(new PlanningBudget.Exhausted(limit));
                check(!repeated.missingExact().containsKey("middle"), "repeated publication revived an unexpanded ordinary intermediate");
            } finally { limits.close(); work.close(); }
            check(b.reservedBytes() == 0, "ordinary chain cutoff leaked workspace");
        }
    }

    private static List<CapturedCatalog.Entry<String>> entries() {
        var result = new ArrayList<CapturedCatalog.Entry<String>>();
        for (var recipe : recipes()) {
            var inputs = recipe.slots().stream().map(s -> new CapturedRecipe.Input<>(s.amount(), List.of(
                    new CapturedRecipe.Candidate<>(new CapturedRecipe.Amount<>(s.key(), 1), null, false)))).toList();
            var outputs = recipe.outputs().entrySet().stream().map(e -> new CapturedRecipe.Amount<>(e.getKey(), e.getValue())).toList();
            result.add(new CapturedCatalog.Entry<>(recipe.id(), recipe.binding(), new CapturedRecipe<>(inputs, outputs, false, false)));
        }
        return result;
    }
    private static void capturedScope() throws Exception {
        for (boolean complete : List.of(false, true)) for (var limit : LIMITS) {
            var limits = new Limits(); var b = limits.budget;
            try (var work = new CapturedCatalog<>(entries(), complete).begin("G", 1, Map.of(), false, false, b).conditionalPreviews(true)) {
                GraphPlanningWork<?> child = null;
                for (int i = 0; i < 1_000_000; i++) {
                    child = (GraphPlanningWork<?>) read(work, "solving");
                    if (child != null && read(child, "missingExpansion") != null) break;
                    check(!work.step(), "Capture never reached refill expansion");
                }
                check(child != null && Boolean.TRUE.equals(read(child, "quantityBlocked")), "No observed local proof");
                limits.arm(limit);
                CapturedCatalog.Result<String> result;
                try { while (!work.step()) {} result = work.result(); }
                catch (PlanningBudget.Exhausted exhausted) { result = work.limited(exhausted); }
                check(result.coverage().complete() == complete, "Handoff changed capture coverage");
                check(result.plan().missingExact().isEmpty(), "Capture published partial refill");
                check((result.plan().result() == GraphPlan.Result.INFEASIBLE) == complete, "Restricted proof escaped or complete proof was lost");
                check(complete || !b.failureDetail().startsWith("PROVEN_INFEASIBLE:"), "Restricted proof leaked through diagnostics");
            } finally { limits.close(); }
            check(b.reservedBytes() == 0, "Captured limit handoff leaked");
        }
    }
    private static void ordinaryOwner(CatalystPolicy policy) throws Exception {
        for (boolean bounded : List.of(false, true)) for (var limit : LIMITS) {
            var limits = new Limits(); var b = limits.budget;
            var request = new RequestPlanningWork<>(new GraphCompiler<>(recipes()), "G", 1, Map.of(), Set.of(), null,
                    false, false, "REPORT_MISSING_ITEMS", policy, false, bounded, b, limits.cancel::get,
                    report -> { throw new AssertionError("Unexpected fallback"); });
            var armed = new AtomicBoolean();
            try (var scheduler = new PlanningScheduler(1, 1, 1, 1_000_000_000)) {
                var observing = new PlanningScheduler.Work<GraphPlan<String>>() {
                    public boolean advance(PlanningScheduler.Slice slice) {
                        try {
                            var current = read(request, "current");
                            if (!armed.get() && current instanceof CatalystPlanningWork<?> child &&
                                    read(read(child, "current"), "missingExpansion") != null) {
                                armed.set(true); limits.arm(limit);
                                // Exhaust the owner boundary before it harvests
                                // the child's still-pending refill expansion.
                                if (limit == PlanningBudget.Limit.MEMORY_LIMIT) b.reserve(1);
                                else b.check();
                            }
                        } catch (ReflectiveOperationException failure) { throw new AssertionError(failure); }
                        return request.advance(slice);
                    }
                    public GraphPlan<String> result() { return request.result(); }
                    public GraphPlan<String> limited(PlanningBudget.Exhausted exhausted) { return request.limited(exhausted); }
                    public void close() { limits.close(); request.close(); }
                };
                try {
                    var plan = scheduler.submit(observing, b).get(15, java.util.concurrent.TimeUnit.SECONDS);
                    if (policy == CatalystPolicy.STOCK) throw new AssertionError("Empty negative result not surfaced");
                    check(armed.get(), "Skipped preview boundary");
                    // MINIMAL already completed a different, independently checked
                    // physical word before entering the interrupted expansion.
                    var report = request.attempts().primary();
                    check(plan.result() == (bounded ? GraphPlan.Result.INCOMPLETE_MODEL : GraphPlan.Result.MISSING_INPUT) &&
                            plan.conditionalPreview() == bounded && !plan.feasible(), "Incorrect receipt scope");
                    check(report.fullInfeasibilityProven() != bounded && report.stoppedBy() == limit &&
                            request.attempts().fallback() == null, "Lost proof, limit or primary result");
                    check(plan.missing().equals(Map.of("A", 1000L, "raw", 1L)) && plan.initial().equals(plan.missing()) &&
                            plan.patternTimes().equals(Map.of("grow", 1L, "finish", 1L)), "Wrong physical receipt");
                    check(b.failureDetail().startsWith("PROVEN_INFEASIBLE:") != bounded, "Incorrect coverage report");
                    PlanVerifier.verify(plan.fundedForVerification());
                } catch (java.util.concurrent.ExecutionException failure) {
                    if (policy != CatalystPolicy.STOCK) throw new AssertionError("Lost verified refill", failure);
                    check(armed.get(), "Scheduled request never entered expansion");
                    check(PlanningFailure.result(failure) == (bounded ? GraphPlan.Result.valueOf(limit.name()) : GraphPlan.Result.INFEASIBLE),
                            "Scheduler lost original proof/coverage: " + failure);
                    check(!bounded || !b.failureDetail().startsWith("PROVEN_INFEASIBLE:"), "Ordinary bounded owner leaked proof detail");
                }
            } finally { limits.close(); }
            check(b.reservedBytes() == 0, "Ordinary owner leaked");
        }
    }
    private static void cancelled() throws Exception {
        var limits = new Limits(); var b = limits.budget;
        var work = new GraphPlanningWork<>(new GraphCompiler<>(recipes()), "G", 1, Map.of(), false, false, b);
        try {
            reach(work); limits.cancel.set(true);
            try { work.step(); throw new AssertionError("Cancellation became a proof result"); }
            catch (CancellationException expected) { checks++; }
        } finally { limits.close(); work.close(); }
        check(b.reservedBytes() == 0, "Cancelled expansion leaked");
    }
    private static void check(boolean value, String why) { checks++; if (!value) throw new AssertionError(why); }
}
