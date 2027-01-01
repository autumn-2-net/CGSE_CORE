// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.math.BigInteger.*;
import static org.cgse.core.HistoricalRootReviewTest.recipe;

/** Only the input and output of a contracted recipe have a long API.
 * Check the inverse map and replay the actual primitive word independently. */
public final class LinearMacroCompilationTest {
    private static void released(PlanningBudget b) {
        if (b.reservedBytes() != 0) throw new AssertionError("leaked " + b.reservedBytes());
    }

    private static Map<String, GraphRecipe<String>> path(int length, int branches) {
        var recipes = new LinkedHashMap<String, GraphRecipe<String>>();
        for (int i = 0; i < length; i++) {
            String id = "r" + i;
            recipes.put(id, recipe(id, "k" + i, 1, "k" + (i + 1), 1));
        }
        for (int i = 0; i < branches; i++) {
            String id = "b" + i;
            recipes.put(id, recipe(id, "k" + length, 1, "b" + i, 1));
        }
        return recipes;
    }

    private static void path(int length, int branches, int quantum) {
        var originals = path(length, branches);
        var budget = new PlanningBudget(0, 1_000_000, 32L << 20, () -> false, System::nanoTime);
        String goal = branches == 0 ? "k" + length : "b0";
        int turns;
        try (var macro = new LinearMacroCompilation<>(originals, goal, Set.of(), budget)) {
            turns = CountFrontierChecks.finish(budget, quantum, macro::step);
            if (turns == 0 || budget.searchWork() > 24L * originals.size() ||
                    macro.recipes().size() != originals.size() + 1 ||
                    !macro.recipes().entrySet().containsAll(originals.entrySet()))
                throw new AssertionError("repeated or incomplete prefix " + budget.searchWork());
            var id = macro.recipes().keySet().stream().filter(k -> !originals.containsKey(k)).findFirst().orElseThrow();
            if (!macro.recipes().get(id).inputs().equals(Map.of("k0", 1L)) ||
                    !macro.recipes().get(id).outputs().equals(Map.of("k" + length, 1L)))
                throw new AssertionError("contraction crossed a branch or truncated the prefix");
            var inverse = macro.counts(id);
            if (inverse.size() != length) throw new AssertionError("lost path");
            for (int i = 0; i < length; i++) if (!ONE.equals(inverse.get("r" + i)))
                throw new AssertionError("primitive frequency");
            var word = macro.expand(new PlanStep.Batch(id, 1));
            if (!PlanCountComputation.of(word).equals(inverse)) throw new AssertionError("incorrect expanded word");
        }
        System.out.printf("edges %d branches %d work %d owner handoffs %d%n",
                length, branches, budget.searchWork(), turns);
        released(budget);
    }

    // Exhaust all smaller external inputs. The product of the input
    // rates always admits an integral firing word and bounds this oracle.
    private static void ratios() {
        var random = new Random(0x33ca11L);
        for (int test = 0; test < 256; ++test) {
            int n = 2 + random.nextInt(6), bound = 1;
            int[] take = new int[n], give = new int[n];
            var order = new ArrayList<GraphRecipe<String>>();
            for (int j = 0; j < n; j++) {
                take[j] = 1 + random.nextInt(4);
                give[j] = 1 + random.nextInt(4);
                bound *= take[j];
                order.add(recipe("r" + j, "x" + j, take[j], "x" + (j + 1), give[j]));
            }
            Collections.shuffle(order, random);
            var originals = new LinkedHashMap<String, GraphRecipe<String>>();
            for (var recipe : order) originals.put(recipe.id(), recipe);
            var counts = new LinkedHashMap<String, BigInteger>();
            long input = 1, output = 0;
            outer: for (; input <= bound; ++input) {
                output = input;
                for (int j = 0; j < n; j++) {
                    if (output % take[j] != 0) continue outer;
                    counts.put("r" + j, valueOf(output / take[j]));
                    output = output / take[j] * give[j];
                }
                break;
            }
            var budget = new PlanningBudget(0, 4096, 1L << 20, () -> false, System::nanoTime);
            try (var macro = new LinearMacroCompilation<>(originals, "x" + n, Set.of(), budget)) {
                CountFrontierChecks.finish(budget, 7, macro::step);
                var edge = macro.recipes().values().stream().filter(r -> !originals.containsKey(r.id()))
                        .findFirst().orElseThrow();
                if (!edge.inputs().equals(Map.of("x0", input)) || !edge.outputs().equals(Map.of("x" + n, output)) ||
                        !macro.counts(edge.id()).equals(counts))
                    throw new AssertionError("nonminimal integral throughput " + test);
                var word = macro.expand(new PlanStep.Batch(edge.id(), 1));
                if (!PlanCountComputation.of(word).equals(counts)) throw new AssertionError("bad inverse " + test);
                var summary = SequenceSummary.of(word, originals);
                for (int j = 0; j <= n; j++) {
                    var requirement = j == 0 ? valueOf(input) : ZERO;
                    var delta = j == n ? valueOf(output) : requirement.negate();
                    if (!summary.required("x" + j).equals(requirement) || !summary.delta("x" + j).equals(delta))
                        throw new AssertionError("hidden startup inventory " + test);
                }
            }
            released(budget);
        }
    }

