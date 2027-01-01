// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/** Interrupt at published proof and bill boundaries without depending on child implementations. */
public final class MissingExpansionLimitTest {
    private static int checks;
    private static final List<PlanningStatus.Stop> LIMITS = List.of(PlanningStatus.Stop.SEARCH_LIMIT,
            PlanningStatus.Stop.TIMEOUT, PlanningStatus.Stop.MEMORY_LIMIT);
    private static List<GraphRecipe<String>> recipes() {
        return List.of(MissingMaterialExpansionTest.recipe("grow", Map.of("A", 1000L, "raw", 1L), Map.of("A", 1001L)),
                MissingMaterialExpansionTest.recipe("finish", Map.of("A", 1001L), Map.of("G", 1L)));
    }
    private static final class Limits implements AutoCloseable {
        final AtomicLong time = new AtomicLong();
        final AtomicBoolean cancel = new AtomicBoolean();
        final PlanningBudget budget;
        final long cap;
        long held;
        Limits() { this(64L << 20); }
        Limits(long bytes) { this(bytes, 4_000_000); }
        Limits(long bytes, long work) { cap = bytes; budget = new PlanningBudget(1, work, bytes, cancel::get, time::get); }
        PlanningBudget.Exhausted stop(PlanningStatus.Stop limit) {
            switch (limit) {
                case SEARCH_LIMIT -> budget.charge(budget.remainingWork());
                case TIMEOUT -> time.set(2_000_000);
                case MEMORY_LIMIT -> { held = budget.availableBytes(); budget.reserve(held); }
                default -> throw new AssertionError(limit);
            }
            try {
                if (limit == PlanningStatus.Stop.MEMORY_LIMIT) budget.reserve(cap + 1);
                else budget.charge(1);
                throw new AssertionError("No stop " + limit);
            } catch (PlanningBudget.Exhausted stop) {
                check(stop.limit() == limit, "Wrong stop " + stop.limit());
                return stop;
            }
        }
        @Override public synchronized void close() { budget.release(held); held = 0; }
    }

    private enum Stage { BEGIN, PROOF, BILL }

    private static boolean reached(PlanningSnapshot<String> snapshot, Stage stage) {
        return switch (stage) {
            case BEGIN -> true;
            case PROOF -> snapshot.status().originalInfeasible();
            case BILL -> snapshot.plan() != null;
        };
    }

    private static void graph(List<GraphRecipe<String>> recipes, Map<String, Long> stock, boolean chain,
                              Stage stage, long workLimit, long bytes, PlanningStatus.Stop limit) {
        var limits = new Limits(bytes, workLimit);
        var b = limits.budget;
        var work = new GraphPlanningWork<>(new GraphCompiler<>(recipes), "G", 1, stock, false, false, b);
        try {
            do {
                if (work.step()) throw new AssertionError("Missed " + stage);
            } while (!reached(work.latest(), stage));
            var snapshot = work.latest();
            check(snapshot.status().originalInfeasible() == (stage != Stage.BEGIN), "incorrect original receipt");
            var stop = limits.stop(limit);
            long paid = b.nodes();
            var plan = work.limited(stop);
            check(work.limited(stop) == plan && b.nodes() == paid, "repeated publication spent work");
            check(!plan.status().executable() && work.originalProofComplete() == snapshot.status().originalInfeasible(), "wrong proof scope");
            if (plan.missingExact().isEmpty()) {
                check(snapshot.plan() == null && stage != Stage.BILL, "lost paid bill");
                check(plan.status().originalInfeasible() == snapshot.status().originalInfeasible() && plan.status().stop() == limit, "incorrect limit or proof");
                check(plan.recipes().isEmpty(), "partial plan published");
            } else {
                check(stage != Stage.BEGIN, "unverified early word");
                if (chain) check(plan.missing().equals(Map.of("raw", 1L)) &&
                        plan.patternTimes().equals(Map.of("source", 1L, "finish", 1L)), "unexpanded shopping leaf");
                else if (stock.containsKey("raw")) check(plan.missing().equals(Map.of("A", 1000L)), "activation shortage");
                if (snapshot.plan() != null) check(plan.missingExact().equals(snapshot.plan().missingExact()),
                        "discarded verified stock credit");
                PlanVerifier.verify(plan.fundedForVerification());
                MissingMaterialExpansionTest.verify(plan, stock);
            }
        } finally {
            limits.close();
            work.close();
            work.close();
        }
        check(b.reservedBytes() == 0, "graph interruption leaked");
    }

