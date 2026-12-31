// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicLong;

import static org.cgse.core.CountChainScheduleTest.check;
import static org.cgse.core.CountChainScheduleTest.recipe;

/** Only complete, funded words transfer their storage to the enclosing recovery. */
public final class CountRecoveryFuelTransferTest {
    private enum Outcome { WORD, UNKNOWN, NO_SEED, CANCEL, REJECT }
    private static final String GREEDY = "count_burn_greedy", FIXED = "count_burn_fixed";
    private static final String COUNTS = "count_burn_counts", ROUNDING = "count_burn_rounding";

    public static void main(String[] args) {
        widePricing();
        hotActivation();
        rankedBurns();
        for (boolean reverse : List.of(false, true)) {
            for (boolean joint : List.of(false, true)) {
                run(reverse, joint, 11, Set.of(), Outcome.NO_SEED);
                run(reverse, joint, 4, Set.of(), Outcome.UNKNOWN);
                run(reverse, joint, 5, Set.of(), Outcome.CANCEL);
                run(reverse, joint, 5, Set.of(), Outcome.REJECT);
                run(reverse, joint, 5, joint ? Set.of(COUNTS, ROUNDING) : Set.of(GREEDY, FIXED), Outcome.UNKNOWN);
            }
            // Saving 5 fuel for 3 catalyst leaves just one catalyst. We need
            // to save 6, so only the second route can be burned.
            run(reverse, false, 5, Set.of(FIXED), Outcome.UNKNOWN);
            run(reverse, false, 5, Set.of(GREEDY), Outcome.WORD);
            run(reverse, true, 5, Set.of(ROUNDING), Outcome.WORD);
            run(reverse, true, 5, Set.of(COUNTS), Outcome.WORD);
            run(reverse, false, 11, Set.of(FIXED), Outcome.WORD);
        }
        System.out.println("Fixed and joint fuel allocation, retirement, disabled services and interrupted lifts passed");
    }

    /** One catalyst can burn only once. Ties keep the first maximum in source order. */
    private static void rankedBurns() {
        var rows = new ArrayList<GraphRecipe<String>>();
        var stock = new LinkedHashMap<String, Long>();
        var deliver = new LinkedHashMap<String, Long>();
        long total = 0, best = 0;
        int first = -1;
        for (int i = 0; i < 129; i++) {
            long cost = 2 + i * 59 % 17;
            if (cost > best) { best = cost; first = i; }
            total += cost;
            stock.put("raw" + i, 1L);
            deliver.put("part" + i, 1L);
            rows.add(recipe("r" + i, Map.of("c", 1L, "raw" + i, 1L, "f", cost), Map.of("c", 1L, "part" + i, 1L)));
            rows.add(recipe("b" + i, Map.of("c", 1L, "raw" + i, 1L), Map.of("part" + i, 1L)));
        }
        rows.add(recipe("deliver", deliver, Map.of("g", 1L)));
        stock.put("c", 1L);
        stock.put("f", total - best);
        var b = CountChainScheduleTest.budget(() -> false).disableAlgorithms(Set.of(FIXED));
        var retained = new AtomicLong();
        try (var model = RecipeCountModel.forShell(rows, Map.of("g", BigInteger.ONE), stock, Set.of(), b);
             var fuel = CountRecoveryAllocationTest.compile(model, rows, b)) {
            var free = new LinkedHashMap<String, GraphRecipe<String>>();
            var steps = new ArrayList<PlanStep>();
            for (var row : fuel.recipes()) {
                free.put(row.id(), row);
                if (!row.id().equals("deliver")) steps.add(new PlanStep.Batch(row.id(), 1));
            }
            steps.add(new PlanStep.Batch("deliver", 1));
            var candidate = new GraphPlan<>("g", 1, false, new PlanStep.Sequence(steps), free, stock, Map.of(), Map.of(),
                    GraphPlan.Result.FEASIBLE, 0, 0);
            try (var fixed = fuel.fixed(candidate, retained::addAndGet)) {
                sliced(b, fixed::step, 2L * PlanningBudget.WORK_SCALE);
                var real = new LinkedHashMap<String, GraphRecipe<String>>();
                rows.forEach(row -> real.put(row.id(), row));
                var result = new GraphPlan<>("g", 1, false, fixed.result(), real, stock, Map.of(), Map.of(),
                        GraphPlan.Result.FEASIBLE, 0, 0);
                PlanVerifier.verify(result);
                PlanVerifier.verifyRuntimeInventory(result);
                check(result.patternTimes().getOrDefault("b" + first, 0L) == 1L, "Lost stable burn ranking");
            }
        } finally { b.release(retained.get()); }
        check(b.reservedBytes() == 0, "Ranked fuel trial leaked");
    }

