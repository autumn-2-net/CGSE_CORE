// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;

/** A verified bill and a proof about the original stock have separate lifetimes. */
public final class PrimaryPositiveRefillTest {
    private static void check(boolean value, String message) { if (!value) throw new AssertionError(message); }
    private static PlanningBudget budget(long work) { return new PlanningBudget(0, work, 16L << 20, () -> false, System::nanoTime); }
    private static GraphRecipe<String> recipe(String id, Map<String, Long> in, Map<String, Long> out) {
        return new GraphRecipe<>(id, id, in.entrySet().stream().map(e -> new GraphRecipe.Slot<>(e.getKey(), e.getValue())).toList(), out);
    }

    private static void verify(GraphPlan<String> plan, Map<String, Long> stock) {
        check(plan != null && !plan.patternTimes().isEmpty(), "missing production word");
        var funded = plan.status().executable() ? plan : plan.fundedForVerification();
        PlanVerifier.verify(funded);
        PlanVerifier.verifyRuntimeInventory(funded);
        var flow = PrimitivePlanOracle.summary(plan.steps(), plan.recipes(), new IdentityHashMap<>());
        check(flow.delta().getOrDefault(plan.target(), BigInteger.ZERO).compareTo(BigInteger.valueOf(plan.amount())) >= 0,
                "target stock replaced production");
        var keys = new HashSet<>(plan.initialExact().keySet());
        keys.addAll(plan.missingExact().keySet());
        keys.addAll(flow.need().keySet());
        for (String key : keys) {
            BigInteger opening = plan.initialExact().getOrDefault(key, BigInteger.ZERO);
            check(opening.compareTo(flow.need().getOrDefault(key, BigInteger.ZERO)) >= 0, "unfunded prefix " + key);
            BigInteger gap = opening.subtract(BigInteger.valueOf(stock.getOrDefault(key, 0L))).max(BigInteger.ZERO);
            check(plan.missingExact().getOrDefault(key, BigInteger.ZERO).equals(gap), "wrong bill " + key);
        }
    }

    private static void originalSix() {
        var random = new Random(2992026); int cases = 0;
        for (int trial = 0; trial < 500; trial++) {
            var recipes = new ArrayList<GraphRecipe<String>>(); var stock = new HashMap<String, Long>();
            for (int i = 0; i < 6; i++) stock.put("k" + i, (long) random.nextInt(8));
            for (int i = 0; i < 8; i++) {
                var in = new LinkedHashMap<String, Long>(); var out = new LinkedHashMap<String, Long>();
                for (int j = 0; j < 1 + random.nextInt(2); j++) in.merge("k" + random.nextInt(6), 1L + random.nextInt(3), Long::sum);
                for (int j = 0; j < 1 + random.nextInt(2); j++) out.merge("k" + random.nextInt(6), 1L + random.nextInt(3), Long::sum);
                recipes.add(recipe("r" + i, in, out));
            }
            int amount = 1 + random.nextInt(6);
            if (!Set.of(151, 171, 291, 380, 414, 466).contains(trial)) continue;
            var b = budget(131072); var work = new GraphPlanningWork<>(new GraphCompiler<>(recipes), "k0", amount, stock, true, true, b).catalysts(CatalystPolicy.MINIMAL);
            try {
                long revision = 0;
                boolean paid = false;
                while (!work.step()) {
                    var state = work.latest();
                    if (state.revision() == revision) continue;
                    revision = state.revision();
                    if (state.plan() == null) continue;
                    verify(state.plan(), stock);
                    check(!paid || state.plan().status().executable(), "bill displaced a paid word");
                    paid |= state.plan().status().executable();
                }
                var answer = work.result();
                verify(answer, stock);
                check(!paid || answer.status().executable(), "lost paid result at terminal handoff");
                check(b.metrics().workLimitPerAccount() == 131072, "changed global work");
                if (answer.status().executable()) {
                    check(answer.missingExact().isEmpty() && !work.originalProofComplete(), "contradictory funded answer");
                } else if (!work.originalProofComplete()) {
                    check(answer.status().conditionalPreview() && answer.status().proof() == PlanningStatus.Proof.OPEN,
                            "unproved source failure became a proof");
                    var stop = b.nextMetrics().lastLimit();
                    check(stop != null && stop.limit() == PlanningStatus.Stop.SEARCH_LIMIT && b.remainingWork() == 0,
                            "abandoned the original stock frontier before its cap");
                }
            } finally { work.close(); }
            check(b.reservedBytes() == 0, "original trial leaked workspace"); cases++;
        }
        check(cases == 6, "original fixture coverage");
    }

    private static void reserve(GraphMode mode, boolean supplied) {
        var stock = supplied ? Map.of("raw", 1L) : Map.<String, Long>of();
        var compiler = new GraphCompiler<>(List.of(recipe("make", Map.of("raw", 1L), Map.of("T", 1L, "reserve", 1L))));
        var b = budget(131072);
        var work = new GraphPlanningWork<>(compiler, "T", 1, stock, Set.of(), Map.of("reserve", 1L),
                true, true, b, mode).catalysts(CatalystPolicy.MINIMAL);
        PlanningSnapshot<String> settled;
        try {
            while (!work.step()) {}
            var plan = work.result();
            verify(plan, stock);
            check(plan.seeds().equals(Map.of("reserve", 1L)), "explicit final reserve changed");
            check(plan.status().executable() == supplied && plan.missing().equals(supplied ? Map.of() : Map.of("raw", 1L)),
                    "incorrect paid or unpaid coproduct");
            boolean proof = !supplied && mode == GraphMode.FULL;
            settled = work.latest();
            check(work.originalProofComplete() == proof && settled.status().originalInfeasible() == proof, "wrong proof scope");
            if (!supplied) check(plan.status().conditionalPreview() != proof, "unscoped bill");
        } finally { work.close(); }
        check(work.latest() == settled && b.reservedBytes() == 0, "closed owner lost evidence or leaked");
    }

