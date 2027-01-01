// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

/** The terminal proposal must restore a physical word before changing a bill. */
public final class RefillTerminalSearchTest {
    private static final int LENGTH = 550;
    private static final String ENTRY = "x" + (LENGTH - 1);
    private static int checks;

    public static void main(String[] args) {
        finiteReuse();
        var recipes = recipes();
        for (boolean reverse : List.of(false, true)) {
            var ordered = new ArrayList<>(recipes);
            if (reverse) Collections.reverse(ordered);
            var compiler = new GraphCompiler<>(ordered);
            for (int state = 0; state < 2; state++) {
                var stock = state == 1 ? Map.<String, Long>of() : Map.of("seed", 1L);
                var result = solve(compiler, original(recipes), stock, Set.of(), Set.of(), true, 32_000_000, 64L << 20);
                if (state == 1) check(result == null, "An unavailable read-arc seed was invented");
                else {
                    check(result != null && result.missingExact().equals(Map.of("raw", BigInteger.valueOf(64))),
                            "Large cyclic catalog did not reach its terminal purchase: " + (result == null ? null : result.missingExact()));
                    physical(result, stock, Set.of());
                    check(result.seeds().equals(Map.of("seed", 1L)), "Preserved seed obligation changed");
                }
            }
            check(solve(compiler, original(recipes), Map.of("seed", 1L), Set.of(), Set.of("source"), true,
                    32_000_000, 64L << 20) == null, "Excluded terminal route was used");
            var external = solve(compiler, original(recipes), Map.of("seed", 1L), Set.of("raw"), Set.of(), true,
                    32_000_000, 64L << 20);
            check(external != null && external.status().executable() && external.missingExact().isEmpty(), "External supply was charged as missing");
            physical(external, Map.of("seed", 1L), Set.of("raw"));
            var forced = solve(compiler, original(recipes), Map.of("seed", 1L, "g", 64L), Set.of(), Set.of(), true,
                    32_000_000, 64L << 20);
            check(forced != null && forced.patternTimesExact().getOrDefault("r0", BigInteger.ZERO).equals(BigInteger.valueOf(64)),
                    "Existing target stock bypassed forced production");
            physical(forced, Map.of("seed", 1L, "g", 64L), Set.of());
        }
        var compiler = new GraphCompiler<>(recipes);
        for (long work : new long[] {64, 1024, 32768}) {
            var stock = Map.of("seed", 1L);
            var plan = solve(compiler, original(recipes), stock, Set.of(), Set.of(), true, work, 64L << 20);
            if (plan != null) {
                check(plan.missing().equals(Map.of("raw", 64L)), "Incorrect low-budget debt");
                physical(plan, stock, Set.of());
            }
        }
        check(solve(compiler, original(recipes), Map.of("seed", 1L), Set.of(), Set.of(), true, 32_000_000, 16) == null,
                "Memory refusal fabricated a terminal plan");
        lifecycle(compiler, recipes);
        requestedSeeds();
        constructionBudget();
        terminalClosure();
        System.out.println("RefillTerminalSearchTest PASS: checks=" + checks);
    }

    private static GraphPlan<String> solve(GraphCompiler<String> compiler, GraphPlan<String> original,
            Map<String, Long> stock, Set<String> external, Set<String> excluded, boolean force, long work, long bytes) {
        var budget = new PlanningBudget(0, work, bytes, () -> false, System::nanoTime);
        GraphPlan<String> result;
        try (var search = CountFunding.terminals(compiler, original, stock, original.seeds(), external,
                Set.of("raw"), excluded, force, budget)) {
            while (!search.step()) {}
            result = search.result();
        } catch (PlanningBudget.Exhausted limit) {
            check(limit.limit() == PlanningStatus.Stop.SEARCH_LIMIT && budget.workRejected(),
                    "Unexpected budget rejection");
            result = null;
        }
        check(original.missingExact().equals(Map.of(ENTRY, BigInteger.valueOf(64))), "Terminal attempt mutated the retained bill");
        check(budget.reservedBytes() == 0, "Terminal proposal retained a reservation");
        return result;
    }

