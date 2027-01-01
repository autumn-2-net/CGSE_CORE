// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;

/** A physical cut can precede the target firing by several funded transfers. */
public final class RegenerativePeriodTest {
    private static final long ROUNDS = (1L << 39) + 1, AMOUNT = 4 * ROUNDS;
    private static GraphRecipe<String> row(String id, String from, long n, Map<String, Long> outputs) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(from, n)), outputs);
    }

    private static List<GraphRecipe<String>> recipes() {
        var rows = new ArrayList<GraphRecipe<String>>();
        rows.add(row("drain", "T", 6, Map.of("T", 1L, "U", 2L)));
        rows.add(new GraphRecipe<>("make", "make", List.of(new GraphRecipe.Slot<>("L", 6),
                new GraphRecipe.Slot<>("R", 3), new GraphRecipe.Slot<>("die", 1)), Map.of("T", 19L, "die", 1L)));
        rows.add(row("left", "U", 1, Map.of("M", 1L)));
        rows.add(row("shape", "M", 1, Map.of("X", 1L)));
        rows.add(row("finish", "X", 1, Map.of("L", 2L)));
        rows.add(row("right", "U", 1, Map.of("R", 1L)));
        for (int i = 0; i < 6; i++) rows.add(row("refund" + i, "T", 8, Map.of("T", 1L, "dust" + i, 1L)));
        return rows;
    }

    // M -> X -> 2L, then one make, three drains and six uses of U.
    // Restore M, L, R and the die, gaining exactly 19 - 3*5 = 4 T.
    // Before the first make there is no T or U. L + 2X + 2M cannot
    // increase, so the deficient opening really does require a purchase.
    private static long run(int offset, boolean paid, boolean previews, boolean migrate,
                            PlanningStatus.Stop interrupt) throws Exception {
        var rows = recipes();
        Collections.rotate(rows, offset);
        var order = new GraphCompiler<>(rows);
        var stock = Map.of("L", paid ? 3L : 4L, "R", 3L, "M", 1L, "die", 1L);
        var budget = new PlanningBudget(0, 131072, 131072, 8192, 16L << 20, () -> false, System::nanoTime);
        var other = migrate ? Executors.newSingleThreadExecutor() : null;
        var work = new GraphPlanningWork<>(order, new String("T"), AMOUNT, stock, true, true, budget)
                .missingPreview(previews);
        try {
            int turns = 0;
            GraphPlan<String> result = null;
            while (!(other != null && (++turns & 1) == 1 ? other.submit(work::step).get() : work.step())) {
                var offered = work.latest().plan();
                if (offered == null || interrupt == null) continue;
                if (paid && !offered.missingExact().equals(Map.of("L", BigInteger.ONE))) continue;
                if (!paid && !offered.status().executable()) continue;
                long before = budget.nodes();
                result = work.limited(new PlanningBudget.Exhausted(interrupt));
                if (budget.nodes() != before) throw new AssertionError("Charged after stop");
                break;
            }
            if (result == null) {
                if (interrupt != null) throw new AssertionError("No early receipt");
                result = work.result();
            }
            if (result.amount() != AMOUNT || result.status().executable() == paid ||
                    !result.missingExact().equals(paid ? Map.of("L", BigInteger.ONE) : Map.of()) ||
                    work.originalProofComplete() != paid)
                throw new AssertionError(offset + " paid=" + paid + " " + result.status() + result.missingExact());
            var funded = paid ? result.fundedForVerification() : result;
            PlanVerifier.verify(funded);
            PlanVerifier.verifyRuntimeInventory(funded);
            if (!result.seeds().equals(Map.of("die", 1L, "M", 1L, "L", 4L, "R", 3L)))
                throw new AssertionError("Incorrect returns " + result.seeds());
            return budget.searchWork();
        } finally {
            if (other != null) other.shutdownNow();
            work.close();
            if (budget.reservedBytes() != 0) throw new AssertionError("Leaked " + budget.reservedBytes());
        }
    }

    private static void boundaries() {
        var b = new PlanningBudget(0, 131072, () -> false);
        var empty = new GraphCompiler<String>(List.of());
        if (FirstSupply.begin(empty, "idle", Map.of(), empty.compile("idle", Map.of(), Set.of(), b), b) != null)
            throw new AssertionError("No suppliers");
        var mixed = recipes();
        mixed.add(row("alternative", "raw", 1, Map.of("T", 5L)));
        try (var search = FirstProduction.begin(new GraphCompiler<>(mixed), "T", Map.of(), Set.of(), Set.of(), b)) {
            while (!search.step()) {}
            if (search.anchor() != null || search.blocked()) throw new AssertionError("Multiple first suppliers");
        }
        var costly = row("start", "A", Long.MAX_VALUE, Map.of("T", 7L));
        var rows = List.of(costly, row("feedback", "T", 3, Map.of("A", 1L)));
        var compiler = new GraphCompiler<>(rows);
        var graph = compiler.compile("T", Map.of(), Set.of(), b);
        try (var trial = RegenerativePeriod.tryBegin(compiler, graph, costly, "T", 12, Map.of(), Set.of(),
                true, true, b, System.nanoTime())) {
            while (!trial.step()) {}
            if (trial.result() != null) throw new AssertionError("Unrepresentable demand became a schedule");
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Opening reservation leaked " + b.reservedBytes());
    }

    private static void joint(long held, long delivery, boolean keep, long batches, long charges) {
        var rule = new GraphRecipe<>("fire", "fire", List.of(new GraphRecipe.Slot<>("A", 2),
                new GraphRecipe.Slot<>("B", 3), new GraphRecipe.Slot<>("die", 1)),
                Map.of("T", 10L, "die", 1L));
        // One T debit makes both lots. Pricing A and B independently
        // would incorrectly spend 16 T instead of 8 in each round.
        var feed = row("feed", "T", 8, Map.of("A", 2L, "B", 3L));
        var inventory = Map.of("A", 2 * held, "B", 3 * held, "die", 1L);
        var b = new PlanningBudget(0, 131072, () -> false);
        var compiler = new GraphCompiler<>(List.of(rule, feed));
        var graph = compiler.compile("T", Map.of(), Set.of(), b);
        try (var trial = RegenerativePeriod.tryBegin(compiler, graph, rule, "T", delivery, inventory,
                Set.of(), keep, true, b, System.nanoTime())) {
            while (!trial.step()) {}
            var plan = trial.result();
            if (plan == null || !plan.status().executable()) throw new AssertionError("Missing joint schedule");
            var counts = plan.patternTimesExact();
            if (!BigInteger.valueOf(batches).equals(counts.get("fire")) ||
                    !BigInteger.valueOf(charges).equals(counts.getOrDefault("feed", BigInteger.ZERO)))
                throw new AssertionError("Unnecessary regeneration " + counts);
            PlanVerifier.verify(plan);
            PlanVerifier.verifyRuntimeInventory(plan);
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Leaked product balances");
    }

    public static void main(String[] args) throws Exception {
        boundaries();
        joint(1, 1000, true, 500, 500);
        joint(21, 1000, true, 420, 400);
        joint(101, 1000, true, 100, 0);
        joint(100, 1000, false, 100, 0);
        joint(1, Long.MAX_VALUE, true, Long.MAX_VALUE / 2 + 1, Long.MAX_VALUE / 2 + 1);
        for (int offset : new int[]{0, 4, -1}) {
            run(offset, false, true, false, null);
            run(offset, false, false, false, null);
            long work = run(offset, true, true, false, null);
            if (work != run(offset, true, true, true, null)) throw new AssertionError("Worker-dependent price");
        }
        for (var reason : List.of(PlanningStatus.Stop.MEMORY_LIMIT, PlanningStatus.Stop.SEARCH_LIMIT)) {
            run(0, false, true, false, reason);
            run(0, true, true, false, reason);
        }
    }
}
