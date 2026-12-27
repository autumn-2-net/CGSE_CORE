// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.function.LongSupplier;

/** Two incomparable funded trades. A smaller S4 loan costs one more R. A cutoff cannot wipe that paid option. */
public final class SeedArchiveGateTest {
    private static GraphRecipe<String> recipe(String id, long loan, long raw, String out) {
        var inputs = List.of(new GraphRecipe.Slot<>("S", loan), new GraphRecipe.Slot<>("R", raw));
        return new GraphRecipe<>(id, id, inputs, Map.of(out, 1L, "S", loan));
    }

    private static final class Clock implements LongSupplier {
        boolean arm, observed;

        @Override public long getAsLong() {
            if (!observed && arm) {
                for (var frame : Thread.currentThread().getStackTrace())
                    if (frame.getClassName().equals(GraphPlanningWork.class.getName()) &&
                            frame.getMethodName().equals("verifyFinalProduction")) { observed = true; break; }
            }
            return observed && arm ? 2_000_000_000L : 0L;
        }
    }

    private enum Inventory { FUNDED, RAW, SECONDARY }

    private static boolean paid(GraphPlanningWork<?> owner) {
        try {
            var field = GraphPlanningWork.class.getDeclaredField("seedOptimization");
            field.setAccessible(true);
            var child = (SeedPortfolio<?>) field.get(owner);
            return child != null && !child.result().alternatives().isEmpty();
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
        }
    }

    private static void order(Inventory inventory, String mode) {
        boolean direct = mode.endsWith("Direct"), force = !mode.startsWith("ordinary");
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
        if (mode.contains("Reverse")) {
            rules = new ArrayList<>(rules);
            Collections.reverse(rules);
        }
        var stock = funded ? Map.of("S", 8L, "R", 2L) : alternate ? Map.of("S", 8L, "P", 1L) : Map.of("S", 8L);
        var clock = new Clock();
        boolean joining = mode.contains("Join");
        clock.arm = !joining && mode.startsWith("cut");
        var b = new PlanningBudget(1000, 2_000_000, 2_000_000, 8192, 64L << 20, () -> false, clock);
        var w = new GraphPlanningWork<>(new GraphCompiler<>(rules), "T", 1, stock,
                true, force, b).catalysts(CatalystPolicy.MINIMAL);
        try {
            GraphPlan<String> answer = null;
            boolean limited = false;
            try {
                while (!w.step()) {
                    // The checked union may be published before final selection.
                    // Force a cutoff at that event, regardless of which algorithm won.
                    if (joining && w.latest().plan() != null && !w.latest().plan().alternatives().isEmpty()) {
                        limited = true;
                        answer = w.limited(new PlanningBudget.Exhausted(PlanningBudget.Limit.TIMEOUT));
                        break;
                    }
                    // A complete bound can settle in the same call as the
                    // child. Interrupt while that child still owns the union.
                    if (mode.startsWith("owner") && paid(w)) {
                        limited = true;
                        answer = w.limited(new PlanningBudget.Exhausted(PlanningBudget.Limit.MEMORY_LIMIT));
                        break;
                    }
                }
                if (answer == null) answer = w.result();
            } catch (PlanningBudget.Exhausted stop) {
                if (!clock.arm || !clock.observed || stop.limit() != PlanningBudget.Limit.TIMEOUT) throw stop;
                limited = true;
                answer = w.limited(stop);
            }
            var rows = new ArrayList<>(List.of(answer)); rows.addAll(answer.alternatives());
            var actual = new LinkedHashSet<Map<String, Long>>();
            for (var p : rows) {
                PlanVerifier.verify(funded ? p : p.fundedForVerification());
                Map<String,Long> expected = funded ? Map.of() : Map.of("R", p.initial().get("R"));
                if (p.feasible() != funded || !funded && !PlanRetention.preview(p) ||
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
            if (mode.startsWith("owner") && !limited) throw new AssertionError("Missed owner cut");
            if (joining && !limited) throw new AssertionError("Missed archive cut");
            long cost = b.nodes();
            if (!w.step() || w.result() != answer || b.nodes() != cost) throw new AssertionError("Not terminal");
        } finally {
            w.close();
            if (b.reservedBytes() != 0) throw new AssertionError("leak " + b.reservedBytes());
        }
    }

    public static void main(String[] args) {
        for (String mode : List.of("whole", "cut", "owner", "ordinary")) {
            order(Inventory.FUNDED, mode);
            order(Inventory.FUNDED, mode + "Direct");
            order(Inventory.SECONDARY, mode);
            order(Inventory.RAW, mode);
        }
        order(Inventory.SECONDARY, "cutJoin");
        order(Inventory.RAW, "cutJoin");
        order(Inventory.SECONDARY, "wholeReverse");
        order(Inventory.RAW, "wholeReverse");
        order(Inventory.SECONDARY, "cutJoinReverse");
        order(Inventory.RAW, "cutJoinReverse");
    }
}