    private static void lifecycle(GraphCompiler<String> compiler, List<GraphRecipe<String>> recipes) {
        for (int stop : new int[] {0, 8, 64}) {
            var flag = new AtomicBoolean();
            var budget = new PlanningBudget(0, 32_000_000, 64L << 20, flag::get, System::nanoTime);
            var old = original(recipes);
            try (var search = CountFunding.terminals(compiler, old, Map.of("seed", 1L), old.seeds(),
                    Set.of(), Set.of("raw"), Set.of(), true, budget)) {
                for (int i = 0; i < stop; i++) check(!search.step(), "Cancellation control finished early");
                flag.set(true);
                try { search.step(); throw new AssertionError("Terminal proposal ignored cancellation"); }
                catch (CancellationException expected) { checks++; }
                check(search.result() == null, "Interrupted terminal proposal escaped validation");
                check(old.missingExact().equals(Map.of(ENTRY, BigInteger.valueOf(64))), "Interrupted terminal proposal discarded the old bill");
            }
            check(budget.reservedBytes() == 0, "Interrupted terminal proposal retained memory");
        }
    }

    private static void requestedSeeds() {
        var recipes = recipes();
        var oldSource = rule("old-source", Map.of("old-seed", 17L, "waste", 1L), Map.of("old-seed", 17L, ENTRY, 1L));
        recipes.add(oldSource);
        var compiler = new GraphCompiler<>(recipes);
        var suffix = original(recipes);
        var used = new LinkedHashMap<>(suffix.recipes()); used.put(oldSource.id(), oldSource);
        // This is a valid former word: its read arc really needed seventeen
        // startup tokens and returned them. An entirely different source need
        // not inherit that automatically inferred preservation obligation.
        var oldSeeds = Map.of("old-seed", 17L, "seed", 1L);
        var oldMissing = Map.of("old-seed", BigInteger.valueOf(17), "waste", BigInteger.valueOf(64));
        var old = new GraphPlan<>("g", 64, true,
                new PlanStep.Sequence(List.of(new PlanStep.Repeat(new PlanStep.Batch("old-source", 1), 64), suffix.steps())), used,
                Map.of("old-seed", BigInteger.valueOf(17), "waste", BigInteger.valueOf(64), "seed", BigInteger.ONE),
                oldSeeds, oldMissing, PlanningStatus.refill(false), 0, 0);
        physical(old, Map.of("seed", 1L), Set.of());
        for (int state = 0; state < 3; state++) {
            var stock = state == 2 ? Map.of("seed", 1L, "old-seed", 17L) : Map.of("seed", 1L);
            var budget = new PlanningBudget(0, 32_000_000, 64L << 20, () -> false, System::nanoTime);
            GraphPlan<String> result;
            try (var search = CountFunding.terminals(compiler, old, stock,
                    state == 1 ? Map.of("seed", 1L) : oldSeeds, Set.of(), Set.of("raw", "waste"), Set.of(), true, budget)) {
                while (!search.step()) {}
                result = search.result();
            }
            check(budget.reservedBytes() == 0, "Seed-specific terminal proposal retained memory");
            check(old.missingExact().equals(oldMissing) && old.seeds().equals(oldSeeds), "Replacing the word mutated its incumbent seed ledger");
            if (state == 0) check(result == null,
                    "Default or explicitly required seed was silently dropped");
            else {
                check(result != null, "Whole-word replacement kept an obsolete automatic reserve; state=" + state);
                if (state == 1) check(result.missingExact().equals(Map.of("raw", BigInteger.valueOf(64))),
                        "Unfunded former source survived replacement: " + result.missingExact());
                else check(result.missingExact().keySet().stream().allMatch(Set.of("raw", "waste")::contains) &&
                        result.missingExact().values().stream().reduce(BigInteger.ZERO, BigInteger::add).equals(BigInteger.valueOf(64)),
                        "Funded routes did not produce a terminal-only bill: " + result.missingExact());
                physical(result, stock, Set.of());
                if (state == 1) check(!result.seeds().containsKey("old-seed") && !result.initialExact().containsKey("old-seed"),
                        "New source inherited the former word's inferred seed");
                else check(result.seeds().getOrDefault("old-seed", 0L) >= 17,
                        "Available explicitly requested seed was not preserved");
            }
        }
    }

