// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static org.cgse.core.CapturedRecipe.*;

public final class AcyclicSlotProjectionTest {
    private static Candidate<String> option(String key) {
        return new Candidate<>(new Amount<>(key, 1), null, false);
    }

    private static PlanningBudget budget() {
        return new PlanningBudget(0, 100_000, 100_000, 8192, 8L << 20, () -> false, System::nanoTime);
    }

    public static void main(String[] args) throws Exception {
        wide();
        mixed();
        proofAndPreview();
        System.out.println("AcyclicSlotProjectionTest passed");
    }

    private static void wide() {
        var slot = new Input<>(1L, List.of(option("P"), option("raw")));
        var shape = new CapturedRecipe<>(Collections.nCopies(60, slot), List.of(new Amount<>("P", 1)), false, false);
        var catalog = new CapturedCatalog<>(List.of(new CapturedCatalog.Entry<>("final", "binding", shape)));
        var total = BigInteger.ONE.shiftLeft(60);
        var ordinal = total.subtract(BigInteger.ONE);
        for (long stock : new long[] {59, 60}) {
            var b = budget();
            try (var w = catalog.begin("P", 1, Map.of("raw", stock), false, true, b)
                    .graphMode(GraphMode.ACYCLIC).conditionalPreviews(true)) {
                while (!w.step()) {}
                var result = w.result();
                var p = result.plan();
                var d = result.coverage().domains().get(0);
                if (result.coverage().complete() || !d.total().equals(total) || !d.additional().equals(List.of(ordinal))
                        || d.expanded().signum() != 0 || p.patternTimes().size() != 1 ||
                        !p.patternTimes().containsKey("final#" + ordinal) || !p.initial().equals(Map.of("raw", 60L)))
                    throw new AssertionError(result.coverage() + " " + p.status() + " " + p.missing());
                if (stock == 60) PlanVerifier.verify(p);
                else if (!p.status().conditionalPreview() || !p.missing().equals(Map.of("raw", 1L))) throw new AssertionError("bad gap");
                System.out.println("wide " + p.status() + " " + d.additional() + " compile=" + b.compilationWork() + " search=" + b.searchWork());
            }
            if (b.reservedBytes() != 0) throw new AssertionError("wide leak");
        }
    }

    private static void mixed() {
        // Compare the projected order with a literal filter over the complete small domain.
        for (int copies = 1; copies <= 6; copies++) {
            var slot = new Input<>((long) copies, List.of(option("x"), option("P"), option("y"), option("z")), InputMode.MIXED);
            var second = new Input<>(1L, List.of(option("co"), option("w")));
            var shape = new CapturedRecipe<>(List.of(slot, second), List.of(new Amount<>("P", 1), new Amount<>("co", 1)), false, false);
            var b = budget();
            try (var domain = shape.domain(b)) {
                var projected = domain.acyclicSlots();
                var expected = new LinkedHashSet<BigInteger>();
                var actual = new LinkedHashSet<BigInteger>();
                for (int i = 0; i < domain.size().intValueExact(); i++) {
                    var bound = domain.resolve(BigInteger.valueOf(i));
                    if (bound.slots().stream().noneMatch(s -> bound.outputs().containsKey(s.key()))) expected.add(BigInteger.valueOf(i));
                }
                for (int i = 0; i < projected.size().intValueExact(); i++) actual.add(projected.original(BigInteger.valueOf(i)));
                if (actual.size() != projected.size().intValueExact() || !expected.equals(actual)) throw new AssertionError("mixed rank " + copies);
            }
            if (b.reservedBytes() != 0) throw new AssertionError("mixed leak");
        }
    }

    private static void proofAndPreview() throws Exception {
        var r = new GraphRecipe<>("p", "p", List.of(new GraphRecipe.Slot<>("raw", 1)), Map.of("P", 1L));
        var shape = new CapturedRecipe<>(List.of(new Input<>(1L, List.of(option("raw")))), List.of(new Amount<>("P", 1)), false, false);
        for (boolean captured : List.of(false, true)) for (boolean incomplete : List.of(false, true)) {
            var b = budget();
            var catalog = new CapturedCatalog<>(List.of(new CapturedCatalog.Entry<>("p", "p", shape)), !incomplete);
            var w = new RequestPlanningWork<>(new GraphCompiler<>(List.of(r)), captured ? catalog : null,
                    "P", 1, Map.of(), Set.of(), null, false, false, "REPORT_MISSING_ITEMS", CatalystPolicy.MINIMAL,
                    true, incomplete, b, () -> false, ignored -> { throw new AssertionError("unexpected recovery"); });
            try (var s = new PlanningScheduler(1, 4, 32, 2_000_000)) {
                var plan = s.submit(w, b).get();
                var primary = w.attempts().primary();
                if (primary.status().originalInfeasible() == incomplete || primary.status().plan() != plan.status().plan()
                        || !plan.missing().equals(Map.of("raw", 1L)) || w.attempts().fallback() != null)
                    throw new AssertionError(captured + "/" + incomplete + " " + primary);
            } finally { w.close(); }
        }
    }
}