    private static void hotActivation() {
        var rows = new ArrayList<GraphRecipe<String>>();
        rows.add(recipe("start", Map.of("raw", 1L), Map.of("joint", 1L)));
        for (int i = 0; i < 128; i++) rows.add(recipe("exit" + i, Map.of("joint", 1L),
                Map.of("g", 1L, "waste" + i, 1L)));
        var compiler = new GraphCompiler<>(rows);
        var b = CountChainScheduleTest.budget(() -> false);
        var stock = Map.of("raw", 1L);
        try (var model = RecipeCountModel.create(compiler, "g", 1, stock, Map.of(), Set.of(), Set.of(), false, b);
             var execution = CountExecution.deferred(model, b);
             var branch = new IntegerCountBranch<>(model, execution, "g", 1, stock, Map.of(), Set.of(),
                     false, false, b, 0, List.of())) {
            for (int i = 0; i < 2; i++) try (var warm = new CountMacroCompilation<>(model, b)) {
                while (!warm.step()) {}
                check(warm.view() == CountMacroCompilation.View.CONTRACTED && !warm.mayReturnInputs(),
                        "No-return eligibility missing");
            }
            try (var recovery = new CountRecovery<>(branch)) {
                long order = b.threadTicks(), start = b.serviceTicks();
                boolean hit = CountFrontierChecks.visit(b, 1, () -> {
                    check(!recovery.step(), "No derived candidate");
                    return compiler.recoveryTemplates.cacheMetrics().entry().hits() == 1;
                });
                check(hit && b.threadTicks() == order && b.serviceTicks() > start,
                        "A no-return template was searched for fuel pairs again");
            }
        }
        check(b.reservedBytes() == 0, "Hot recovery leaked");
    }

