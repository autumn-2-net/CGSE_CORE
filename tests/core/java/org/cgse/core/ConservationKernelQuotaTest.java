// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.*;

/** Matching a basis is cache work. Current stock validation still consumes
 * search work. A nonportable donor cannot shorten the cold proof's budget. */
public final class ConservationKernelQuotaTest {
    private record Result(boolean blocked, long ticks) {}

    public static void main(String[] args) {
        var rows = recipes();
        long cold = solve(start(rows, false), "C", 4_000_000, 0, false).ticks;
        for (boolean withDonor : new boolean[]{false, true}) {
            var full = solve(start(rows, withDonor), "C", 4_000_000, 0, false);
            check(full.blocked, "Missing exact A+C conservation proof");
            check(full.ticks == cold, "A partial basis was searched ahead of the complete target proof");
            long units = (full.ticks + PlanningBudget.WORK_SCALE - 1) / PlanningBudget.WORK_SCALE;
            for (long cache : new long[]{0, 4_000_000}) {
                var compiler = start(rows, withDonor);
                // A repeated lookup asks the compiler to retain a complete basis.
                check(ConservationCacheChecks.read(compiler, "C") == null, "Unexpected target basis");
                var sliced = solve(compiler, "C", units, cache, true);
                check(sliced.equals(full), "One-unit turns changed exact work: " + full + " / " + sliced);
                check((ConservationCacheChecks.read(compiler, "C") != null) == (cache != 0), "Preparation scope lost");
                if (withDonor) check(compiler.cacheMetrics().caches().get("conservation_overlap").hits() > 0, "No donor");
                var shortRun = start(rows, withDonor);
                try {
                    solve(shortRun, "C", units - 1, cache, true);
                    throw new AssertionError("Global limit did not interrupt proof");
                } catch (PlanningBudget.Exhausted expected) {
                    check(shortRun.cacheMetrics().caches().get("quantity_certificate").entries() == 0, "Partial validation published a proof");
                }
            }
            System.out.println("Exact proof with donor=" + withDonor + " required " + full.ticks + " ticks");
        }
    }

    private static GraphCompiler<String> start(List<GraphRecipe<String>> rows, boolean donor) {
        var compiler = new GraphCompiler<>(rows);
        if (donor) {
            for (int i = 0; i < 2; i++)
                check(!solve(compiler, "B", 4_000_000, 4_000_000, false).blocked, "B is already in stock");
            check(ConservationCacheChecks.read(compiler, "B") != null, "Donor was not captured");
        }
        return compiler;
    }

    private static List<GraphRecipe<String>> recipes() {
        var rows = new ArrayList<GraphRecipe<String>>();
        var pair = new LinkedHashMap<String, Long>(); pair.put("B", 1L); pair.put("C", 1L);
        rows.add(new GraphRecipe<>("split", "split", List.of(new GraphRecipe.Slot<>("A0", 1)), pair));
        rows.add(new GraphRecipe<>("join", "join", List.of(new GraphRecipe.Slot<>("B", 1), new GraphRecipe.Slot<>("C", 1)), Map.of("A0", 1L)));
        int n = 32;
        for (int i = 0; i < n; i++) rows.add(new GraphRecipe<>("ring" + i, "ring" + i,
                List.of(new GraphRecipe.Slot<>("A" + i, 1)), Map.of("A" + ((i + 1) % n), 1L)));
        var random = new Random(2026101411L);
        for (int i = 0; i < n; i++) {
            var slots = new ArrayList<GraphRecipe.Slot<String>>(); var outputs = new LinkedHashMap<String, Long>();
            for (int j = 0; j < 4; j++) {
                slots.add(new GraphRecipe.Slot<>("A" + random.nextInt(n), 1));
                outputs.merge("A" + random.nextInt(n), 1L, Long::sum);
            }
            rows.add(new GraphRecipe<>("mix" + i, "mix" + i, slots, outputs));
        }
        return rows;
    }

    private static Result solve(GraphCompiler<String> compiler, String target, long units, long cache, boolean sliced) {
        var budget = new PlanningBudget(0, units, 4_000_000, cache, 64L << 20, () -> false, System::nanoTime);
        try (var analysis = new ConservationAnalysis<>(compiler, target, 1, Map.of("B", 5L), Set.of(), Map.of(), Set.of(), budget)) {
            if (sliced) while (!CountFrontierChecks.visit(budget, 1, analysis::step)) {}
            else while (!analysis.step()) {}
            return new Result(analysis.blocked(), budget.searchTicks());
        } finally { check(budget.reservedBytes() == 0, "Boundary analysis leaked workspace"); }
    }
    private static void check(boolean condition, String message) { if (!condition) throw new AssertionError(message); }
}
