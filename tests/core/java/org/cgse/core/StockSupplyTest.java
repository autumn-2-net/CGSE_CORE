// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Raw execution, exhaustive small covers, proof scope and interruptions of stock probes. */
public final class StockSupplyTest {
    private static PlanningBudget budget(long work, long bytes) {
        return new PlanningBudget(0, work, work, 0, bytes, () -> false, System::nanoTime);
    }

    private static GraphRecipe<String> rule(String id, Map<String, Long> outputs, String... inputs) {
        return new GraphRecipe<>(id, id, Arrays.stream(inputs).map(k -> new GraphRecipe.Slot<>(k, 1)).toList(), outputs);
    }

    private static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }

    private static void replay(PlanStep steps, List<GraphRecipe<String>> originals, Map<String, Long> stock, long amount) {
        var rows = new HashMap<String, GraphRecipe<String>>();
        for (var recipe : originals) rows.put(recipe.id(), recipe);
        var flow = PrimitivePlanOracle.summary(steps, rows, new IdentityHashMap<>());
        flow.need().forEach((key, debit) -> check(debit.compareTo(BigInteger.valueOf(stock.getOrDefault(key, 0L))) <= 0));
        check(flow.delta().getOrDefault("T", BigInteger.ZERO).compareTo(BigInteger.valueOf(amount)) >= 0);
    }

    private static boolean brute(int[] masks, int free) {
        if (free == 0) return true;
        for (int mask : masks)
            if ((free & mask) == mask && (mask & Integer.lowestOneBit(free)) != 0 && brute(masks, free ^ mask)) return true;
        return false;
    }

    private static void smallCovers() {
        var random = new Random(97213);
        int positives = 0, negatives = 0;
        for (int z = 0; z < 500; z++) {
            int width = random.nextInt(2, 5), batches = random.nextInt(2, 6), columns = width * batches;
            int[] masks = new int[random.nextInt(batches, 19)];
            var stock = new HashMap<String, Long>();
            var recipes = new ArrayList<GraphRecipe<String>>();
            for (int i = 0; i < columns; i++) stock.put("k" + i, 1L);
            for (int i = 0; i < masks.length; i++) {
                var keys = new LinkedHashSet<String>();
                while (keys.size() < width) {
                    int col = random.nextInt(columns);
                    masks[i] |= 1 << col;
                    keys.add("k" + col);
                }
                recipes.add(rule("r" + i, Map.of("T", 7L), keys.toArray(String[]::new)));
            }
            boolean expected = brute(masks, (1 << columns) - 1);
            if (expected) positives++; else negatives++;
            var b = budget(5_000_000, 1 << 20);
            long amount = batches * 7L - 2;
            var graph = new GraphCompiler<>(recipes);
            try (var cover = DisjointSupply.begin(graph.producers("T"), "T", amount, stock, b)) {
                check(cover != null);
                cover.checkScope(graph);
                while (!cover.step(null, null)) {}
                var picked = cover.selection();
                check(!picked.isEmpty() == expected);
                check(cover.exhaustedStock() != expected);
                if (expected) {
                    check(picked.size() == batches);
                    var word = new ArrayList<PlanStep>();
                    for (var r : picked) word.add(new PlanStep.Batch(r.id(), 1));
                    replay(new PlanStep.Sequence(word), recipes, stock, amount);
                }
            }
            check(b.reservedBytes() == 0);
        }
        check(positives > 0 && negatives > 0);
    }

    private static List<GraphRecipe<String>> ring(int n, Map<String, Long> stock) {
        var rows = new ArrayList<GraphRecipe<String>>();
        for (int i = 0; i < n; i++) {
            stock.put("a" + i, 1L);
            stock.put("b" + i, 1L);
            rows.add(rule("left" + i, Map.of("T", 1L), "a" + i, "b" + i));
            rows.add(rule("right" + i, Map.of("T", 1L), "a" + i, "b" + ((i + 1) % n)));
        }
        return rows;
    }

    private static void parallel() throws Exception {
        for (int workers : new int[] {1, 2, 4}) {
            try (var scheduler = new PlanningScheduler(workers, 2, 1, 2_000_000L)) {
                for (int n : new int[] {31, 32, 33, 65, 127}) {
                    var stock = new HashMap<String, Long>();
                    var recipes = ring(n, stock);
                    var b = budget(4_000_000, 32L << 20);
                    var work = new GraphPlanner<>(new GraphCompiler<>(recipes)).begin("T", n, stock, false, true, b);
                    var plan = scheduler.submit(work, b).get(15, TimeUnit.SECONDS);
                    check(plan.feasible() && plan.missingExact().isEmpty());
                    PlanVerifier.verify(plan);
                    replay(plan.steps(), recipes, stock, n);
                    check(b.reservedBytes() == 0);
                }
            }
        }
    }

    private static void interruption() {
        var stock = new HashMap<String, Long>();
        var family = ring(90, stock);
        var tiny = budget(2_000_000, 512);
        check(DisjointSupply.begin(family, "T", 90, stock, tiny) == null && tiny.reservedBytes() == 0);
        // Work already charged to unrelated continuations is not a
        // deadline for this frontier. Leave exactly its own measured cost.
        long cost = coverCost(family, stock, 2_000_000, 0);
        check(coverCost(family, stock, cost + 50_000, 50_000) == cost);
        var stop = new AtomicBoolean();
        var b = new PlanningBudget(0, 1_000_000, 1_000_000, 0, 1 << 20, stop::get, System::nanoTime);
        try (var cover = DisjointSupply.begin(family, "T", 90, stock, b)) {
            check(!cover.step(null, null) && b.searchWork() > 0);
            stop.set(true);
            try {
                while (!cover.step(null, null)) {}
                throw new AssertionError("cancelled mask load completed");
            } catch (CancellationException expected) {
                check(cover.selection().isEmpty());
            }
        }
        check(b.reservedBytes() == 0);

        stock.put("a1", 2L);
        try (var cover = DisjointSupply.begin(family, "T", 90, stock, b = budget(2_000_000, 1 << 20))) {
            while (!cover.step(null, null)) {}
            check(cover.selection().isEmpty());
        }
        check(b.reservedBytes() == 0);
    }

    private static long coverCost(List<GraphRecipe<String>> family, Map<String, Long> stock, long work, long foreign) {
        var b = budget(work, 1 << 20);
        try (var cover = DisjointSupply.begin(family, "T", 90, stock, b)) {
            check(cover != null && !cover.step(null, null));
            b.charge(foreign);
            while (!cover.step(null, null)) {}
            var word = cover.selection().stream().<PlanStep>map(r -> new PlanStep.Batch(r.id(), 1)).toList();
            replay(new PlanStep.Sequence(word), family, stock, 90);
        }
        check(b.reservedBytes() == 0);
        return b.searchWork() - foreign;
    }

    private static long backchain(List<GraphRecipe<String>> recipes, Map<String, Long> stock, long amount,
                                  long work, boolean expect) {
        var b = budget(work, 1 << 20);
        try (var walk = new StockBackchain<>(new GraphCompiler<>(recipes), "T", amount, stock, CatalystPolicy.STOCK, b)) {
            while (!walk.step()) {}
            check(expect == walk.funded());
            if (expect) replay(walk.steps(), recipes, stock, amount);
        }
        check(b.reservedBytes() == 0 && b.searchWork() <= work);
        return b.searchWork();
    }

    private static void prefixes() {
        var tool = rule("tool", Map.of("T", 1L, "C", 1L), "A", "C");
        var stock = Map.of("C", 1L, "A", Long.MAX_VALUE);
        // Completion on the last charged operation remains a valid proposal.
        long cost = backchain(List.of(tool), stock, Long.MAX_VALUE, 1000, true);
        check(backchain(List.of(tool), stock, Long.MAX_VALUE, cost, true) == cost);
        var limited = budget(cost - 1, 1 << 20);
        try (var walk = new StockBackchain<>(new GraphCompiler<>(List.of(tool)), "T", Long.MAX_VALUE, stock,
                CatalystPolicy.STOCK, limited)) {
            try {
                while (!walk.step()) {}
                throw new AssertionError("Missed unpaid final operation");
            } catch (PlanningBudget.Exhausted stop) {
                check(stop.limit() == PlanningBudget.Limit.SEARCH_LIMIT && !walk.funded());
            }
        }
        check(limited.reservedBytes() == 0);
        backchain(List.of(tool), Map.of("A", 1L), 1, 1000, false);
        backchain(List.of(rule("double", Map.of("T", 1L), "A", "A")), stock, Long.MAX_VALUE, 1000, false);
        var graph = List.of(rule("finish", Map.of("T", 1L), "A", "B"),
                rule("one", Map.of("A", 1L), "X"), rule("two", Map.of("B", 1L), "Y"),
                rule("late", Map.of("Y", 1L), "X"), rule("new", Map.of("X", 1L), "S"),
                rule("back", Map.of("X", 1L), "A"));
        backchain(graph, Map.of("S", 2L), 1, 5000, true);
        backchain(graph, Map.of("S", 1L), 1, 5000, false);
        backchain(List.of(rule("t", Map.of("T", 1L), "X"), rule("ab", Map.of("X", 1L), "Y"),
                rule("ba", Map.of("Y", 1L), "X")), Map.of("C", 1L), 1, 1000, false);
        // A product used as collateral may not be counted as new delivery.
        backchain(List.of(rule("grow", Map.of("T", 2L), "T")), Map.of("T", 1L), 1, 1000, false);
    }

    private static void partialOffers() {
        // The second bid was live on the first scan but competes with
        // the chosen producer for X. Its advertised gain no longer exists.
        var offers = new ArrayList<>(List.of(
                rule("large", Map.of("T", 3L), "X"), rule("stale", Map.of("T", 2L), "X"),
                rule("next", Map.of("T", 2L), "Y"), rule("last", Map.of("T", 1L), "Z")));
        for (int i = 0; i < 2; i++) {
            Collections.reverse(offers);
            backchain(offers, Map.of("X", 1L, "Y", 1L, "Z", 1L), 6, 1000, true);
            backchain(offers, Map.of("X", 1L, "Y", 1L), 6, 1000, false);
        }
        var family = new ArrayList<GraphRecipe<String>>();
        var inventory = new HashMap<String, Long>();
        for (int i = 0; i < 192; i++) {
            String key = "key" + i;
            inventory.put(key, 1L);
            family.add(rule(key, Map.of("T", 1L), key, "ore"));
        }
        inventory.put("ore", 192L);
        long work = backchain(family, inventory, 192, 8192, true);
        var b = budget(8192, 1 << 20);
        try (var walk = new StockBackchain<>(new GraphCompiler<>(family), "T", 192, inventory,
                CatalystPolicy.STOCK, b)) {
            while (b.searchWork() < work / 2) check(!walk.step());
            b.cancel();
            try {
                while (!walk.step()) {}
                throw new AssertionError("Cancelled partial supplier finished");
            } catch (CancellationException expected) { check(!walk.funded()); }
        }
        check(b.reservedBytes() == 0);
    }

    private static void workingCapital() {
        var recipes = List.of(rule("fill", Map.of("I", 1L), "borrow", "raw"),
                rule("transfer", Map.of("J", 1L), "I"),
                rule("settle", Map.of("T", 1L, "borrow", 1L), "J"),
                rule("mint", Map.of("borrow", 1L), "metal"));
        long demand = 18;
        for (int width : new int[] {2, 3, 6}) {
            var b = budget(1_000_000, 16L << 20);
            var stock = Map.of("borrow", demand, "raw", demand, "metal", demand);
            var w = new GraphPlanningWork<>(new GraphCompiler<>(recipes), "T", demand, stock, true, true, b)
                    .catalysts(new CatalystPolicy(width, 0));
            var plan = PlanRetention.solve(w, b);
            check(plan.feasible() && !plan.initial().containsKey("metal"));
            check(plan.initial().get("borrow") == width);
            replay(plan.steps(), recipes, stock, demand);
            check(b.reservedBytes() == 0);
        }
        // A credit on an unrelated sibling does not turn this chain into
        // a loan. The consumer can be paid entirely out of raw material.
        backchain(List.of(rule("ship", Map.of("T", 1L), "A", "B"),
                rule("credit", Map.of("A", 1L, "I", 1L), "raw"),
                rule("use", Map.of("B", 1L), "I"), rule("buy", Map.of("I", 1L), "spare")),
                Map.of("raw", demand, "spare", demand), demand, 5000, true);
    }

    private static void coverScope() {
        var left = rule("left", Map.of("T", 1L), "a", "b");
        var right = rule("right", Map.of("T", 1L), "a", "c");
        var omitted = rule("other", Map.of("T", 1L), "c", "d");
        var feed = rule("supply", Map.of("a", 1L), "d");
        var held = Map.of("a", 1L, "b", 1L, "c", 1L, "d", 1L);
        var subset = List.of(left, right);
        for (var graph : List.of(
                new GraphCompiler<>(List.of(left, right, omitted), Map.of("T", subset)),
                new GraphCompiler<>(List.of(left, right, feed)),
                new GraphCompiler<>(subset, GraphMode.ACYCLIC, List.of(left, right, omitted)))) {
            var b = budget(200_000, 1 << 20);
            try (var cover = DisjointSupply.begin(graph.producers("T"), "T", 2, held, b)) {
                check(cover != null);
                cover.checkScope(graph);
                while (!cover.step(null, null)) {}
                check(cover.selection().isEmpty() && !cover.exhaustedStock());
            }
            check(b.reservedBytes() == 0);
        }
    }

    private static void wholeOrder() {
        var rows = new ArrayList<>(List.of(
                rule("left", Map.of("T", 1L), "a", "b"),
                rule("right", Map.of("T", 1L), "a", "c"),
                rule("below", Map.of("T", 1L), "b", "c")));
        var stock = Map.of("a", 1L, "b", 1L, "c", 1L, "d", 1L);
        for (boolean connected : new boolean[] { false, true }) {
            if (connected) rows.add(rule("more", Map.of("a", 1L), "d"));
            var graph = new GraphCompiler<>(rows);
            for (boolean show : new boolean[] { true, false }) {
                var b = budget(300_000, 8 << 20);
                var job = new GraphPlanner<>(graph).begin("T", 2, stock, false, true, b).missingPreview(show);
                try {
                    while (!job.step()) {}
                    check(job.latest().originalInfeasible() != connected);
                    var plan = job.result();
                    check(plan.feasible() == connected);
                    if (connected) replay(plan.steps(), rows, stock, 2);
                    else if (show) {
                        check(!plan.missingExact().isEmpty());
                        var paid = new HashMap<>(stock);
                        plan.missingExact().forEach((k, v) -> paid.merge(k, v.longValueExact(), Math::addExact));
                        replay(plan.steps(), rows, paid, 2);
                    } else check(plan.missingExact().isEmpty());
                } finally { job.close(); }
                check(b.reservedBytes() == 0);
            }
        }
    }

    public static void main(String[] args) throws Exception {
        wholeOrder();
        coverScope();
        partialOffers();
        workingCapital();
        prefixes();
        smallCovers();
        interruption();
        parallel();
        System.out.println("StockSupplyTest PASS");
    }
}
