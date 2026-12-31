// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;
import static org.cgse.core.ExactLinearProgram.Constraint;

/** Independently selected prefix tasks and pay-as-you-build exchange pages. */
public final class CountPackingServicesTest {
    private static void check(boolean ok, String why) {
        if (!ok) throw new AssertionError(why);
    }

    private static void isolate(String service, boolean feasible) {
        var disabled = new HashSet<String>();
        for (var name : List.of("pairs", "paired", "exact", "learning", "flips", "flexible", "asymmetric",
                "transfer", "rounded", "tail", "cell", "ordinal", "interlace", "wide", "relaxation",
                "center", "slack", "distant", "distance"))
            disabled.add("count_packing_face_" + name);
        String selected = "count_packing_face_" + service;
        disabled.remove(selected);
        var budget = new PlanningBudget(0, 2_000_000, 4L << 20, () -> false, System::nanoTime)
                .disableAlgorithms(disabled);
        budget.enableAlgorithmMetrics();
        // Fractional A wins the LP. Rounding it up violates capacity. B is
        // the only integral way to reach 7, and no assignment can reach 8.
        var lo = new BigInteger[65];
        Arrays.fill(lo, ZERO);
        var hi = lo.clone();
        hi[0] = hi[1] = ONE;
        var rows = List.of(
                new Constraint(Map.of(0, valueOf(6), 1, valueOf(5)), valueOf(5)),
                new Constraint(Map.of(0, valueOf(-10), 1, valueOf(-7)), valueOf(feasible ? -7 : -8)));
        try (var views = CountModelViews.create(rows, lo, hi, budget);
             var core = CountPackingChecks.start(views.packingStructure(views.original()), budget)) {
            check(core != null, "missing declared view");
            while (!core.step()) {}
            if (service.equals("none") || !feasible) {
                check(core.counts() == null && core.candidateOrigin() == null, "unexpected witness");
                try (var pool = core.continuedPopulation()) {
                    // Only a complete prefix search may suppress the same box.
                    check((pool != null) == service.equals("none"), "disabled task closed the box");
                }
            } else {
                var x = views.restoreAndCheck(views.original(), core.counts());
                check(x != null && ZERO.equals(x[0]) && ONE.equals(x[1]), "invalid assignment");
                check(selected.equals(core.candidateOrigin()), "wrong source " + core.candidateOrigin());
                check(selected.equals(budget.sourceOf(core.counts())), "lost trace source");
            }
        }
        check(budget.reservedBytes() == 0, "projection leak");
    }

    private static void pages() {
        // The left side nominally has 2^20 points, each with 12 coordinates.
        // A tiny prefix must charge only visited pages. A failed growth is
        // local exhaustion; no incomplete index may return a positive answer.
        var b = new PlanningBudget(0, 1_000_000, 128L << 10, () -> false, System::nanoTime);
        var rows = new long[12][40];
        var bounds = new long[12];
        // 2*x39 = 1 leaves every left point possible row by row but
        // the right half cannot complete any of them.
        rows[0][39] = 2; rows[1][39] = -2;
        bounds[0] = 1; bounds[1] = -1;
        long held;
        try (var e = new CountPackingExchange(rows, bounds, 0, b, 1, (1L << 20) - 1)) {
            for (int i = 0; i < 512; i++) check(!e.step(), "reserved the unvisited suffix");
            held = b.availableBytes() - 1;
            check(held > 0 && b.tryReserve(held), "pressure fixture");
            while (!e.step()) {}
            check(!e.feasible(), "searched an incomplete index");
        }
        b.release(held);
        check(b.reservedBytes() == 0, "charged page retained");
    }

    public static void main(String[] args) {
        for (String search : List.of("exact", "learning", "none")) {
            isolate(search, true);
            isolate(search, false);
        }
        isolate("flips", true);
        isolate("wide", true);
        pages();
        System.out.println("Checked prefix ablation, source identity, scope and partial-page accounting");
    }
}
