// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;


import java.util.*;

/** The two sides of the same resource trade pass separate physical checks. */
public final class CountSupplyArchiveTest {
    private static final Map<String, Long> STOCK = Map.of("s", 1L, "a", 7L, "b", 12L);
    private static final Set<Map<String, Long>> BILLS = Set.of(Map.of("a", 14L), Map.of("b", 9L));

    private static GraphRecipe<String> step(int common, String id, String input, Map<String, Long> more,
                                            Map<String, Long> outputs) {
        var ports = new ArrayList<GraphRecipe.Slot<String>>();
        ports.add(new GraphRecipe.Slot<>(input, 1));
        for (int i = 0; i < common; i++) ports.add(new GraphRecipe.Slot<>("0common" + i, 1L));
        new TreeMap<>(more).forEach((key, n) -> ports.add(new GraphRecipe.Slot<>(key, n)));
        return new GraphRecipe<>(id, id, ports, outputs);
    }

    private static GraphCompiler<String> ring(int length, int common, int shuffle) {
        var rules = new ArrayList<GraphRecipe<String>>();
        rules.add(step(common, "red", "s", Map.of("a", 3L, "b", 1L), Map.of("p1", 1L)));
        rules.add(step(common, "blue", "s", Map.of("a", 1L, "b", 3L), Map.of("p1", 1L)));
        for (int i = 1; i < length; i++)
            rules.add(step(0, "chain" + i, "p" + i, Map.of(), Map.of("p" + (i + 1), 1L)));
        rules.add(step(0, "finish", "p" + length, Map.of(), Map.of("s", 1L, "goal", 1L)));
        if (shuffle != 0) Collections.shuffle(rules, new Random(shuffle));
        return new GraphCompiler<>(rules);
    }

    // Red and blue both return the same carrier. Exhaust the seven lot
    // choices independently of recipe ordering and of the solver's score.
    // Some have the same shortfall in b but draw less of the held b stock.
    private static Set<Map<String, Long>> choices(int common) {
        var openings = new HashSet<Map<String, Long>>();
        for (int mask = 0; mask < 1 << 7; mask++) {
            var held = new TreeMap<String, Long>();
            held.put("s", 1L);
            for (int t = 0; t < 7; t++) {
                boolean red = (mask & (1 << t)) != 0;
                held.merge("a", red ? 3L : 1L, Long::sum);
                held.merge("b", red ? 1L : 3L, Long::sum);
            }
            for (int i = 0; i < common; i++) held.put("0common" + i, 7L);
            openings.add(held);
        }
        return openings;
    }

    private static void check(GraphPlan<String> plan, int common, boolean exhaustive) {
        var rows = new ArrayList<>(List.of(plan));
        rows.addAll(plan.alternatives());
        var openings = choices(common);
        var wanted = new HashSet<>(openings);
        var ends = new HashSet<>(BILLS);
        var unique = new HashSet<Map<String, Long>>();
        for (var choice : rows) {
            if (!PlanRetention.preview(choice) || !choice.target().equals("goal") || choice.amount() != 7 ||
                    choice != plan && !choice.alternatives().isEmpty())
                throw new AssertionError("Invalid choice");
            PlanVerifier.verify(choice.fundedForVerification());
            RefillWordPruningTest.literalVerify(choice, STOCK, Set.of());
            var bill = new HashMap<String, Long>();
            choice.initial().forEach((key, qty) -> {
                long gap = qty - STOCK.getOrDefault(key, 0L);
                if (gap > 0) bill.put(key, gap);
            });
            if (!choice.missing().equals(bill)) throw new AssertionError("Wrong inventory debit");
            if (!openings.contains(choice.initial())) continue; // can also purchase an intermediate
            wanted.remove(choice.initial());
            if (!unique.add(choice.initial())) throw new AssertionError("Repeated allocation");
            if (choice.seeds().getOrDefault("s", 0L) != 1) throw new AssertionError("Automatic seed lost");
            bill.keySet().removeIf(k -> k.startsWith("0common"));
            ends.remove(bill);
        }
        if (!ends.isEmpty() || exhaustive && !wanted.isEmpty())
            throw new AssertionError("Missing initials " + wanted.size() + ", endpoints " + ends);
    }

    private static void run(int length, int common, int shuffle, boolean stop, boolean expand) {
        run(length, common, shuffle, stop, expand, 1_800_000);
    }

    private static void run(int length, int common, int shuffle, boolean stop, boolean expand, long work) {
        var compiler = ring(length, common, shuffle);
        boolean[] expire = {false};
        var b = new PlanningBudget(1000, work, work, 8192, 64L << 20,
                () -> false, () -> expire[0] ? 2_000_000_000L : 0L);
        boolean interrupted = false;
        var graph = new GraphPlanningWork<>(compiler, "goal", 7, STOCK, true, true, b)
                .catalysts(CatalystPolicy.MINIMAL);
        try {
            if (expand) graph.exploreRefillAllocations();
            while (!graph.step()) {
                var snapshot = graph.latest();
                if (!stop || !snapshot.status().originalInfeasible() || snapshot.plan() == null) continue;
                if (!coversEnds(snapshot.plan(), common)) continue;
                long nodes = b.nodes();
                expire[0] = true;
                var answer = graph.limited(new PlanningBudget.Exhausted(PlanningStatus.Stop.TIMEOUT));
                if (b.nodes() != nodes || graph.result() != answer) throw new AssertionError("Replayed after timeout");
                interrupted = true;
                break;
            }
            if (stop && !interrupted) throw new AssertionError("Did not publish before stopping");
            if (!graph.originalProofComplete()) throw new AssertionError("Lost the original inventory proof");
            check(graph.result(), common, expand && !stop);
        } finally { graph.close(); }
        if (b.reservedBytes() != 0) throw new AssertionError("Unreleased state " + b.reservedBytes());
    }

    private static boolean coversEnds(GraphPlan<String> plan, int common) {
        var missing = new HashSet<>(BILLS);
        var menu = new ArrayList<>(List.of(plan));
        menu.addAll(plan.alternatives());
        for (var choice : menu) {
            if (choice.missing().size() != common + 1 || choice.seeds().getOrDefault("s", 0L) != 1) continue;
            if (choice.missing().getOrDefault("a", 0L) == 14) missing.remove(Map.of("a", 14L));
            if (choice.missing().getOrDefault("b", 0L) == 9) missing.remove(Map.of("b", 9L));
        }
        return missing.isEmpty();
    }

    public static void main(String[] args) {
        for (int common : List.of(0, 39, 209)) {
            run(194, common, 0, true, false);
            run(194, common, 0, false, true);
            var b = new PlanningBudget(0, 1_800_000, () -> false);
            try (var search = new CountSupplySearch<>(ring(4, common, 0), "goal", 7, STOCK, Set.of(), true, b, 0)) {
                while (!search.step()) {}
                if (!search.blocked()) throw new AssertionError("Missing inventory proof");
                long nodes = b.nodes();
                check(search.result(), common, false);
                if (b.nodes() != nodes) throw new AssertionError("Double billing on archive reads");
            }
            if (b.reservedBytes() != 0) throw new AssertionError("Leaked archive");
        }
        // Continuing past the first complete set of splits used to charge
        // every historical predecessor summary. A wider work budget then
        // evicted already verified endpoints even on an otherwise idle heap.
        run(194, 209, 0, false, true, 2_400_000);
        for (int seed = 1; seed < 6; seed++) run(4 + seed, seed, seed, false, true);
    }
}
