// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** Parallel survivors are checked against the actual stock, including on interruption. */
public final class ProgramPortfolioTest {
    private static GraphRecipe<String> convert(String in, String out) {
        return new GraphRecipe<>(in, in, List.of(new GraphRecipe.Slot<>(in, 1L)), Map.of(out, 1L));
    }

    private static final List<GraphRecipe<String>> rules = List.of(
            convert("a", "b"), convert("b", "a"), convert("ore", "goal"));
    private static final Map<String, GraphRecipe<String>> recipes = Map.of(
            "a", rules.get(0), "b", rules.get(1), "ore", rules.get(2));

    private static final class Work implements PlanningScheduler.Work<GraphPlan<String>> {
        private final PlanningBudget budget;
        private final Map<String, Long> stock;
        private final PlanChannel<String> channel = new PlanChannel<>(1);
        private final GraphPlan<String> original;
        private final ProgramPortfolio<String> programs;

        Work(PlanningBudget budget, boolean supply) {
            this.budget = budget;
            stock = supply ? Map.of("ore", 1L) : Map.of();
            var batches = new ArrayList<PlanStep>();
            for (int i = 0; i < 6; i++) {
                batches.add(new PlanStep.Batch("a", 1));
                batches.add(new PlanStep.Batch("b", 1));
            }
            batches.add(new PlanStep.Batch("ore", 1));
            var start = Map.of("a", 1L, "ore", 1L);
            original = new GraphPlan<>("goal", 1, false, new PlanStep.Sequence(batches), recipes,
                    start, Map.of(), supply ? Map.of("a", 1L) : start, GraphPlan.Result.INCOMPLETE_MODEL, 0, 0);
            check(original);
            channel.select(original);
            programs = new ProgramPortfolio<>(budget, new GraphCompiler<>(rules), channel,
                    stock, Set.of(), Map.of(), true, CatalystPolicy.MINIMAL, System.nanoTime());
            programs.observe(original);
        }

        void check(GraphPlan<String> plan) {
            var funded = plan.fundedForVerification();
            PlanVerifier.verify(funded);
            PlanVerifier.verifyRuntimeInventory(funded);
            var inventory = new HashMap<>(stock);
            plan.missing().forEach((key, n) -> inventory.merge(key, n, Math::addExact));
            fire(plan.steps(), inventory);
            if (inventory.getOrDefault("goal", 0L) < 1) throw new AssertionError("Delivery");
            if (plan.feasible() != plan.missingExact().isEmpty()) throw new AssertionError("False funding");
        }

        private void fire(PlanStep step, Map<String, Long> inventory) {
            if (step instanceof PlanStep.Batch batch) {
                var rule = recipes.get(batch.recipe());
                if (inventory.merge(batch.recipe(), -batch.runs(), Math::addExact) < 0)
                    throw new AssertionError("Unfunded firing");
                inventory.merge(rule.outputs().keySet().iterator().next(), batch.runs(), Math::addExact);
            } else if (step instanceof PlanStep.Repeat repeat) {
                for (long r = 0; r < repeat.times(); r++) fire(repeat.body(), inventory);
            } else for (var child : ((PlanStep.Sequence) step).children()) fire(child, inventory);
        }

        public boolean advance(PlanningScheduler.Slice slice) {
            while (slice.nextUncharged()) {
                if (programs.primary(slice, false)) return true;
                if (waitingFor() != null) break;
            }
            return false;
        }

        public CompletableFuture<?> waitingFor() { return programs.waitingFor(); }
        public GraphPlan<String> result() { return channel.settle(programs.retained(original)); }
        public GraphPlan<String> limited(PlanningBudget.Exhausted limit) { return result(); }
        public void close() { programs.close(); }
    }

    private static void run(PlanningScheduler pool, long steps, long bytes, boolean supply, boolean finish) throws Exception {
        var budget = new PlanningBudget(0, steps, bytes, () -> false, System::nanoTime);
        var work = new Work(budget, supply);
        var result = pool.submit(work, budget).get(10, TimeUnit.SECONDS);
        work.check(result);
        if (work.channel.latest().plan() != result || budget.reservedBytes() != 0)
            throw new AssertionError("Result or workspace at " + steps + "/" + bytes);
        if (budget.peakBytes() > bytes) throw new AssertionError("Memory limit");
        if (finish && (!result.patternTimesExact().keySet().equals(Set.of("ore")) ||
                result.feasible() != supply || !result.missing().equals(supply ? Map.of() : Map.of("ore", 1L))))
            throw new AssertionError("Unused circulation was paid for " + result.missing());
    }

    private static void interruptionSweep() {
        int completed = 0, changed = 0;
        for (int limit = 1; limit <= 600; limit++) {
            var budget = new PlanningBudget(0, limit, 8L << 20, () -> false, System::nanoTime);
            var work = new Work(budget, true);
            boolean published = false;
            try {
                while (!work.programs.primary(null, false)) {
                    var paid = work.channel.latest().plan();
                    if (published && !paid.feasible()) throw new AssertionError("Rolled back paid execution");
                    published |= paid.feasible();
                }
                completed++;
            } catch (PlanningBudget.Exhausted stop) {
                if (stop.limit() != PlanningBudget.Limit.SEARCH_LIMIT) throw stop;
            } finally {
                var plan = work.result();
                work.check(plan);
                if (published && !plan.feasible()) throw new AssertionError("Lost improvement at " + limit);
                if (plan.feasible()) changed++;
                work.close();
                if (budget.reservedBytes() != 0) throw new AssertionError("Leak at " + limit);
            }
        }
        if (changed == 0 || completed >= changed)
            throw new AssertionError("Did not interrupt after a successful improvement: " + completed + "/" + changed);
    }

    public static void main(String[] args) throws Exception {
        interruptionSweep();
        for (int n : new int[]{1, 3}) for (int turn : new int[]{1, 128}) {
            try (var pool = new PlanningScheduler(n, 4, turn, 1_000_000L)) {
                for (boolean supply : List.of(false, true)) {
                    for (int bound : new int[]{1, 32, 100, 180, 340, 1000, 100_000})
                        run(pool, bound, 8L << 20, supply, bound == 100_000);
                    for (int bytes : new int[]{1, 2048, 8192, 16384})
                        run(pool, 100_000, bytes, supply, false);
                }
            }
        }
        System.out.println("ProgramPortfolioTest: physical replay of 88 deliveries and previews");
    }
}
