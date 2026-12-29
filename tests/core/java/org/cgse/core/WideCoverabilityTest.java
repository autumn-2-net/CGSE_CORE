// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.ONE;
import static java.math.BigInteger.ZERO;

/** Exercise the final key and the final action on both sides of a bit-set word.
 * Direct firing BFS, arm witnesses and every exported closure are separate checks. */
public final class WideCoverabilityTest {
    public static void main(String[] args) {
        competingChoices();
        commutation();
        pressure();
        for (int n : new int[]{63, 64, 65}) for (boolean paid : List.of(false, true))
            for (boolean reverse : List.of(false, true)) run(n, paid, reverse);
    }

    private static void competingChoices() {
        var alternatives = new ArrayList<SequenceSummary<String>>();
        for (int i = 0; i < 128; i++)
            alternatives.add(SequenceSummary.recipe(new GraphRecipe<>("r" + i, "r" + i,
                    List.of(new GraphRecipe.Slot<>("ore", 1L)), Map.of("product" + i, 1L))));
        // Each consumes the only ore. After any firing none of the others
        // is enabled, so every choice belongs in the persistent set.
        var enabled = new BitSet();
        enabled.set(0, alternatives.size());
        var before = (BitSet) enabled.clone();
        var b = new PlanningBudget(0, 4096, 2L << 20, () -> false, System::nanoTime);
        BitSet choices;
        try (var order = new PartialOrder<>(alternatives, b)) {
            choices = order.new Closure(before, enabled, key -> key.equals("ore") ? ONE : BigInteger.ZERO, Set.of()).step();
        }
        if (b.reservedBytes() != 0) throw new AssertionError("cache not released");
        if (!choices.equals(before)) throw new AssertionError("missing mutually exclusive order");
        choices.clear();
        if (!enabled.equals(before)) throw new AssertionError("selection aliases enabled actions");

        // With an independent action still available, the first conflict
        // cannot prematurely terminate the dependency checks.
        alternatives.add(SequenceSummary.recipe(new GraphRecipe<>("other", "other",
                List.of(new GraphRecipe.Slot<>("tool", 1L)), Map.of("spare", 1L))));
        enabled.set(alternatives.size() - 1);
        b = new PlanningBudget(0, 100_000, 2L << 20, () -> false, System::nanoTime);
        try (var order = new PartialOrder<>(alternatives, b)) {
            choices = order.new Closure(enabled, enabled, key -> ONE, Set.of()).step();
        }
        if (b.reservedBytes() != 0) throw new AssertionError("cache not released");
        if (!choices.equals(before)) throw new AssertionError("independent action absorbed or conflict skipped");
    }

    /** Direct two-step debit/peak equations over exact stock, repeated
     * with an empty, populated and forcibly evicted cache. */
    private static void commutation() {
        var summaries = new ArrayList<SequenceSummary<String>>();
        var random = new Random(91344);
        for (int i = 0; i < 321; i++) {
            String a = "k" + random.nextInt(20), b = "k" + random.nextInt(20);
            var word = SequenceSummary.recipe(new GraphRecipe<>("test", "test",
                    List.of(new GraphRecipe.Slot<>(a, 1 + random.nextInt(5))),
                    Map.of(b, (long) (1 + random.nextInt(5)))));
            summaries.add(i % 3 == 2 ? summaries.get(i - 1).then(word) : word);
        }
        for (long bytes : new long[]{512, 64L << 10}) {
            var budget = new PlanningBudget(0, 10_000_000, bytes, () -> false, System::nanoTime);
            try (var order = new PartialOrder<>(summaries, budget); var cache = budget.retained(order)) {
                for (int i = 0; i < summaries.size(); i++) {
                    for (int j = 0; j < i; j++) {
                        var a = summaries.get(i);
                        var b = summaries.get(j);
                        var keys = a.keys();
                        keys.addAll(b.keys());
                        boolean diamond = true;
                        for (var key : keys) {
                            var open = a.required(key).max(b.required(key));
                            var space = a.peak(key).max(b.peak(key));
                            diamond &= unchanged(a, b, key, open, space) && unchanged(b, a, key, open, space);
                        }
                        if (order.independent(i, j) != diamond || order.independent(j, i) != diamond)
                            throw new AssertionError("incorrect commutation " + i + "/" + j);
                    }
                    if (i % 67 == 0) {
                        budget.reserve(bytes);
                        budget.release(bytes);
                        if (budget.reservedBytes() != 0) throw new AssertionError("cache blocked paid successor");
                    }
                }
            }
            if (budget.reservedBytes() != 0) throw new AssertionError("retained pair rows");
        }
    }

    private static boolean unchanged(SequenceSummary<String> first, SequenceSummary<String> second,
                                     String key, BigInteger open, BigInteger space) {
        var held = open.add(first.delta(key));
        var free = space.subtract(first.delta(key));
        if (held.compareTo(second.required(key)) < 0 || free.compareTo(second.peak(key)) < 0) return false;
        // Both orders must also be impossible one unit BELOW either boundary.
        // A producer enabling its consumer doesn't commute with that consumer.
        return (first.required(key).equals(open) || held.equals(second.required(key)))
                && (first.peak(key).equals(space) || free.equals(second.peak(key)));
    }

