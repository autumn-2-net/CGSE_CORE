// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.cgse.core.CapturedRecipe.*;

/** Sparse slots, original ordinals and the capture -> assembly -> JIT handoff. */
public final class CapturedBatchHandoffTest {
    public static void main(String[] args) {
        for (var mode : GraphMode.values()) {
            for (boolean every : List.of(true, false)) chain(mode, every);
        }
        System.out.println("Captured singletons, mixed alternatives, exact orders and JIT admission passed");
    }

    private static PlanningBudget budget(long scans) {
        return new PlanningBudget(0, 1_000_000, 1_000_000, scans, 8L << 20, () -> false, System::nanoTime);
    }

    private static Candidate<String> item(String key) {
        return new Candidate<>(new Amount<>(key, 1), null, false);
    }

    private static void chain(GraphMode mode, boolean every) {
        int n = 137;
        var entries = new ArrayList<CapturedCatalog.Entry<String>>();
        for (int i = 1; i <= n; i++) {
            var id = "chain" + i;
            var output = "p" + i;
            boolean choice = every || i == n / 2;
            var first = item(mode == GraphMode.ACYCLIC ? output : "unused");
            var feed = item("feed");
            List<Input<String>> ports = List.of(
                    new Input<>(1, List.of(item("p" + (i - 1))), InputMode.INDIVISIBLE),
                    new Input<>(3, List.of(item("raw")), InputMode.MIXED),
                    new Input<>(2, choice ? List.of(first, feed) : List.of(feed), InputMode.MIXED));
            var r = new CapturedRecipe<>(ports, List.of(new Amount<>(output, 1)), true, false);
            entries.add(new CapturedCatalog.Entry<>(id, id, r));
        }
        Collections.reverse(entries);
        var catalog = new CapturedCatalog<>(entries);
        for (int missing = 0; missing <= 2; missing++) {
            long runs = 13;
            var stock = Map.of("p0", runs, "raw", runs * n * 3 - missing, "feed", runs * n * 2);
            var b = budget(8192);
            GraphPlan<String> p;
            try (var work = catalog.begin("p" + n, runs, stock, Set.of(), Map.of(), false, true, b)
                    .graphMode(mode).conditionalPreviews(true)) {
                while (!work.step()) {}
                p = work.result().plan();
            }
            check(b.reservedBytes() == 0, "retained capture workspace");
            check(p.status().executable() == (missing == 0) && p.recipes().size() == n, "lost chain " + b.diagnostics());
            check(p.missingExact().equals(missing == 0 ? Map.of() : Map.of("raw", BigInteger.valueOf(missing))),
                    "incorrect deficit " + p.missingExact());
            check(p.knownPatternTimes() != null && p.knownPatternTimes().equals(PlanCountComputation.of(p.steps())),
                    "lost or changed exact counts " + b.diagnostics());
            var shape = p.executionShape();
            check(shape != null && shape.ports() == 4L * n && shape.ordered(), "lost captured port shape");
            for (int i = 1; i <= n; i++) {
                String key = "chain" + i + (every || i == n / 2 ? "#1" : "#0");
                check(BigInteger.valueOf(runs).equals(p.knownPatternTimes().get(key)), "wrong ordinal " + key);
                check(p.recipes().get(key).inputs().equals(Map.of("p" + (i - 1), 1L, "raw", 3L, "feed", 2L)),
                        "wrong input binding");
            }
            var funded = p.fundedForVerification();
            PlanVerifier.verify(funded);
            PlanVerifier.verifyRuntimeInventory(funded);
            check(shape.path(), "external stock was classified as an intermediate dependency");
            long scans = (n * 2L + 3) / 4;
            var shortBudget = budget(scans - 1);
            JitIndexBuildTest.prepare(funded, shortBudget);
            check(shortBudget.cachePreparationWork() == 0, "spent cache on an oversized graph");
            var exact = budget(scans);
            JitIndexBuildTest.prepare(funded, exact);
            check(exact.cachePreparationWork() == scans && exact.reservedBytes() == 0, "wrong JIT cost");
            check(funded.executionGraph().singleSource(p.target()), "target has no producer");
        }
    }

    private static void check(boolean condition, String reason) {
        if (!condition) throw new AssertionError(reason);
    }
}