    private static void widePricing() {
        var sources = new LinkedHashMap<String, Long>();
        var stock = new LinkedHashMap<String, BigInteger>();
        for (int i = 0; i < 512; i++) {
            sources.put("raw" + i, 1L);
            stock.put("raw" + i, BigInteger.ONE);
        }
        stock.put("Aa", BigInteger.ONE.shiftLeft(70));
        stock.put("fuel", BigInteger.ONE.shiftLeft(80));
        var initial = PlanningInventory.exactSnapshot(stock);
        var returns = new LinkedHashMap<>(sources);
        returns.put("Aa", 1L); returns.put("fuel", 2L);
        var collision = new LinkedHashMap<>(sources);
        collision.put("BB", 1L);
        var burns = new LinkedHashMap<String, Long>();
        burns.put("Aa", 1L); burns.putAll(sources);
        var outputs = Map.of("g", 1L);
        var rows = List.of(recipe("return", returns, Map.of("g", 1L, "Aa", 1L)),
                recipe("@recovery_fuel/0", collision, outputs), recipe("burn", burns, outputs));
        check(collision.hashCode() == burns.hashCode() && !collision.equals(burns), "Expected colliding rows");
        var b = CountChainScheduleTest.budget(() -> false);
        try (var model = RecipeCountModel.forShell(rows, Map.of("g", BigInteger.ONE), initial, Set.of(), b)) {
            long before = b.reservedBytes();
            try (var suspended = new CountFuelCompilation<>(model, rows, b)) {
                check(!CountFrontierChecks.visit(b, 1, suspended::step), "Synchronous wide input discovery");
            }
            check(before == b.reservedBytes(), "Interrupted fuel compilation leaked");
            long pressure = b.availableBytes();
            b.reserve(pressure);
            try (var denied = CountRecoveryAllocationTest.compile(model, rows, b)) {
                check(denied == null, "Unfunded fuel compilation");
            } finally { b.release(pressure); }
            try (var build = new CountFuelCompilation<>(model, rows, b)) {
                sliced(b, build::step, PlanningBudget.WORK_SCALE);
                try (var fuel = build.take()) {
                    check(fuel != null && fuel.recipes().size() == 2 && fuel.recipes().get(0) == rows.get(1) &&
                            fuel.recipes().get(1).id().equals("@recovery_fuel/0/") &&
                            fuel.recipes().get(1).slots().equals(rows.get(2).slots()), "Digest treated as equality");
                    long held = b.reservedBytes();
                    try (var price = fuel.pricing()) {
                        check(!CountFrontierChecks.visit(b, 1, price::step) && price.recipes() == null && price.stock() == null,
                                "Unfinished pricing was published");
                    }
                    check(b.reservedBytes() == held, "Abandoned pricing leaked");
                    try (var price = fuel.pricing()) {
                        sliced(b, price::step, 2L * PlanningBudget.WORK_SCALE);
                        check(price.recipes().get(1).slots().equals(rows.get(0).slots()) &&
                                PlanningInventory.exactAmount(price.stock(), "fuel").equals(
                                        stock.get("fuel").add(stock.get("Aa").shiftLeft(1))) &&
                                PlanningInventory.exactAmount(initial, "fuel").equals(stock.get("fuel")),
                                "Pricing changed a slot or truncated exact stock");
                    }
                }
            }
            check(before == b.reservedBytes(), "Fuel snapshot leaked");
        }
        check(b.reservedBytes() == 0, "Wide pricing model leaked");
    }

    private static void sliced(PlanningBudget b, java.util.function.BooleanSupplier step, long max) {
        int turns = 0;
        boolean complete;
        do {
            long start = b.serviceTicks();
            complete = CountFrontierChecks.visit(b, 1, step);
            check(b.serviceTicks() - start <= max && ++turns < 20_000, "Wide port pass restarted or overran");
        } while (!complete);
        check(turns > 100, "Wide port pass did not yield");
    }