    private static void constructionBudget() {
        var recipes = new ArrayList<GraphRecipe<String>>();
        for (int i = 0; i < 10000; i++) recipes.add(rule("unused" + i, Map.of("raw", 1L), Map.of("unused" + i, 1L)));
        var finish = rule("finish", Map.of("middle", 1L), Map.of("g", 1L)); recipes.add(finish);
        var compiler = new GraphCompiler<>(recipes);
        var original = new GraphPlan<>("g", 1, false, new PlanStep.Batch("finish", 1), Map.of("finish", finish),
                Map.of("middle", BigInteger.ONE), Map.of(), Map.of("middle", BigInteger.ONE), PlanningStatus.refill(false), 0, 0);
        var budget = new PlanningBudget(0, 131072, 32L << 20, () -> false, System::nanoTime);
        try (var search = CountFunding.terminals(compiler, original, Map.of(), original.seeds(),
                Set.of(), Set.of("raw"), Set.of(), true, budget)) {
            while (!search.step()) {}
            check(search.result() == null, "Partial projected catalog escaped as a terminal plan");
            check(budget.compilationWork() > 0 && budget.nodes() < recipes.size(),
                    "Scanned unrelated producer rows: " + budget.nodes());
            check(original.missingExact().equals(Map.of("middle", BigInteger.ONE)), "Abandoned catalog replaced the old bill");
        }
        check(budget.reservedBytes() == 0, "Abandoned catalog retained memory");

        // The same grant must reach a real route at the end of this catalog.
        // A local refusal or a complete projection of all 10k decoys fails it.
        var source = rule("source", Map.of("raw", 2L), Map.of("middle", 1L));
        var complete = new ArrayList<>(recipes);
        complete.add(source);
        var sparse = new PlanningBudget(0, 131072, 32L << 20, () -> false, System::nanoTime);
        try (var search = CountFunding.terminals(new GraphCompiler<>(complete), original, Map.of("raw", 1L), original.seeds(),
                Set.of(), Set.of("raw"), Set.of(), true, sparse)) {
            while (!search.step()) {}
            var plan = search.result();
            check(plan != null && plan.recipes().get("source") == source &&
                    plan.missingExact().equals(Map.of("raw", BigInteger.ONE)), "Reachable route missed at the grant boundary");
            PlanVerifier.verify(plan.fundedForVerification());
            check(sparse.nodes() < recipes.size(), "Scanned unrelated rows when a route existed");
        }
        check(sparse.reservedBytes() == 0, "Sparse proposal retained memory");

        // A request stop must reach an active purchase search. Exercise
        // the real meter and explicit cancellation, independent of any
        // particular compiler visit count or local subdivision.
        for (boolean cancel : List.of(true, false)) for (int active : List.of(1, 4)) {
            var signal = new AtomicBoolean();
            var hard = new PlanningBudget(0, 8192, 32L << 20, signal::get, System::nanoTime);
            try (var child = CountFunding.terminals(new GraphCompiler<>(complete), original, Map.of("raw", 1L),
                    original.seeds(), Set.of(), Set.of("raw"), Set.of(), true, hard)) {
                for (int i = 0; i < active; i++) check(!child.step(), "Expected a pending sparse projection");
                if (cancel) signal.set(true);
                else hard.charge(hard.remainingWork());
                try {
                    while (!child.step()) { }
                    throw new AssertionError("Purchase search swallowed request stop");
                } catch (CancellationException stopped) {
                    check(cancel, "Exhaustion became cancellation");
                } catch (PlanningBudget.Exhausted stopped) {
                    check(!cancel && stopped.limit() == PlanningStatus.Stop.SEARCH_LIMIT &&
                            hard.searchWork() <= 8193, "Purchase search overran request work");
                }
                check(child.result() == null, "Unverified witness escaped interruption");
            }
            check(hard.reservedBytes() == 0, "Interrupted purchase retained memory");
        }
    }

    private static void terminalClosure() {
        var recipes = new ArrayList<GraphRecipe<String>>();
        for (int i = 0; i < 8200; i++) recipes.add(rule("decoy" + i, Map.of("feed", 1L), Map.of("gas", 1L)));
        var source = rule("source", Map.of("raw", 2L, "gas", 1L), Map.of("middle", 1L, "gas", 1L, "slag", 1L));
        var finish = rule("finish", Map.of("middle", 1L, "slag", 1L), Map.of("g", 1L));
        recipes.add(source);
        recipes.add(finish);
        var missing = Map.of("middle", 1L, "slag", 1L);
        var old = new GraphPlan<>("g", 1, false, new PlanStep.Batch("finish", 1), Map.of("finish", finish),
                missing, Map.of(), missing, PlanningStatus.refill(false), 0, 0);
        for (boolean first : List.of(true, false)) {
            var compiler = new GraphCompiler<>(recipes);
            var stock = Map.of("raw", 1L, "g", 1L);
            var b = new PlanningBudget(0, 131072, 32L << 20, () -> false, System::nanoTime);
            if (first) checkOriginalGasSupply(compiler);
            for (var emitted : List.of(Set.of("gas"), Set.of("gas", "g"))) {
                long start = b.nodes();
                try (var child = CountFunding.terminals(compiler, old, stock, old.seeds(), emitted, Set.of("raw"),
                        Set.of(), true, b)) {
                    while (!child.step()) {}
                    var plan = child.result();
                    check(plan != null && plan.recipes().get("source") == source && plan.recipes().get("finish") == finish &&
                            plan.missingExact().equals(Map.of("raw", BigInteger.ONE)), "Lost emitter, bill, or original co-product binding");
                    check(plan.patternTimesExact().equals(Map.of("source", BigInteger.ONE, "finish", BigInteger.ONE)),
                            "Emitted or stocked target bypassed forced production");
                    PlanVerifier.verify(plan.fundedForVerification());
                    var inventory = new HashMap<>(Map.of("raw", BigInteger.TWO, "g", BigInteger.ONE));
                    execute(plan.steps(), plan.recipes(), inventory, Set.of("gas"));
                    check(inventory.get("g").equals(BigInteger.TWO) && inventory.get("raw").signum() == 0,
                            "Funded terminal word could not add a target to the original inventory");
                    check(b.nodes() - start <= 32768, "Terminal slice overrun");
                }
                check(b.reservedBytes() == 0, "Emitted-input proposal retained memory");
            }
            checkOriginalGasSupply(compiler);
        }
    }

