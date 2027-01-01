// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** A symbolic binding is already validated when its final coverage rows are copied. */
public final class CapturedCoverageCostTest {
    private record Marks(long search, long build, long retention, long annotations, long bytes) {
        static Marks of(PlanningBudget b) {
            return new Marks(b.searchWork(), b.compilationWork(), b.cachePreparationWork(),
                    b.refillDiagnosticWork(), b.reservedBytes());
        }
    }
    private static CapturedRecipe.Candidate<String> option(String key) {
        return new CapturedRecipe.Candidate<>(new CapturedRecipe.Amount<>(key, 1), null, false);
    }

    private record Observation(Marks admission, Marks end, boolean stopped,
                               CapturedCatalog.Coverage coverage, String limit) {}

    private static Observation run(boolean preserve, long cap, boolean interrupt) {
        var recipe = new CapturedRecipe<>(List.of(new CapturedRecipe.Input<>(1,
                List.of(option("raw0"), option("raw1")))),
                List.of(new CapturedRecipe.Amount<>("G", 1)), false, false);
        var catalog = new CapturedCatalog<>(List.of(new CapturedCatalog.Entry<>("finish", "finish", recipe)));
        var budget = new PlanningBudget(0, 1_000_000, cap, 0, 64L << 20, () -> false, () -> 0L);
        Observation out;
        try (var work = catalog.begin("G", 1, Map.of("raw1", 1L), preserve, true, budget)) {
            for (int i = 0; work.latest().plan() == null; ++i) {
                if (i >= 10_000) throw new AssertionError("No published result");
                if (work.step() && work.latest().plan() == null) throw new AssertionError(budget.diagnostics());
            }
            var admitted = work.latest();
            var before = Marks.of(budget);
            if (!admitted.plan().status().executable() || admitted.status().originalInfeasible() ||
                    !admitted.plan().initialExact().equals(Map.of("raw1", BigInteger.ONE)) ||
                    !admitted.plan().recipes().containsKey("finish#1")) throw new AssertionError(admitted);
            PlanVerifier.verify(admitted.plan());
            for (int i = 0; i < 16; ++i) {
                if (work.latest() != admitted) throw new AssertionError("Publication was mutated by reading");
                budget.note("probe", "read");
                budget.diagnostics();
                budget.metrics();
                budget.nextMetrics();
                budget.candidates();
                work.coverage();
                catalog.producerIndexMetrics();
                catalog.stateSupportMetrics();
            }
            if (!before.equals(Marks.of(budget))) throw new AssertionError("Snapshot, telemetry or logging charged");
            boolean stopped = false;
            CapturedCatalog.Result<String> answer;
            if (interrupt) answer = work.limited(new PlanningBudget.Exhausted());
            else {
                try {
                    for (int i = 0; !work.step(); ++i) if (i > 10_000) throw new AssertionError("Not settled");
                    answer = work.result();
                } catch (PlanningBudget.Exhausted exhausted) {
                    stopped = true;
                    answer = work.limited(exhausted);
                }
            }
            var end = Marks.of(budget);
            if (work.latest().plan() != answer.plan() || !answer.plan().status().executable() ||
                    answer.coverage().complete() || answer.coverage().domains().size() != 1 ||
                    !answer.coverage().domains().get(0).additional().equals(List.of(BigInteger.ONE)))
                throw new AssertionError(answer);
            PlanVerifier.verify(answer.plan());
            if (!end.equals(Marks.of(budget)) || work.result() != answer) throw new AssertionError("Read changed result");
            out = new Observation(before, end, stopped, answer.coverage(), budget.failureDetail());
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Leak " + budget.reservedBytes());
        System.out.println("preserve=" + preserve + " cap=" + cap + " interrupt=" + interrupt + " " + out);
        return out;
    }

    public static void main(String[] args) {
        int failures = 0;
        for (boolean preserve : new boolean[]{false,true}) {
            var normal = run(preserve, 1_000_000, false);
            var exact = run(preserve, normal.admission.build, false);
            var cut = run(preserve, normal.admission.build, true);
            for (var result : List.of(normal, exact, cut)) {
                if (!result.coverage.equals(normal.coverage) || result.stopped ||
                        result.end.search != result.admission.search ||
                        result.end.build != result.admission.build) failures++;
            }
        }
        if (failures != 0) throw new AssertionError("Publication or coverage charged in " + failures + "/6 runs");
        System.out.println("CapturedCoverageCostTest PASS");
    }
}
