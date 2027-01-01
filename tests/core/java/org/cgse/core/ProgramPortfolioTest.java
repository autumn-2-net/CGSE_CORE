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
                    start, Map.of(), supply ? Map.of("a", 1L) : start, PlanningStatus.refill(false).in(PlanningStatus.Model.INCOMPLETE), 0, 0);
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
            if (plan.status().executable() != plan.missingExact().isEmpty()) throw new AssertionError("False funding");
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
        public GraphPlan<String> result() { return channel.settle(programs.retained(original), PlanningStatus.Stop.COMPLETED, PlanningStatus.Model.COMPLETE); }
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
                result.status().executable() != supply || !result.missing().equals(supply ? Map.of() : Map.of("ore", 1L))))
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
                    if (published && !paid.status().executable()) throw new AssertionError("Rolled back paid execution");
                    published |= paid.status().executable();
                }
                completed++;
            } catch (PlanningBudget.Exhausted stop) {
                if (stop.limit() != PlanningStatus.Stop.SEARCH_LIMIT) throw stop;
            } finally {
                var plan = work.result();
                work.check(plan);
                if (published && !plan.status().executable()) throw new AssertionError("Lost improvement at " + limit);
                if (plan.status().executable()) changed++;
                work.close();
                if (budget.reservedBytes() != 0) throw new AssertionError("Leak at " + limit);
            }
        }
        if (changed == 0 || completed >= changed)
            throw new AssertionError("Did not interrupt after a successful improvement: " + completed + "/" + changed);
    }

    // An expanding byproduct cycle can run with only one starter.
    // A count-preserving reorder must also respect the requested paid waves.
    private static int[] waves(int parallelism) {
        var recipes = List.of(
                new GraphRecipe<>("wet", "wet", List.of(
                        new GraphRecipe.Slot<>("raw", 1), new GraphRecipe.Slot<>("water", 1000)),
                        Map.of("wet", 1L)),
                new GraphRecipe<>("finish", "finish", List.of(new GraphRecipe.Slot<>("wet", 1)),
                        Map.of("product", 1L, "water", 2000L)));
        var b = new PlanningBudget(0, 10_000, () -> false);
        var work = new GraphPlanningWork<>(new GraphCompiler<>(recipes), "product", 9,
                Map.of("raw", 9L, "water", Long.MAX_VALUE), true, true, b)
                .catalysts(new CatalystPolicy(parallelism, 0));
        try {
            while (!work.step()) {}
            var plan = work.result();
            PlanVerifier.verify(plan);
            PlanVerifier.verifyRuntimeInventory(plan);
            if (plan.initial().getOrDefault("water", 0L) != parallelism * 1000L)
                throw new AssertionError("Wrong starter stock for " + parallelism + " lanes " + plan.initial());
            var providers = Map.of("wet", new JitMachineSimulation.Provider("wet", 3, 1, n -> 20, 0),
                    "finish", new JitMachineSimulation.Provider("finish", 3, 1, n -> 20, 0));
            int[] ticks = new int[GraphJobRuntime.Backend.values().length];
            for (var backend : GraphJobRuntime.Backend.values()) {
                var result = new JitMachineSimulation(plan, backend, providers).run(16, 2_000, 23);
                ticks[backend.ordinal()] = result.ticks();
                if (!result.refunds().equals(Map.of("water", (9L + parallelism) * 1000)))
                    throw new AssertionError("Lost water after reload " + result.refunds());
            }
            return ticks;
        } finally {
            work.close();
            if (b.reservedBytes() != 0) throw new AssertionError("wave workspace");
        }
    }

    // A chain of carry operations has exponentially many firings but a
    // short recursive word. A paid plan must stay cheap when offered to
    // a size-only improvement, including with a different recipe order.
    private static void sharedOrder(int width, boolean reverse) {
        var rules = new ArrayList<GraphRecipe<String>>();
        var stock = new LinkedHashMap<String, Long>();
        stock.put("fuel", (1L << width) - 1);
        var finish = new ArrayList<GraphRecipe.Slot<String>>();
        for (int bit = 0; bit < width; bit++) {
            var inputs = new ArrayList<GraphRecipe.Slot<String>>();
            var outputs = new LinkedHashMap<String, Long>();
            for (int lower = 0; lower < bit; lower++) {
                inputs.add(new GraphRecipe.Slot<>("set" + lower, 1));
                outputs.put("clear" + lower, 1L);
            }
            stock.put("clear" + bit, 1L);
            inputs.add(new GraphRecipe.Slot<>("clear" + bit, 1));
            inputs.add(new GraphRecipe.Slot<>("fuel", 1));
            outputs.put("set" + bit, 1L);
            finish.add(new GraphRecipe.Slot<>("set" + bit, 1));
            rules.add(new GraphRecipe<>("bit" + bit, "bit" + bit, inputs, outputs));
        }
        rules.add(new GraphRecipe<>("finish", "finish", finish, Map.of("product", 1L)));
        if (reverse) Collections.reverse(rules);
        long work = 1_500_000;
        var budget = new PlanningBudget(0, work, () -> false);
        var plan = new GraphPlanner<>(new GraphCompiler<>(rules)).plan("product", 1, stock, false, true, budget);
        if (!plan.status().executable() || !plan.missingExact().isEmpty() || budget.reservedBytes() != 0)
            throw new AssertionError("Lost carry plan or retained workspace");
        PlanVerifier.verify(plan);
        PlanVerifier.verifyRuntimeInventory(plan);
        for (int bit = 0; bit < width; bit++)
            if (!java.math.BigInteger.ONE.shiftLeft(width - bit - 1).equals(plan.patternTimesExact().get("bit" + bit)))
                throw new AssertionError("Incorrect carry count at bit " + bit);
        if (budget.searchWork() >= work)
            throw new AssertionError("Materialized recursive order at width " + width + ", cost " + budget.searchWork());
    }

    private static void isolatedTransforms() {
        for (var enabled : List.of(false, true)) {
            var budget = new PlanningBudget(0, 100_000, 8L << 20, () -> false, System::nanoTime);
            budget.enableAlgorithmMetrics();
            budget.disableAlgorithms(enabled ? Set.of("graph.program.factor", "graph.program.order") :
                    Set.of("graph.program.factor", "graph.program.order", "graph.program.trim"));
            var work = new Work(budget, true);
            try {
                while (!work.programs.primary(null, false)) budget.checkCancellation();
                var actual = work.result();
                work.check(actual);
                if (enabled) {
                    if (!actual.status().executable() || !"graph.program.trim".equals(budget.sourceOf(actual)))
                        throw new AssertionError("Lost trim witness or attribution");
                } else if (!PlanRetention.sameArchive(actual, work.original) || actual.status().executable())
                    throw new AssertionError("Disabled optimization changed original witness");
            } finally {
                work.close();
            }
            if (budget.reservedBytes() != 0) throw new AssertionError("Transform leak");
        }
    }

    // Removing a useless circulation from one route does not dominate a
    // different raw material. A sibling can arrive after the edit was queued.
    private static void archiveAfterTrim(Map<String, Long> stock, boolean late) {
        var budget = new PlanningBudget(0, 100_000, 8L << 20, () -> false, System::nanoTime);
        boolean funded = stock.containsKey("ore");
        boolean clearsDeficit = funded && !stock.containsKey("a");
        var catalog = new ArrayList<>(rules);
        var opening = Map.of("a", 1L, "ore", 1L);
        var bill = clearsDeficit ? Map.of("a", 1L) : funded ? Map.<String, Long>of() : opening;
        var original = new GraphPlan<>("goal", 1, false, new PlanStep.Sequence(List.of(
                new PlanStep.Batch("a", 1), new PlanStep.Batch("b", 1), new PlanStep.Batch("ore", 1))),
                recipes, opening, Map.of(), bill,
                bill.isEmpty() ? PlanningStatus.funded() : PlanningStatus.refill(false).in(PlanningStatus.Model.INCOMPLETE), 0, 0);
        PlanVerifier.verify(original.fundedForVerification());
        var options = new ArrayList<GraphPlan<String>>();
        for (String material : List.of("alt", "extra")) {
            var other = convert(material, "goal");
            catalog.add(other);
            boolean ready = stock.containsKey(material);
            var choice = new GraphPlan<>("goal", 1, false, new PlanStep.Batch(material, 1), Map.of(material, other),
                    other.inputs(), Map.of(), ready ? Map.of() : other.inputs(),
                    ready ? PlanningStatus.funded() : PlanningStatus.refill(false).in(PlanningStatus.Model.INCOMPLETE), 0, 0);
            PlanVerifier.verify(choice.fundedForVerification());
            options.add(choice.withSeedOptimality(new GraphPlan.SeedOptimality(0, 0, true, true, !ready)));
        }
        var channel = new PlanChannel<String>(1);
        // A projected choice may be retained but cannot regain its old proof.
        var initial = original.comparedAlternatives(clearsDeficit ? ReceiptOptions.restricted(options)
                : ReceiptOptions.copy(List.of(options.get(0))));
        var updated = late ? original.withAlternatives(List.of(options.get(1))) : initial.withLimitedAlternatives();
        channel.select(initial);
        try (var trials = new ProgramPortfolio<>(budget, new GraphCompiler<>(catalog), channel,
                stock, Set.of(), Map.of(), true, CatalystPolicy.MINIMAL, System.nanoTime())) {
            trials.observe(initial);
            channel.select(updated);
            trials.observe(updated);
            while (!trials.primary(null, false)) budget.checkCancellation();
            var visible = channel.latest().plan();
            long work = budget.searchWork();
            var result = channel.settle(trials.retained(updated), PlanningStatus.Stop.COMPLETED, PlanningStatus.Model.COMPLETE);
            if (work != budget.searchWork()) throw new AssertionError("Settlement restarted search");
            for (var plan : List.of(visible, result)) {
                if (!plan.initial().equals(Map.of("ore", 1L)) || plan.status().executable() != funded ||
                        plan.seedOptimality() != null || plan.alternativesLimited() != updated.alternativesLimited() ||
                        plan.alternativesCompared() || plan.alternatives().size() != (late ? 2 : 1))
                    throw new AssertionError("Lost archive after trim: " + plan.initial() + ", options=" +
                            plan.alternatives().size() + ", limited=" + plan.alternativesLimited());
                PlanVerifier.verifyRuntimeInventory(plan.fundedForVerification());
                var seen = new HashSet<String>();
                for (var option : plan.alternatives()) {
                    if (option.status().executable() != funded || (option.seedOptimality() == null) != clearsDeficit ||
                            !seen.add(option.initial().keySet().iterator().next()))
                        throw new AssertionError("Wrong archive member");
                    PlanVerifier.verifyRuntimeInventory(option.fundedForVerification());
                }
                if (!seen.equals(late ? Set.of("alt", "extra") : Set.of("alt"))) throw new AssertionError(seen);
            }
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Archive workspace leak");
    }

    private static GraphRecipe<Integer> route(String id, Map<Integer, Long> outputs, int... inputs) {
        var slots = new ArrayList<GraphRecipe.Slot<Integer>>();
        for (int i = 0; i < inputs.length; i += 2) slots.add(new GraphRecipe.Slot<>(inputs[i], inputs[i + 1]));
        return new GraphRecipe<>(id, id, slots, outputs);
    }

    private static boolean noMore(Map<Integer, ? extends Number> a, Map<Integer, ? extends Number> b) {
        return a.entrySet().stream().allMatch(e -> b.containsKey(e.getKey()) &&
                e.getValue().longValue() <= b.get(e.getKey()).longValue());
    }

    // A late expansion may have new siblings but an obsolete main schedule.
    // The already verified ordering saves opening stock on the same purchases.
    private static void liveInvoices() {
        var routes = List.of(
                route("finish", Map.of(1, 3L), 2, 1),
                route("direct", Map.of(1, 3L), 0, 5),
                route("cycle", Map.of(2, 8L, 1, 3L), 2, 5, 0, 3),
                route("mix", Map.of(2, 3L, 1, 3L), 0, 5, 3, 3),
                route("cycle2", Map.of(0, 5L, 1, 3L), 2, 3, 3, 3),
                route("alt", Map.of(1, 1L), 0, 1),
                route("return", Map.of(2, 2L), 1, 3),
                route("craft", Map.of(2, 3L), 0, 3));
        for (int limit : List.of(40_000, 60_000)) {
            var budget = new PlanningBudget(0, limit, 32L << 20, () -> false, () -> 0L);
            var work = new GraphPlanner<>(new GraphCompiler<>(routes)).begin(1, 18, Map.of(0, 2L), false, true, budget);
            try {
                GraphPlan<Integer> prior = null;
                boolean done;
                do {
                    done = work.step();
                    var plan = done ? work.result() : work.latest().plan();
                    if (prior == plan) continue;
                    PlanVerifier.verify(plan.fundedForVerification());
                    if (prior != null && !prior.missingExact().equals(plan.missingExact()) &&
                            noMore(prior.missingExact(), plan.missingExact()) && noMore(prior.initialExact(), plan.initialExact()) &&
                            noMore(prior.seeds(), plan.seeds()))
                        throw new AssertionError("Superseded invoice " + prior.missingExact() + " -> " + plan.missingExact());
                    prior = plan;
                } while (!done);
                if (!PlanRetention.usable(prior) || prior != work.latest().plan()) throw new AssertionError("No final invoice");
            } finally {
                work.close();
                budget.closeMemory();
            }
        }
    }

    public static void main(String[] args) throws Exception {
        liveInvoices();
        for (boolean late : List.of(false, true)) {
            archiveAfterTrim(Map.of("a", 1L, "ore", 1L, "alt", 1L, "extra", 1L), late);
            archiveAfterTrim(Map.of(), late);
        }
        archiveAfterTrim(Map.of("ore", 1L, "alt", 1L), false);
        isolatedTransforms();
        sharedOrder(15, false);
        sharedOrder(23, true);
        var serial = waves(1);
        var parallel = waves(2);
        var wide = waves(3);
        for (var backend : GraphJobRuntime.Backend.values()) {
            int i = backend.ordinal();
            if (parallel[i] >= serial[i] || wide[i] > parallel[i])
                throw new AssertionError(backend + " finish times " + serial[i] + "/" + parallel[i] + "/" + wide[i]);
        }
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