    private static void checkOriginalGasSupply(GraphCompiler<String> compiler) {
        var budget = new PlanningBudget(0, 131072, 32L << 20, () -> false, System::nanoTime);
        var full = compiler.countClosure("g", Set.of(), Set.of(), budget);
        check(full != null && full.recipes().size() == compiler.catalog().size() && full.keys().contains("feed"),
                "Terminal emitter projection contaminated the full-catalog closure");
        // Deliver a new target with both units of raw material available.
        // No gas producer can start empty. One feed unlocks every alternative.
        for (boolean loaded : List.of(false, true)) {
            var stock = loaded ? Map.of("raw", 2L, "g", 1L, "feed", 1L) : Map.of("raw", 2L, "g", 1L);
            try (var startup = new MissingStockAnalysis<>(compiler, "g", stock, Set.of(), Set.of(), Set.of(), true, budget)) {
                while (!startup.step()) {}
                check(startup.blocked() == !loaded && startup.unreachableRecipes().contains("source") == !loaded,
                        "An emitter changed the physical gas requirement for later orders");
            }
        }
        check(budget.reservedBytes() == 0, "Full-catalog startup retained memory");
    }

    private static List<GraphRecipe<String>> recipes() {
        var result = new ArrayList<GraphRecipe<String>>();
        for (int i = 0; i < LENGTH; i++) result.add(rule("r" + i, Map.of("x" + i, 1L), Map.of(i == 0 ? "g" : "x" + (i - 1), 1L)));
        result.add(rule("source", Map.of("raw", 1L, "seed", 1L), Map.of(ENTRY, 1L, "seed", 1L)));
        result.add(rule("cycle-out", Map.of(ENTRY, 1L), Map.of("side", 1L)));
        result.add(rule("cycle-back", Map.of("side", 1L), Map.of(ENTRY, 1L)));
        return result;
    }

    private static GraphRecipe<String> rule(String id, Map<String, Long> inputs, Map<String, Long> outputs) {
        var slots = new ArrayList<GraphRecipe.Slot<String>>();
        inputs.forEach((k, v) -> slots.add(new GraphRecipe.Slot<>(k, v)));
        return new GraphRecipe<>(id, id, slots, outputs);
    }

    private static GraphPlan<String> original(List<GraphRecipe<String>> recipes) {
        var word = new ArrayList<PlanStep>(); var used = new LinkedHashMap<String, GraphRecipe<String>>();
        for (int i = LENGTH - 1; i >= 0; i--) { word.add(new PlanStep.Batch("r" + i, 64)); used.put("r" + i, recipes.get(i)); }
        return new GraphPlan<>("g", 64, true, new PlanStep.Sequence(word), used,
                Map.of(ENTRY, BigInteger.valueOf(64), "seed", BigInteger.ONE), Map.of("seed", 1L),
                Map.of(ENTRY, BigInteger.valueOf(64)), PlanningStatus.refill(false), 0, 0);
    }

    private static void physical(GraphPlan<String> plan, Map<String, Long> stock, Set<String> external) {
        var inventory = new HashMap<String, BigInteger>(); stock.forEach((k, v) -> inventory.put(k, BigInteger.valueOf(v)));
        plan.missingExact().forEach((k, v) -> inventory.merge(k, v, BigInteger::add));
        execute(plan.steps(), plan.recipes(), inventory, external);
        check(inventory.getOrDefault("g", BigInteger.ZERO).compareTo(BigInteger.valueOf(64)) >= 0, "Physical target was not produced");
        check(inventory.getOrDefault("seed", BigInteger.ZERO).compareTo(BigInteger.ONE) >= 0, "Physical word consumed a preserved seed");
        plan.seeds().forEach((k, v) -> check(inventory.getOrDefault(k, BigInteger.ZERO).compareTo(BigInteger.valueOf(v)) >= 0,
                "Physical word violated its declared seed obligation: " + k));
        for (var alternative : plan.alternatives()) physical(alternative, stock, external);
    }