    private static void noTargetSupplyShortcut() {
        var b = budget(131072); var work = new GraphPlanningWork<>(new GraphCompiler<String>(List.of()), "T", 1, Map.of(), Set.of(), Map.of(), false, true, b).catalysts(CatalystPolicy.MINIMAL);
        try {
            while (!work.step()) {}
            check(!work.result().status().conditionalPreview() && work.latest().plan() == null, "target-only supply became manufacturing");
        } finally { work.close(); }
        check(b.reservedBytes() == 0, "empty domain leaked workspace");
    }

    private static void crossingWorkers() throws Exception {
        var recipes = new ArrayList<GraphRecipe<String>>();
        for (int i = 0; i < 2000; i++) recipes.add(recipe("chain" + i, Map.of("k" + i, 1L), Map.of("k" + (i + 1), 1L)));
        var executor = Executors.newSingleThreadExecutor();
        try {
            for (long cap : new long[] {2048, 500000}) {
                var b = budget(cap);
                var work = new GraphPlanningWork<>(new GraphCompiler<>(recipes), "k2000", 1, Map.of(),
                        false, true, b).catalysts(CatalystPolicy.MINIMAL);
                try {
                    check(!work.step(), "chain never yielded");
                    executor.submit(() -> { while (!work.step()) {} }).get(30, TimeUnit.SECONDS);
                    if (cap == 2048) {
                        check(work.latest().plan() == null && work.result().missingExact().isEmpty(), "partial chain published");
                    } else {
                        verify(work.result(), Map.of());
                        check(work.result().missing().equals(Map.of("k0", 1L)) &&
                                work.result().patternTimes().size() == recipes.size(), "migrated chain lost a producer");
                    }
                } finally { work.close(); }
                check(b.reservedBytes() == 0, "migrated work leaked");
            }
        } finally { executor.shutdownNow(); }
    }

    private static void normalizedFeasibleWins() {
        for (boolean preserve : List.of(false, true)) {
            var bad = new GraphRecipe<String>("bad", "bad", List.of(new GraphRecipe.Slot<>("T", 1), new GraphRecipe.Slot<>("absent", 1)), Map.of("T", 2L));
            var good = new GraphRecipe<String>("good", "good", List.of(new GraphRecipe.Slot<>("T", 1), new GraphRecipe.Slot<>("raw", 1)), Map.of("T", 2L));
            var stock = Map.of("T", 1L, "raw", 1L);
            var b = budget(8192);
            var work = new GraphPlanningWork<>(new GraphCompiler<>(List.of(bad, good)), "T", 1, stock, preserve, true, b).catalysts(CatalystPolicy.MINIMAL);
            try {
                while (!work.step()) {}
                check(work.result().status().executable() && work.result().patternTimes().equals(Map.of("good", 1L)),
                        "fully funded normalized production was lost behind the first missing source");
                verify(work.result(), stock);
            } finally { work.close(); }
            check(b.reservedBytes() == 0, "normalized execution leaked");
        }
        var grow = recipe("grow", Map.of("T", 1L, "raw", 1L), Map.of("T", 2L));
        var stock = Map.of("T", 1L);
        var b = budget(131072);
        var work = new GraphPlanningWork<>(new GraphCompiler<>(List.of(grow)), "T", 1, stock,
                false, true, b).catalysts(CatalystPolicy.MINIMAL);
        try {
            while (!work.step()) {
                var visible = work.latest().plan();
                if (visible != null) verify(visible, stock);
            }
            verify(work.result(), stock);
            check(work.result().missing().equals(Map.of("raw", 1L)), "unrebased target bill");
        } finally { work.close(); }
        check(b.reservedBytes() == 0, "target rebase leaked");
    }

    private static void defaultStockPolicy() {
        var ab = recipe("ab", Map.of("A", 1L, "R", 1L), Map.of("B", 1L));
        var ba = recipe("ba", Map.of("B", 1L), Map.of("A", 1L, "P", 1L));
        var seed = recipe("seed", Map.of("Q", 1L), Map.of("A", 1L));
        var b = budget(1_000_000);
        var work = new GraphPlanningWork<>(new GraphCompiler<>(List.of(ab, ba, seed)), "P", 9,
                Map.of("Q", 20L, "R", 9L), true, true, b);
        try {
            while (!work.step()) {}
            check(work.result().status().executable(), "default stock policy lost its existing bootstrap path");
            check(work.result().initial().getOrDefault("Q", 0L) == 1L, "manufactured extra catalysts");
            verify(work.result(), Map.of("Q", 20L, "R", 9L));
        } finally { work.close(); }
        check(b.reservedBytes() == 0, "stock-policy bootstrap leaked");
    }

    public static void main(String[] args) throws Exception {
        noTargetSupplyShortcut();
        for (var mode : GraphMode.values()) for (boolean supplied : List.of(true, false)) reserve(mode, supplied);
        normalizedFeasibleWins();
        defaultStockPolicy();
        crossingWorkers();
        originalSix();
    }
}