    private static void bootstrapScope() {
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
                MissingMaterialExpansionTest.index(recipes), stock, required, Map.of(), PlanningStatus.funded(), 0, 0), stock);
        for (var limit : LIMITS) {
            var limits = new Limits();
            var b = limits.budget;
            var work = new GraphPlanningWork<>(new GraphCompiler<>(recipes), "Target", 3,
                    stock, Set.of(), required, false, false, b);
            try {
                // Keep the original 1200-work cut while allowing the owner to
                // solve the held inventory before this point.
                boolean complete = false;
                while (b.searchWork() < 1200 && !(complete = work.step()))
                    check(!work.latest().status().originalInfeasible(), "bootstrap refuted an executable order");
                var plan = complete ? work.result() : work.limited(limits.stop(limit));
                check(!work.originalProofComplete() && plan.status().proof() != PlanningStatus.Proof.INFEASIBLE,
                        "restricted proof escaped");
                if (plan.status().executable()) MissingMaterialExpansionTest.verify(plan, stock);
                else check(plan.status().conditionalPreview() || plan.status().stop() == limit,
                        "unsupported full negative result");
            } finally { limits.close(); work.close(); }
            check(b.reservedBytes() == 0, "bootstrap interruption leaked");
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
    private static void capturedScope() {
        for (boolean complete : List.of(false, true)) for (var limit : LIMITS) {
            for (var stage : Stage.values()) {
                if (!complete && stage == Stage.PROOF) continue;
                var limits = new Limits();
                var b = limits.budget;
                try (var work = new CapturedCatalog<>(entries(), complete)
                        .begin("G", 1, Map.of(), false, false, b).conditionalPreviews(true)) {
                    do {
                        if (work.step()) throw new AssertionError("capture ended before " + stage);
                    } while (!reached(work.latest(), stage));
                    var visible = work.latest();
                    var result = work.limited(limits.stop(limit));
                    var plan = result.plan();
                    if (stage == Stage.BEGIN) {
                        // Compilation may itself be interrupted. It may not
                        // improve the coverage claimed by the input.
                        check(complete || !result.coverage().complete(), "incomplete capture upgraded");
                    } else check(result.coverage().complete() == complete, "capture coverage changed " + stage);
                    check(!visible.status().originalInfeasible() || complete, "bounded proof escaped");
                    if (plan.missingExact().isEmpty()) {
                        check(stage != Stage.BILL, "capture lost its bill");
                        check((plan.status().proof() == PlanningStatus.Proof.INFEASIBLE) == visible.status().originalInfeasible(),
                                "wrong capture proof handoff");
                    } else {
                        check(stage != Stage.BEGIN && !plan.status().executable(), "unexpected capture bill");
                        check(complete || plan.status().conditionalPreview(), "bounded capture asserted a proof");
                        PlanVerifier.verify(plan.fundedForVerification());
                        MissingMaterialExpansionTest.verify(plan, Map.of());
                    }
                } finally { limits.close(); }
                check(b.reservedBytes() == 0, "capture interruption leaked");
            }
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
                        var checked = request.latest().plan();
                        if (checked != null && checked.missing().equals(Map.of("A", 1000L, "raw", 1L)) &&
                                armed.compareAndSet(false, true)) throw limits.stop(limit);
                        return request.advance(slice);
                    }
                    public GraphPlan<String> result() { return request.result(); }
                    public GraphPlan<String> limited(PlanningBudget.Exhausted exhausted) { return request.limited(exhausted); }
                    public void close() { limits.close(); request.close(); }
                };
                var plan = scheduler.submit(observing, b).get(15, java.util.concurrent.TimeUnit.SECONDS);
                check(armed.get(), "No normalized request bill");
                var report = request.attempts().primary();
                check(PlanRetention.preview(plan) && plan.status().conditionalPreview() == bounded && !plan.status().executable(), "Incorrect receipt scope " + policy +
                        " bounded=" + bounded + " plan=" + plan.status() + " report=" + report + " missing=" + plan.missing());
                check(report.status().originalInfeasible() != bounded && report.status().stop() == limit &&
                        request.attempts().fallback() == null, "Lost proof, limit or primary result");
                check(plan.missing().equals(Map.of("A", 1000L, "raw", 1L)) && plan.initial().equals(plan.missing()) &&
                        plan.patternTimes().equals(Map.of("grow", 1L, "finish", 1L)), "Wrong physical receipt");
                PlanVerifier.verify(plan.fundedForVerification());
                MissingMaterialExpansionTest.verify(plan, Map.of());
            } finally { limits.close(); }
            check(b.reservedBytes() == 0, "Ordinary owner leaked");
        }
    }
    private static void cancelled() {
        var limits = new Limits();
        var b = limits.budget;
        var work = new GraphPlanningWork<>(new GraphCompiler<>(recipes()), "G", 1, Map.of(), false, false, b);
        try {
            while (work.latest().plan() == null)
                if (work.step()) throw new AssertionError("No public bill");
            limits.cancel.set(true);
            try {
                work.limited(new PlanningBudget.Exhausted(PlanningStatus.Stop.SEARCH_LIMIT));
                throw new AssertionError("Returned a bill after cancellation");
            } catch (CancellationException expected) {}
        } finally { limits.close(); work.close(); }
        check(b.reservedBytes() == 0, "cancelled calculation leaked");
    }

    private static void check(boolean value, String why) { checks++; if (!value) throw new AssertionError(why); }
    public static void main(String[] args) throws Exception {
        var chain = List.of(MissingMaterialExpansionTest.recipe("source", Map.of("raw", 1L), Map.of("middle", 1L)),
                MissingMaterialExpansionTest.recipe("finish", Map.of("middle", 1L), Map.of("G", 1L)));
        for (var stage : Stage.values()) for (var limit : LIMITS) {
            graph(recipes(), Map.of(), false, stage, 4_000_000, 64L << 20, limit);
            graph(chain, Map.of(), true, stage, 4_000_000, 64L << 20, limit);
            for (long work : new long[] {8192, 4_000_000}) for (long bytes : new long[] {32L << 10, 256L << 10})
                graph(recipes(), Map.of("raw", 1001L), false, stage, work, bytes, limit);
        }
        bootstrapScope();
        capturedScope();
        cancelled();
        ordinaryOwner(CatalystPolicy.STOCK);
        ordinaryOwner(CatalystPolicy.MINIMAL);
        System.out.println("MissingExpansionLimitTest: assertions=" + checks);
    }
}
