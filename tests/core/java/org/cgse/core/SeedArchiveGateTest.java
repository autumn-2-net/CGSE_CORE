// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** Two incomparable funded trades. A smaller S4 loan costs one more R. A cutoff cannot wipe that paid option. */
public final class SeedArchiveGateTest {
    private static GraphRecipe<String> recipe(String id, long loan, long raw, String out) {
        var inputs = List.of(new GraphRecipe.Slot<>("S", loan), new GraphRecipe.Slot<>("R", raw));
        return new GraphRecipe<>(id, id, inputs, Map.of(out, 1L, "S", loan));
    }

    private enum Inventory { FUNDED, RAW, SECONDARY }

    private static void order(Inventory inventory, boolean direct, boolean force, boolean reverse,
                              PlanningStatus.Stop cut) {
        var mode = List.of("force=" + force, "direct=" + direct, "reverse=" + reverse, "cut=" + cut);
        boolean funded = inventory == Inventory.FUNDED;
        boolean alternate = inventory == Inventory.SECONDARY;
        var first = recipe("first", 8, 1, "T");
        String out = funded && direct ? "T" : "M";
        var other = alternate
                ? new GraphRecipe<>("smaller", "smaller", List.of(new GraphRecipe.Slot<>("S", 4),
                        new GraphRecipe.Slot<>("R", 1), new GraphRecipe.Slot<>("P", 1)), Map.of(out, 1L, "S", 4L))
                : recipe("smaller", 4, 2, out);
        var finish = new GraphRecipe<>("finish", "finish", List.of(new GraphRecipe.Slot<>("M", 1)), Map.of("T", 1L));
        var rules = out.equals("T") ? List.of(first, other) : List.of(first, other, finish);
        if (reverse) {
            rules = new ArrayList<>(rules);
            Collections.reverse(rules);
        }
        var stock = funded ? Map.of("S", 8L, "R", 2L) : alternate ? Map.of("S", 8L, "P", 1L) : Map.of("S", 8L);
        var clock = new java.util.concurrent.atomic.AtomicLong();
        var b = new PlanningBudget(1000, 2_000_000, 64L << 20, () -> false, clock::get);
        var w = new GraphPlanningWork<>(new GraphCompiler<>(rules), "T", 1, stock,
                true, force, b).catalysts(CatalystPolicy.MINIMAL);
        try {
            GraphPlan<String> answer = null;
            boolean limited = false;
            while (!w.step()) {
                var latest = w.latest().plan();
                if (cut == null || latest == null || latest.alternatives().isEmpty()) continue;
                var loans = new HashSet<Long>();
                loans.add(latest.initial().get("S"));
                for (var row : latest.alternatives()) loans.add(row.initial().get("S"));
                if (!loans.containsAll(List.of(4L, 8L))) continue;
                if (cut == PlanningStatus.Stop.TIMEOUT) {
                    clock.set(2_000_000_000L);
                    while (!w.step()) { }
                    answer = w.result();
                } else {
                    answer = w.limited(new PlanningBudget.Exhausted(cut));
                }
                limited = true;
                break;
            }
            if (answer == null) answer = w.result();
            var rows = new ArrayList<>(List.of(answer)); rows.addAll(answer.alternatives());
            var actual = new LinkedHashSet<Map<String, Long>>();
            for (var p : rows) {
                PlanVerifier.verify(funded ? p : p.fundedForVerification());
                Map<String,Long> expected = funded ? Map.of() : Map.of("R", p.initial().get("R"));
                if (p.status().executable() != funded || !funded && !PlanRetention.preview(p) ||
                        !p.missing().equals(expected) || !p.target().equals("T") || p.amount() != 1 ||
                        !actual.add(p.initial()) || p != answer && !p.alternatives().isEmpty() ||
                        SequenceSummary.of(p.steps(), p.recipes()).delta("T").longValueExact() != 1)
                    throw new AssertionError("Unverified choice " + inventory + " " + mode);
                if ((funded || alternate) && !p.seeds().equals(Map.of("S", p.initial().get("S"))))
                    throw new AssertionError("Lost guaranteed return " + p.initial());
            }
            var second = alternate ? Map.of("S", 4L, "R", 1L, "P", 1L) : Map.of("S", 4L, "R", 2L);
            if (!actual.equals(Set.of(Map.of("S", 8L, "R", 1L), second)))
                throw new AssertionError("Missing paid trade " + inventory + " " + mode + " " + actual);
            if (funded && !answer.seeds().equals(Map.of("S", 4L))) throw new AssertionError("Lost reduced loan");
            if (cut != null && !limited) throw new AssertionError("No paid handoff " + inventory + " " + mode);
            long cost = b.nodes();
            if (!w.step() || w.result() != answer || b.nodes() != cost) throw new AssertionError("Not terminal");
        } finally {
            w.close();
            if (b.reservedBytes() != 0) throw new AssertionError("leak " + b.reservedBytes());
        }
    }

    public static void main(String[] args) {
        for (var inventory : Inventory.values()) {
            for (boolean direct : inventory == Inventory.FUNDED ? List.of(false, true) : List.of(false))
                // In the fully funded control, visit the more expensive loan
                // first so that an actual handoff occurs before completion.
                for (boolean reverse : inventory == Inventory.FUNDED ? List.of(false) : List.of(false, true))
                    for (boolean force : List.of(false, true)) {
                        order(inventory, direct, force, reverse, null);
                        order(inventory, direct, force, reverse, PlanningStatus.Stop.TIMEOUT);
                        order(inventory, direct, force, reverse, PlanningStatus.Stop.MEMORY_LIMIT);
                    }
        }
    }
}
