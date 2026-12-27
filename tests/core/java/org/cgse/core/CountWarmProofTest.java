// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;
import java.util.*;
import java.util.function.LongSupplier;

/** A genuinely revalidated empty conflict already closes the original count model. */
public final class CountWarmProofTest {
    private static final int WIDE = 1_000_000;
    private static final class Clock implements LongSupplier {
        PlanningBudget b;
        boolean stop;
        @Override public long getAsLong() {
            if (b != null && b.diagnostics().contains("count_session@")) stop = true;
            return stop ? 2_000_000_000L : 1L;
        }
    }

    private static PlanningBudget budget(long work, Clock timer, boolean next) {
        return new PlanningBudget(50, work, WIDE, 8192, 16L << 20, () -> false, timer, next);
    }

    private static void solve(GraphCompiler<String> c, PlanningBudget b, boolean replenished) {
        try (var s = new IntegerCountSearch<>(c, "plate", 1, replenished ? Map.of("ore", 1L) : Map.of(),
                Map.of(), Set.of(), Set.of(), false, false, b, 0)) {
            while (!s.step()) {}
            if (replenished) {
                if (s.infeasible() || s.result() == null || !s.result().feasible())
                    throw new AssertionError("changed ore inventory must invalidate the old contradiction");
            } else if (s.result() != null || !s.infeasible()) throw new AssertionError("lost full count proof");
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("leak " + b.reservedBytes());
        }
    }

    public static void main(String[] args) {
        for (String mode : args.length == 0 ? "control work workold clock clockold short positive".split(" ") : args)
            sample(mode);
    }

    private static void sample(String mode) {
        boolean next = !mode.contains("old");
        var c = new GraphCompiler<>(List.of(new GraphRecipe<>("press", "press",
                List.of(new GraphRecipe.Slot<>("ore", 1)), Map.of("plate", 1L))));
        // Actual production handoff, no insertion into the compiler's session table.
        solve(c, budget(WIDE, new Clock(), next), false);
        if (c.countSessions.cacheMetrics().entries() == 0) throw new AssertionError("first search did not cache a proof");
        long paid = 0;
        for (int i = 0; i < 2; i++) {
            var account = budget(WIDE, new Clock(), next);
            try (var model = RecipeCountModel.create(c, "plate", 1, Map.of(), Map.of(), Set.of(), Set.of(), false, account)) {
                var saved = c.countSessions.reuse(model, account);
                if (saved.stream().noneMatch(f -> f.assumptions().isEmpty()))
                    throw new AssertionError("expected the original empty contradiction");
                var proof = new CountProof.Certificate("ore_balance", 1, model.constraints.stream().map(CountProof::row).toList(),
                        List.of(List.of()), List.of(), true);
                if (CountProof.verify(proof, WIDE) != CountProof.Verdict.VERIFIED) throw new AssertionError("invalid fixture");
                paid = account.searchWork();
            }
            if (account.reservedBytes() != 0) throw new AssertionError("calibration leak");
        }
        var timer = new Clock();
        boolean shortByOne = mode.startsWith("short"), positive = mode.startsWith("positive");
        long allowance = shortByOne ? paid - 1 : mode.startsWith("work") ? paid : WIDE;
        var b = budget(allowance, timer, next);
        if (mode.startsWith("clock")) timer.b = b;
        try {
            solve(c, b, positive);
        } catch (PlanningBudget.Exhausted limit) {
            if (shortByOne && limit.limit() == PlanningBudget.Limit.SEARCH_LIMIT &&
                    !b.diagnostics().contains("count_session@")) return;
            throw limit;
        }
        if (shortByOne || !positive && !b.diagnostics().contains("count_session@"))
            throw new AssertionError("missed the exact support boundary");
    }
}