    private static void execute(PlanStep step, Map<String, GraphRecipe<String>> recipes, Map<String, BigInteger> stock, Set<String> external) {
        if (step instanceof PlanStep.Sequence sequence) for (var child : sequence.children()) execute(child, recipes, stock, external);
        else if (step instanceof PlanStep.Repeat repeat) for (long n = repeat.times(); n > 0; n--) execute(repeat.body(), recipes, stock, external);
        else {
            var batch = (PlanStep.Batch) step; var recipe = recipes.get(batch.recipe());
            for (long n = batch.runs(); n > 0; n--) {
                recipe.inputs().forEach((k, v) -> {
                    if (external.contains(k)) return;
                    var left = stock.getOrDefault(k, BigInteger.ZERO).subtract(BigInteger.valueOf(v));
                    if (left.signum() < 0) throw new AssertionError("Physical word borrowed " + k);
                    stock.put(k, left);
                });
                recipe.outputs().forEach((k, v) -> { if (!external.contains(k)) stock.merge(k, BigInteger.valueOf(v), BigInteger::add); });
            }
        }
    }

    private static void check(boolean condition, String message) { checks++; if (!condition) throw new AssertionError(message); }

    private static void finiteReuse() {
        for (boolean reverse : List.of(false, true)) {
            var source = new GraphRecipe<String>("source", "physical-binding", List.of(
                    new GraphRecipe.Slot<>("a", 1), new GraphRecipe.Slot<>("ore", 1),
                    new GraphRecipe.Slot<>("circuit", 1, 2, true, true)), Map.of("b", 1L, "circuit", 1L));
            var recipes = new ArrayList<>(List.of(source, rule("back", Map.of("b", 1L), Map.of("a", 2L)),
                    rule("finish", Map.of("a", 3L), Map.of("g", 1L)), rule("raw", Map.of("stone", 1L), Map.of("ore", 1L))));
            if (reverse) Collections.reverse(recipes);
            var compiler = new GraphCompiler<>(recipes);
            var before = List.copyOf(compiler.catalog());
            var producers = List.copyOf(compiler.producers("a"));
            var supply = Set.of("ore", "circuit");
            var stock = Map.of("a", 1L);
            var budget = new PlanningBudget(0, 2_000_000, 16L << 20, () -> false, System::nanoTime);
            GraphPlan<String> restored;
            var goal = new GraphPlan<String>("g", 1, false, new PlanStep.Sequence(List.of()), Map.of(), Map.of(),
                    Map.of(), Map.of(), PlanningStatus.unresolved(PlanningStatus.Model.COMPLETE), 0, 0);
            try (var search = CountFunding.terminals(compiler, goal, stock, Map.of(), Set.of(),
                    supply, Set.of(), true, budget)) {
                while (!search.step()) { }
                restored = search.result();
                check(restored != null && restored.missing().equals(Map.of("ore", 2L, "circuit", 1L)),
                        "Unexpected consumption of a returned circuit or consumable ore");
                check(!restored.patternTimes().containsKey("raw"), "Unfunded producer became an external supply");
                check(restored.initialExact().get("ore").equals(BigInteger.TWO), "Lost finite ore consumption");
                check(restored.initialExact().get("circuit").equals(BigInteger.ONE), "Returned circuit charged per execution");
                check(restored.recipes().get("source") == source, "Projected binding escaped publication");
            }
            PlanVerifier.verify(restored.fundedForVerification());
            PlanVerifier.verifyRuntimeInventory(restored.fundedForVerification());
            check(List.copyOf(compiler.catalog()).equals(before) && compiler.producers("a").equals(producers),
                    "Private view changed the source compiler/order");
            check(budget.reservedBytes() == 0, "Supply view leaked memory");
            // A finite-port solve after an unlimited supply proposal must still fail.
            var finite = new GraphPlanningWork<>(compiler, "g", 1, stock, false, true, budget).missingPreview(false);
            try { while (!finite.step()) {} check(!finite.result().status().executable(), "Supply witness contaminated finite-stock search"); }
            finally { finite.close(); }
            check(budget.reservedBytes() == 0, "Finite check leaked");
        }
    }
}