    private static void wide() {
        // Intermediate firing counts and stock can exceed the host long
        // without either exposed macro endpoint or a primitive rate doing so.
        var originals = new LinkedHashMap<String, GraphRecipe<String>>();
        long n = Long.MAX_VALUE;
        originals.put("@linear/0", recipe("@linear/0", "a", 1, "b", n));
        originals.put("u", recipe("u", "b", 1, "c", n));
        originals.put("v", recipe("v", "c", 1, "d", 1));
        originals.put("x", recipe("x", "d", n, "e", 1));
        originals.put("y", recipe("y", "e", n, "z", 1));
        var b = new PlanningBudget(0, 100_000, 1L << 20, () -> false, System::nanoTime);
        try (var macro = new LinearMacroCompilation<>(originals, "z", Set.of(), b)) {
            CountFrontierChecks.finish(b, 1, macro::step);
            var id = macro.recipes().keySet().stream().filter(k -> !originals.containsKey(k)).findFirst().orElseThrow();
            var huge = valueOf(n);
            var expected = Map.of("@linear/0", ONE, "u", huge, "v", huge.pow(2), "x", huge, "y", ONE);
            if (!macro.counts(id).equals(expected)) throw new AssertionError("wide inverse");
            for (long repeats : new long[]{1, 2, n}) {
                var word = macro.expand(new PlanStep.Batch(id, repeats));
                var plan = new GraphPlan<>("z", repeats, true, word, originals, Map.of("a", repeats),
                        Map.of(), Map.of(), PlanningStatus.funded(), 0, 0);
                PlanVerifier.verify(plan);
                PlanVerifier.verifyRuntimeInventory(plan);
                var counts = PlanCountComputation.of(word);
                for (var entry : expected.entrySet())
                    if (!entry.getValue().multiply(valueOf(repeats)).equals(counts.get(entry.getKey())))
                        throw new AssertionError("wide repeated inverse " + entry);
                var summary = SequenceSummary.of(word, originals);
                for (var key : List.of("a", "b", "c", "d", "e", "z")) {
                    var requirement = key.equals("a") ? valueOf(repeats) : ZERO;
                    var delta = key.equals("z") ? valueOf(repeats) : requirement.negate();
                    if (!summary.required(key).equals(requirement) || !summary.delta(key).equals(delta))
                        throw new AssertionError("primitive replay " + key);
                }
            }
        }
        released(b);
    }

    private static void boundaries() {
        var originals = path(70, 0);
        for (long bytes : new long[]{1, 128, 4096, 8192, 16000, 65536}) {
            var b = new PlanningBudget(0, 100_000, bytes, () -> false, System::nanoTime);
            try (var macro = new LinearMacroCompilation<>(originals, "k70", Set.of("k30"), b)) {
                while (!macro.step()) {}
                if (!macro.recipes().entrySet().containsAll(originals.entrySet()))
                    throw new AssertionError("removed primitive after pressure");
                if (bytes == 65536 && macro.recipes().size() != originals.size() + 2)
                    throw new AssertionError("missed intermediate goal");
                if (bytes == 65536) {
                    String id = macro.recipes().keySet().stream().filter(k -> !originals.containsKey(k))
                            .findFirst().orElseThrow();
                    long mark = b.reservedBytes(), held = b.availableBytes() - 512;
                    b.reserve(held);
                    try {
                        macro.expand(new PlanStep.Batch(id, 1));
                        throw new AssertionError("ignored expansion memory");
                    } catch (PlanningBudget.Exhausted exhausted) {
                        if (exhausted.limit() != PlanningStatus.Stop.MEMORY_LIMIT) throw exhausted;
                    } finally { b.release(held); }
                    if (b.reservedBytes() != mark || !macro.counts(id).equals(
                            PlanCountComputation.of(macro.expand(new PlanStep.Batch(id, 1)))))
                        throw new AssertionError("interrupted expansion lost its committed map");
                }
            }
            released(b);
        }
        for (int cut : new int[]{0, 1, 45, 71, 122, 160, 236, 291, 330}) {
            var cancelled = new AtomicBoolean();
            var b = new PlanningBudget(0, 100_000, 1L << 20, cancelled::get, System::nanoTime);
            try (var macro = new LinearMacroCompilation<>(originals, "k70", Set.of(), b)) {
                for (int step = 0; step < cut; step++) if (macro.step())
                    throw new AssertionError("cancellation missed " + cut);
                cancelled.set(true);
                macro.step();
                throw new AssertionError("lost cancellation");
            } catch (CancellationException expected) {}
            released(b);
        }
    }

    private static void allocation(boolean reverse) {
        var rules = new ArrayList<>(List.of(
                recipe("front", "A", 2, "B", 3), recipe("back", "B", 5, "C", 7)));
        if (reverse) Collections.reverse(rules);
        var compiler = new GraphCompiler<>(rules);
        var b = new PlanningBudget(0, 100_000, 16L << 20, () -> false, System::nanoTime);
        var search = new AllocationSearch<>(compiler, "C", 21, Map.of("A", 10L), Set.of(), Map.of(),
                false, true, Set.of(), b, System.nanoTime());
        try {
            CountFrontierChecks.finish(b, 1, search::step);
            var plan = search.result();
            if (plan == null || !plan.status().executable() || !plan.patternTimesExact().equals(Map.of("front", valueOf(5), "back", valueOf(3))))
                throw new AssertionError("missing primitive counts");
            PlanVerifier.verify(plan);
            PlanVerifier.verifyRuntimeInventory(plan);
        } finally { search.discard(); }
        released(b);
    }

    public static void main(String[] args) {
        allocation(false);
        allocation(true);
        boundaries();
        ratios();
        wide();
        path(33001, 0, 512);
        path(1024, 1024, 7);
    }
}
