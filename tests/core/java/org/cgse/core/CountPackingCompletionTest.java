// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

/** A real packing frontier must keep its paid work across owner changes. */
public final class CountPackingCompletionTest {
    private static int checks;

    private record Fixture(List<GraphRecipe<String>> recipes, Map<String, Long> stock, long amount) {}

    public static void main(String[] args) throws Exception {
        Fixture fixture = fixture();
        var budget = new PlanningBudget(0, 40_000_000, 256L << 20, () -> false, System::nanoTime);
        try (var search = new IntegerCountSearch<>(new GraphCompiler<>(fixture.recipes), "goal", fixture.amount,
                fixture.stock, Map.of(), Set.of(), Set.of(), false, true, budget, System.nanoTime())) {
            long start = budget.searchWork();
            var task = new FutureTask<>(() -> visit(search, budget, fixture));
            new Thread(task, "packing-visitor").start();
            boolean complete = task.get();
            check(budget.searchWork() > start, "Visitor paid no search work");
            if (!complete) {
                long transferred = budget.searchWork();
                budget.compilationCharge(1);
                check(budget.searchWork() == transferred, "Compilation debited search");
                complete = visit(search, budget, fixture);
                check(budget.searchWork() > transferred, "Handoff reset work or stalled search");
            }
            check(!search.infeasible(), "A replayable original witness cannot be rejected");
            if (!complete) {
                check(search.result() == null, "Partial counts became a plan");
                long remaining = budget.remainingWork();
                check(remaining > 0, "Two visits consumed the entire request");
                budget.charge(remaining - 1);
                budget.compilationCharge(1);
                check(budget.remainingWork() == 1, "Compilation changed the available work");
                budget.cancel();
                try { search.step(); throw new AssertionError("Cancelled packing search continued"); }
                catch (CancellationException expected) { checks++; }
            }
        }
        check(budget.reservedBytes() == 0, "Packing handoff leaked");
        System.out.println("Packing completion and ledger checks=" + checks);
    }

    private static boolean visit(IntegerCountSearch<String> search, PlanningBudget budget, Fixture fixture) {
        long before = budget.searchWork();
        do {
            if (search.step()) {
                var plan = search.result();
                check(plan != null && plan.status().executable(), "A successful witness must be executable");
                var recipes = new HashMap<String, GraphRecipe<String>>();
                for (var recipe : fixture.recipes) recipes.put(recipe.id(), recipe);
                HistoricalFixtures.verify(new HistoricalFixtures.Fixture("packing", fixture.recipes, fixture.stock,
                        "goal", fixture.amount, true), HistoricalFixtures.summary(plan.steps(), recipes));
                return true;
            }
        } while (budget.searchWork() - before < 50_000);
        return false;
    }

    private static Fixture fixture() throws Exception {
        String input = String.join("\n", Files.readAllLines(Path.of("tests/core/data/packing-rounding-100.txt"))
                .stream().filter(line -> !line.startsWith("#")).toList());
        try (var scanner = new Scanner(input)) {
            int n = scanner.nextInt(), m = scanner.nextInt();
            long[][] rows = new long[m][n]; long[] rhs = new long[m]; int demand = -1;
            for (int r = 0; r < m; r++) {
                rhs[r] = scanner.nextLong();
                boolean negative = true, positive = true;
                for (int i = 0; i < n; i++) {
                    rows[r][i] = scanner.nextLong(); negative &= rows[r][i] < 0; positive &= rows[r][i] > 0;
                }
                check(positive || negative, "Fixture must use capacity or delivery rows");
                if (negative) { check(demand == -1, "Multiple delivery rows"); demand = r; }
            }
            check(demand >= 0, "No delivery row");
            var stock = new LinkedHashMap<String, Long>();
            for (int r = 0; r < m; r++) if (r != demand) stock.put("cap" + r, rhs[r]);
            var recipes = new ArrayList<GraphRecipe<String>>();
            for (int i = 0; i < n; i++) {
                var inputs = new LinkedHashMap<String, Long>();
                for (int r = 0; r < m; r++) if (r != demand) inputs.put("cap" + r, rows[r][i]);
                inputs.put("once" + i, 1L); stock.put("once" + i, 1L);
                recipes.add(HistoricalFixtures.r("r" + i, inputs, Map.of("goal", -rows[demand][i])));
            }
            var replay = new HashMap<String, BigInteger>();
            stock.forEach((key, value) -> replay.put(key, BigInteger.valueOf(value)));
            for (int i = 0; i < n; i++) {
                int count = scanner.nextInt(); check(count == 0 || count == 1, "Non-Boolean oracle");
                if (count == 0) continue;
                for (var entry : recipes.get(i).inputs().entrySet()) {
                    BigInteger after = replay.getOrDefault(entry.getKey(), BigInteger.ZERO).subtract(BigInteger.valueOf(entry.getValue()));
                    check(after.signum() >= 0, "Original witness cannot execute input prefix");
                    replay.put(entry.getKey(), after);
                }
                recipes.get(i).outputs().forEach((key, value) -> replay.merge(key, BigInteger.valueOf(value), BigInteger::add));
            }
            check(!scanner.hasNext() && replay.get("goal").compareTo(BigInteger.valueOf(-rhs[demand])) >= 0,
                    "Original witness does not deliver requested target");
            return new Fixture(recipes, stock, -rhs[demand]);
        }
    }

    private static void check(boolean value, String message) {
        checks++; if (!value) throw new AssertionError(message);
    }
}
