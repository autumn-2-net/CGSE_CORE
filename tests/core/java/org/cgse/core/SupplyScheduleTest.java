// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** Individual capacity estimates can overstate joint supply. Debit every
 * physical batch in the returned word, including the shared stock. */
public final class SupplyScheduleTest {
    private static final String T = "target";

    private static void replay(PlanStep step, Map<String, GraphRecipe<String>> source,
                               Map<String, Long> live) {
        if (step instanceof PlanStep.Sequence sequence) {
            for (var child : sequence.children()) replay(child, source, live);
        } else if (step instanceof PlanStep.Repeat repeat) {
            for (long i = 0; i < repeat.times(); i++) replay(repeat.body(), source, live);
        } else if (step instanceof PlanStep.Batch batch) {
            var recipe = Objects.requireNonNull(source.get(batch.recipe()));
            recipe.inputs().forEach((k, n) -> {
                long remain = live.merge(k, -Math.multiplyExact(n, batch.runs()), Math::addExact);
                if (remain < 0) throw new AssertionError("spent twice " + k);
            });
            recipe.outputs().forEach((k, n) ->
                    live.merge(k, Math.multiplyExact(n, batch.runs()), Math::addExact));
        }
    }

    private static void run(int n, boolean reverse, boolean feedback, boolean shortByOne) {
        var inventory = new LinkedHashMap<String, Long>();
        var rows = new ArrayList<GraphRecipe<String>>();
        long target = 0, ore = 0;
        for (int i = 0; i < n; i++) {
            String id = "feed" + i;
            long copies = 1 + i % 4, size = 1 + i % 3;
            rows.add(new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(id, 1),
                    new GraphRecipe.Slot<>("ore", size)), Map.of("M", size, "D", size)));
            target += size * copies;
            ore += size * copies;
            inventory.put(id, copies);
        }
        inventory.put("ore", ore - (shortByOne ? 1 : 0));
        inventory.put(T, target + 1); // cannot satisfy a fresh-production order
        if (feedback) rows.add(new GraphRecipe<>("loop", "loop", List.of(
                new GraphRecipe.Slot<>("M", 3), new GraphRecipe.Slot<>("D", 1)), Map.of("D", 2L)));
        rows.add(new GraphRecipe<>("end", "end", List.of(
                new GraphRecipe.Slot<>("M", 1), new GraphRecipe.Slot<>("D", 1)), Map.of(T, 1L)));
        if (reverse) Collections.reverse(rows);
        var source = new LinkedHashMap<String, GraphRecipe<String>>();
        for (var row : rows) source.put(row.id(), row);
        // Each T needs one M. Only raw ore yields M, one for one.
        var budget = new PlanningBudget(0, shortByOne ? 65536 : 8192, 8L << 20, () -> false, System::nanoTime);
        try {
            var solver = new GraphPlanner<>(new GraphCompiler<>(rows));
            var plan = solver.plan(T, target, inventory, false, true, budget);
            if (shortByOne) {
                if (plan.status().executable()) throw new AssertionError("overcommitted the shared input");
            } else if (!plan.status().executable()) throw new AssertionError("lost supply " + budget.diagnostics());
            if (plan.status().executable() || !plan.missingExact().isEmpty()) {
                PlanVerifier.verify(plan.status().executable() ? plan : plan.fundedForVerification());
                var paid = new LinkedHashMap<>(inventory);
                plan.missingExact().forEach((k, x) -> paid.merge(k, x.longValueExact(), Math::addExact));
                long start = paid.get(T);
                replay(plan.steps(), source, paid);
                if (paid.get(T) - start < target) throw new AssertionError("used opening target");
            }
        } catch (PlanningBudget.Exhausted limit) {
            if (!shortByOne || limit.limit() != PlanningStatus.Stop.SEARCH_LIMIT) throw limit;
        } finally {
            if (budget.reservedBytes() != 0) throw new AssertionError("ledger leak " + budget.reservedBytes());
        }
    }

    private static boolean turn(PlanningBudget b, int width, java.util.function.BooleanSupplier op) {
        long before = b.serviceTicks();
        boolean done = CountFrontierChecks.visit(b, 1, op);
        if (b.serviceTicks() - before >= (long) width * PlanningBudget.Operation.SCAN.ticks)
            throw new AssertionError("A complete wide row occupied one service unit");
        return done;
    }

    // Both suppliers can start. Counting one as the only producer partway
    // through the other row, or stopping halfway through its credit, is unsafe.
    private static void wide(boolean reverse) {
        int width = 192;
        var outputs = new LinkedHashMap<String, Long>();
        outputs.put(T, 1L);
        for (int i = 0; i < width; i++) outputs.put("side" + i, 1L);
        var arc = List.of(new GraphRecipe.Slot<>("raw", 1));
        var wide = new GraphRecipe<>("a", "a", arc, outputs);
        var other = new GraphRecipe<>("b", "b", arc, Map.of(T, 1L));
        var c = new GraphCompiler<>(reverse ? List.of(other, wide) : List.of(wide, other));
        var initial = Map.of("raw", 2L);
        for (int attempt = 0; attempt < 3; attempt++) {
            var b = new PlanningBudget(0, 4_000_000, 4_000_000, 8192, 32L << 20, () -> false, System::nanoTime);
            try (var q = new ConservationAnalysis<>(c, T, 2, initial, Set.of(), Map.of(), Set.of(), b)) {
                while (!turn(b, width, () -> q.step() || q.readyForElimination())) {
                    if (q.takeProposal(true) != null) throw new AssertionError("Partial propagation escaped");
                }
                try (var s = q.takeProposal(true)) {
                    if (s == null) throw new AssertionError("Missing complete activation");
                    while (!turn(b, width, s::step))
                        if (s.funded()) throw new AssertionError("Unfinished batch");
                    if (!s.funded()) throw new AssertionError("Lost funded schedule");
                    var stock = new HashMap<>(initial);
                    replay(s.steps(), s.bindings(), stock);
                    if (stock.get(T) != 2L || stock.get("raw") != 0L)
                        throw new AssertionError("Wrong physical delivery");
                    for (var key : outputs.keySet()) if (!key.equals(T) &&
                            stock.getOrDefault(key, 0L) !=
                                    stock.getOrDefault("side0", 0L).longValue())
                        throw new AssertionError("Partial output credit");
                }
                while (!turn(b, width, q::step)) {}
                if (q.blocked()) throw new AssertionError("Rejected a replayed witness");
            } finally {
                if (b.reservedBytes() != 0) throw new AssertionError("Leaked activation or matrix");
            }
        }
    }

    public static void main(String[] args) {
        wide(false);
        wide(true);
        for (int n : new int[]{7, 23, 48})
            for (boolean rev : List.of(false, true))
                for (boolean feedback : List.of(false, true))
                    for (boolean missing : List.of(false, true)) run(n, rev, feedback, missing);
    }
}