    private static void pressure() {
        var recipes = new ArrayList<GraphRecipe<String>>();
        var goals = new LinkedHashMap<String, BigInteger>();
        for (int i = 0; i < 65; i++) {
            String key = "p" + i;
            recipes.add(new GraphRecipe<>(key, key, List.of(new GraphRecipe.Slot<>(key, 1L)),
                    Map.of(i < 6 ? "p" + (i + 1) : key, 1L)));
            goals.put(key, i == 6 ? ONE : ZERO);
        }
        Collections.reverse(recipes);
        var stock = Map.of("p0", 1L);
        if (!CountReachabilityTest.bfs(recipes, stock, goals)) throw new AssertionError("wrong chain fixture");
        for (long bytes : new long[]{64L << 10, 96L << 10, 256L << 10, 128L << 20}) {
            long work = -1;
            for (int slice : new int[]{0, 1, 128}) {
                var b = new PlanningBudget(0, 500_000, bytes, () -> false, System::nanoTime);
                try (var owner = new BackwardCoverability<>(recipes, Map.of("p0", ONE), Map.of("p6", ONE),
                        Set.of(), List.of(), b)) {
                    owner.retainFrontier();
                    if (slice == 0) while (!owner.step()) {}
                    else CountFrontierChecks.finish(b, slice, owner::step);
                    if (owner.result() != BackwardCoverability.Result.WITNESS)
                        throw new AssertionError("lost main predecessor under pressure " + bytes);
                    CountReachabilityTest.verifyWord(recipes, stock, goals, owner.witness());
                    if (work != -1 && b.threadTicks() != work) throw new AssertionError("repeated work across slices");
                    work = b.threadTicks();
                    if (!owner.resumeAfterRejection()) throw new AssertionError("dropped retained alternatives");
                    while (!owner.step()) {}
                    if (owner.result() == BackwardCoverability.Result.CLOSED)
                        throw new AssertionError("rejected physical word became a negative proof");
                    if (owner.witness() != null) CountReachabilityTest.verifyWord(recipes, stock, goals, owner.witness());
                } finally {
                    if (b.reservedBytes() != 0) throw new AssertionError("retained state leaked");
                }
            }
        }
    }

    private static void run(int n, boolean paid, boolean reverse) {
        var recipes = new ArrayList<GraphRecipe<String>>();
        var goals = new LinkedHashMap<String, BigInteger>();
        for (int i = 0; i < n; i++) {
            String from = "p" + i;
            String to = i == n - 1 ? "p0" : from;
            recipes.add(new GraphRecipe<>(from, from, List.of(new GraphRecipe.Slot<>(from, 1L)), Map.of(to, 1L)));
            goals.put(from, i == 0 ? ONE : ZERO);
        }
        if (reverse) Collections.reverse(recipes);
        var stock = Map.of("p" + (paid ? n - 1 : 1), 1L);
        boolean reachable = CountReachabilityTest.bfs(recipes, stock, goals);
        if (reachable != paid) throw new AssertionError("wrong independent fixture");
        var keys = List.copyOf(goals.keySet());
        var initial = keys.stream().map(k -> BigInteger.valueOf(stock.getOrDefault(k, 0L))).toList();
        var target = List.copyOf(goals.values());
        var actions = recipes.stream().map(r -> new BackwardCoverability.Action<>(
                new PlanStep.Batch(r.id(), 1), SequenceSummary.recipe(r))).toList();
        for (int mode = 0; mode < 3; mode++) {
            var b = new PlanningBudget(0, 2_000_000, 8L << 20, () -> false, System::nanoTime);
            var journal = new CountProof.Journal(8L << 20);
            b.proofJournal(journal);
            BackwardCoverability.Result result;
            PlanStep word;
            if (mode == 0) {
                try (var model = RecipeCountModel.forShell(recipes, goals, stock, Set.of(), b);
                     var arm = CountReachability.create(model)) {
                    if (arm == null || !CountReachability.smallClosedPopulation(model))
                        throw new AssertionError("tiny population blocked by dimension " + n);
                    CountFrontierChecks.finish(b, 13, arm::step);
                    result = arm.result();
                    word = arm.witness();
                }
            } else if (mode == 1) {
                try (var arm = new ForwardCoverability<>(recipes, keys, initial, target, actions, b)) {
                    CountFrontierChecks.finish(b, 13, arm::step);
                    result = arm.result();
                    word = arm.witness();
                }
            } else {
                try (var arm = new PdrCoverability<>(recipes, keys, initial, target, actions, b)) {
                    CountFrontierChecks.finish(b, 13, arm::step);
                    result = arm.result();
                    word = arm.witness();
                }
            }
            if (b.reservedBytes() != 0) throw new AssertionError("wide frontier leak");
            if (result != (reachable ? BackwardCoverability.Result.WITNESS : BackwardCoverability.Result.CLOSED))
                throw new AssertionError("wrong result for " + n + "/" + mode + "/" + paid + " " + result);
            if (reachable) CountReachabilityTest.verifyWord(recipes, stock, goals, word);
            else {
                if (journal.executions().size() != 1) throw new AssertionError("missing closure");
                var proof = journal.executions().get(0);
                var inputs = recipes.stream().map(r -> keys.stream()
                        .map(k -> BigInteger.valueOf(r.inputs().getOrDefault(k, 0L))).toList()).toList();
                var outputs = recipes.stream().map(r -> keys.stream()
                        .map(k -> BigInteger.valueOf(r.outputs().getOrDefault(k, 0L))).toList()).toList();
                var raw = new ExecutionProof.Target(initial, target, inputs, outputs);
                if (ExecutionProof.verifyAgainst(raw, proof, 1_000_000) != CountProof.Verdict.VERIFIED)
                    throw new AssertionError("closure changed a primitive arc");
            }
        }
    }
}
