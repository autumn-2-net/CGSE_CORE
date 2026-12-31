// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** The assembler has just priced the same frozen word against these concrete bindings. */
public final class ReplanFoldHandoffTest {
    private static final long WORK = 200_000;
    private static final Map<String, Long> STOCK = Map.of("A", 1L);

    private static void check(boolean ok, Object message) {
        if (!ok) throw new AssertionError(message);
    }

    private static PlanningBudget budget(long compilation) {
        var b = new PlanningBudget(0, WORK, compilation, 0, 8L << 20, () -> false, () -> 0L);
        b.enableMetrics();
        return b;
    }

    private static GraphPlan<String> source(boolean shared) {
        var ab = new GraphRecipe<>("ab", "ab", List.of(new GraphRecipe.Slot<>("A", 1)), Map.of("B", 1L));
        var ba = new GraphRecipe<>("ba", "ba", List.of(new GraphRecipe.Slot<>("B", 1)), Map.of("A", 1L, "P", 1L));
        var body = new PlanStep.Sequence(List.of(new PlanStep.Batch("ab", 1), new PlanStep.Batch("ba", 1)));
        PlanStep word = shared ? new PlanStep.Repeat(new PlanStep.Sequence(List.of(body, body)), 4) :
                new PlanStep.Repeat(body, 8);
        return new GraphPlan<>("P", 8, true, word, Map.of("ab", ab, "ba", ba), STOCK, STOCK, Map.of(),
                GraphPlan.Result.FEASIBLE, 0, 0);
    }

    private static GraphCompiler<String> compiler(GraphPlan<String> p) {
        return new GraphCompiler<>(List.of(p.recipes().get("ab"), p.recipes().get("ba")));
    }

    private static RequestPlanningWork<String> request(GraphCompiler<String> compiler,
            GraphJobRuntime.ReplanCheckpoint<String> cp, PlanningBudget b) {
        return new RequestPlanningWork<>(compiler, "P", 8, Map.of(), Set.of(), cp, true, false, "REPLAN",
                CatalystPolicy.MINIMAL, false, false, b, () -> false, ignored -> {});
    }

    private static void run(GraphJobRuntime.Backend backend, boolean shared, boolean reload) {
        var p = source(shared);
        PlanVerifier.verifyRuntimeInventory(p);
        var job = new GraphJobRuntime<>(p, STOCK, Map.of(), Map.of(), backend);
        if (reload) job = new GraphJobRuntime<>(job.snapshot());
        var cp = job.beginReplan();
        var compiler = compiler(p);
        var control = budget(WORK);
        try (var suffix = new ReplanProposal<>(cp, compiler, STOCK, Set.of(), CatalystPolicy.MINIMAL, control)) {
            while (!suffix.step()) {}
            PlanVerifier.verifyRuntimeInventory(Objects.requireNonNull(suffix.result()));
        }
        check(control.reservedBytes() == 0, "control leak");

        // Exactly enough compilation to bind one suffix. Checking its stock,
        // seed and prefix remains ordinary verified work on the search ledger.
        var b = budget(control.compilationWork());
        var work = request(compiler, cp, b);
        try {
            GraphPlan<String> first = null;
            while (!work.advance(null)) if (first == null) first = work.latest().plan();
            var plan = work.result();
            PlanVerifier.verifyRuntimeInventory(plan);
            var reuse = b.candidates().origins().get(PlanningBudget.CandidateOrigin.PLAN_REUSE);
            check(reuse != null && reuse.accepted() == 1, b.diagnostics());
            // The separately scheduled factoring pass can compact the
            // shared body after the original word reaches its reader.
            if (first == null) first = plan;
            check(!b.workRejected() && first.steps() == cp.previous().steps(), "restarted the source search");
            check(plan.patternTimesExact().equals(cp.previous().counts()), "changed executions");
            check(plan.initial().equals(STOCK) && plan.seeds().equals(STOCK), "changed payment");
            check(job.replaceSuffix(cp.epoch(), plan, Map.of(), Map.of()), "failed to install");
            check(new GraphJobRuntime<>(job.snapshot()).pendingRuns().equals(p.patternTimes()), "lost counts");
        } finally {
            work.close();
            check(b.reservedBytes() == 0, "handoff leak");
        }
    }

    private static void scopeAndPressure() {
        var prior = source(false);
        var cp = new GraphJobRuntime<>(prior, STOCK, Map.of()).beginReplan();
        var compiler = compiler(prior);
        var control = budget(WORK);
        long admission;
        try (var replay = new PlanReuseVerification<>(prior, compiler, "P", 8, STOCK, Set.of(), STOCK,
                true, false, control, 0)) {
            check(!replay.step(), "missing admission");
            admission = control.reservedBytes();
        }
        check(control.reservedBytes() == 0, "control charge");
        for (String test : List.of("stock", "seed", "pressure", "retire")) {
            var b = budget(WORK);
            try (var suffix = new ReplanProposal<>(cp, compiler, STOCK, Set.of(), CatalystPolicy.MINIMAL, b)) {
                while (!suffix.step()) {}
                var word = suffix.result();
                check(suffix.takeFold(word, compiler, control) == null &&
                        suffix.takeFold(word, compiler(prior), b) == null &&
                        suffix.takeFold(word.reportedInDomain(word.result(), 0, 0), compiler, b) == null,
                        "transferred outside the assembly");
                var stock = test.equals("stock") ? Map.<String, Long>of() : STOCK;
                var required = test.equals("seed") ? Map.of("A", 2L) : STOCK;
                try (var replay = new PlanReuseVerification<>(word, compiler, "P", 8, stock, Set.of(), required,
                        true, false, b, 0)) {
                    replay.attachReplan(suffix);
                    check(b.reservedBytes() > 0 && suffix.takeFold(word, compiler, b) == null, "double transfer");
                    if (test.equals("retire")) continue;
                    if (test.equals("pressure")) {
                        // Enough space for the ordinary replay alone. Admission
                        // must shed the optional fold before rejecting the word.
                        long busy = b.memoryLimitBytes() - admission;
                        b.reserve(busy);
                        try {
                            check(!replay.step() && b.reservedBytes() == busy + admission, "admission lost");
                        } finally {
                            b.release(busy);
                        }
                    }
                    while (!replay.step()) {}
                    check((replay.result() != null) == test.equals("pressure"), "skipped obligation " + test);
                }
            } finally {
                check(b.reservedBytes() == 0, "held reservation after " + test);
            }
        }
    }

    public static void main(String[] args) {
        scopeAndPressure();
        for (var backend : GraphJobRuntime.Backend.values()) for (boolean shared : List.of(false, true))
            for (boolean reload : List.of(false, true)) run(backend, shared, reload);
    }
}