    private static void run(boolean reverse, boolean joint, long fuel, Set<String> disabled, Outcome expected) {
        var recipes = new ArrayList<>(List.of(
                recipe("r0", Map.of("C", 3L, "U", 1L, "F", 5L), Map.of("C", 3L, "X", 1L)),
                recipe("b0", Map.of("C", 3L, "U", 1L), Map.of("X", 1L)),
                recipe("r1", Map.of("C", 4L, "V", 1L, "F", 6L), Map.of("C", 4L, "Y", 1L)),
                recipe("b1", Map.of("C", 4L, "V", 1L), Map.of("Y", 1L)),
                recipe("deliver", Map.of("X", 1L, "Y", 1L), Map.of("G", 1L))));
        if (reverse) Collections.reverse(recipes);
        var stock = Map.of("C", 4L, "U", 1L, "V", 1L, "F", fuel);
        var budget = new PlanningBudget(0, 200_000, 1L << 20, () -> false, System::nanoTime).disableAlgorithms(disabled);
        budget.enableAlgorithmMetrics();
        var retained = new AtomicLong();
        try (var model = RecipeCountModel.forShell(recipes, Map.of("G", BigInteger.ONE), stock, Set.of(), budget);
             var allocation = CountRecoveryAllocationTest.compile(model, recipes, budget)) {
            var free = new LinkedHashMap<String, GraphRecipe<String>>();
            var steps = new ArrayList<PlanStep>();
            allocation.recipes().forEach(r -> free.put(r.id(), r));
            free.keySet().stream().filter(k -> !k.equals("deliver")).forEach(k -> steps.add(new PlanStep.Batch(k, 1)));
            steps.add(new PlanStep.Batch("deliver", 1));
            var plan = new GraphPlan<>("G", 1, false, new PlanStep.Sequence(steps), free, stock, Map.of(), Map.of(),
                    GraphPlan.Result.FEASIBLE, 0, 0);
            PlanVerifier.verify(plan);
            PlanVerifier.verifyRuntimeInventory(plan);
            if (expected == Outcome.NO_SEED) allocation.initialStock(Map.of("U", 1L, "V", 1L, "F", fuel));
            long pressure = fuel == 11 && expected == Outcome.WORD ? budget.availableBytes() - (5L << 10) : 0;
            budget.reserve(pressure);
            long base = budget.reservedBytes(), before = budget.searchWork();
            var reject = new IllegalStateException("closed owner");
            java.util.function.LongConsumer retain = bytes -> {
                if (expected == Outcome.REJECT) throw reject;
                check(bytes > 0 && retained.compareAndSet(0, bytes), "second or empty transfer");
            };
            try (var work = joint ? allocation.repair(plan, retain) : allocation.fixed(plan, retain)) {
                try {
                    while (!work.step()) {
                        check(work.result() == null && retained.get() == 0, "premature transfer");
                        if (expected == Outcome.CANCEL && budget.algorithmMetrics().algorithms().values().stream()
                                .anyMatch(a -> a.events().containsKey(AlgorithmEvent.CANDIDATE))) budget.cancel();
                    }
                    check(expected != Outcome.CANCEL && expected != Outcome.REJECT, "missed interruption");
                } catch (CancellationException cancelled) {
                    if (expected != Outcome.CANCEL) throw cancelled;
                } catch (IllegalStateException rejected) {
                    if (rejected != reject) throw rejected;
                }
                boolean success = expected == Outcome.WORD;
                check((work.result() != null) == success && (retained.get() != 0) == success, "partial lift " + expected);
                check(budget.reservedBytes() == base + retained.get(), "retained private allocation on completion");
                check(plan.knownPatternTimes() == null, "populated an unowned plan index");
                var usage = budget.algorithmMetrics().algorithms();
                check(Collections.disjoint(usage.keySet(), disabled), "disabled service started");
                if (disabled.size() == 2) check(budget.searchWork() == before, "indexed a disabled program");
                if (success) {
                    String producer = budget.sourceOf(work.result());
                    check(producer != null && usage.get(producer).events().getOrDefault(AlgorithmEvent.CANDIDATE, 0L) == 1,
                            "lost or duplicate producer " + producer);
                    if (joint) {
                        // Each route has a run and a burn column, and at
                        // least the two-term constraint burns <= runs.
                        int n = free.size() - 1;
                        check(usage.get(producer).peakVisitBytes() >= CountLcg.workspaceBytes(2 * n, n, 2L * n),
                                "joint trail allocated outside its service");
                    } else if (fuel == 5) {
                        check(usage.get(FIXED).peakVisitBytes() > 0, "fixed solver setup escaped accounting");
                    }
                    var real = new LinkedHashMap<String, GraphRecipe<String>>();
                    recipes.forEach(r -> real.put(r.id(), r));
                    var verified = new GraphPlan<>("G", 1, false, work.result(), real, stock, Map.of(), Map.of(),
                            GraphPlan.Result.FEASIBLE, 0, 0);
                    PlanVerifier.verify(verified);
                    PlanVerifier.verifyRuntimeInventory(verified);
                }
                long after = budget.searchWork();
                check(work.step() && after == budget.searchWork(), "restarted terminal allocation");
            } finally {
                budget.release(pressure);
            }
        } finally {
            budget.release(retained.get());
        }
        check(budget.reservedBytes() == 0, "fuel accounting leaked");
    }
}
