// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;

public final class CountCooperationTest {
    record Outcome(long spent, long ticks, Map<String, BigInteger> delivered, boolean limited) {}

    public static void main(String[] args) throws Exception {
        compare(fixture(), 1_000_000, true);
        for (int width : new int[]{16, 21}) compare(shared(width), 2_000_000, true);
        compare(packing(), 4_000_000, false);
        System.out.println("Count cooperation passed");
    }

    private static void compare(HistoricalFixtures.Fixture fixture, long cap, boolean requireDelivery) throws Exception {
        var same = run(fixture, cap, false, false, false);
        var migrated = run(fixture, cap, true, false, false);
        var observed = run(fixture, cap, true, true, false);
        check(same.equals(migrated), fixture.name() + " changed across worker migration " + same + " / " + migrated);
        check(observed.equals(migrated), fixture.name() + " changed with metrics " + observed + " / " + migrated);
        if (requireDelivery) check(!same.delivered.isEmpty(), "Lost funded allocation " + fixture.name() + " " + same);
        else check(!same.delivered.isEmpty() || same.limited, "Search abandoned a funded packing without a limit");
        run(fixture, cap, true, true, true);
    }

    private static Outcome run(HistoricalFixtures.Fixture f, long cap, boolean migrate,
                               boolean observe, boolean cancel) throws Exception {
        var b = new PlanningBudget(0, cap, 256L << 20, () -> false, System::nanoTime);
        if (observe) b.enableMetrics();
        var worker = Executors.newSingleThreadExecutor();
        try (var search = new IntegerCountSearch<>(new GraphCompiler<>(f.recipes()), f.target(), f.amount(), f.stock(),
                Map.of(), Set.of(), Set.of(), false, true, b, System.nanoTime())) {
            boolean limited = false;
            try {
                int visits = 0;
                do {
                    if (cancel && visits == 1) b.cancel();
                    boolean done;
                    if (migrate && (visits & 1) != 0) {
                        try { done = worker.submit(() -> search.step()).get(20, TimeUnit.SECONDS); }
                        catch (ExecutionException e) { throw (RuntimeException) e.getCause(); }
                    } else done = search.step();
                    visits++;
                    check(!search.confirmedInfeasible(), "Rejected a funded model");
                    if (search.confirmedPlan() != null) HistoricalFixtures.delivery(f, search.confirmedPlan(), false, true);
                    if (done) break;
                } while (true);
                check(!cancel, "Cancellation ignored or not exercised");
            } catch (CancellationException stop) {
                check(cancel && !search.infeasible(), "Cancellation changed proof status");
                return null;
            } catch (PlanningBudget.Exhausted end) {
                check(!cancel && end.limit() == PlanningBudget.Limit.SEARCH_LIMIT, "Unexpected " + end.limit());
                limited = true;
            }
            check((limited ? b.remainingWork() == 0 : b.searchWork() <= cap) && b.nodes() > 0 && !search.infeasible(), "Wrong cost or infeasibility " + f.name() + " " + b.nodes() + " " + b.searchWork() + " " + limited + " " + search.infeasible());
            var plan = search.result();
            if (plan != null) HistoricalFixtures.delivery(f, plan, false, true);
            if (observe) {
                long observedTicks = b.searchTicks(), reserved = b.reservedBytes();
                var charges = b.metrics().strategies().values();
                check(charges.stream().anyMatch(v -> v.chargedWork() > 0), "Lost strategy effort");
                check(b.searchTicks() == observedTicks && b.reservedBytes() == reserved,
                        "Inspecting strategy metrics consumed solver resources");
            }
            return new Outcome(b.nodes(), b.searchTicks(), plan == null ? Map.of() : plan.patternTimesExact(), limited);
        } finally {
            worker.shutdownNow();
            check(worker.awaitTermination(10, TimeUnit.SECONDS), "Worker retained after search");
            check(b.reservedBytes() == 0, "Suspended frontier leaked " + b.reservedBytes());
        }
    }

    // Each input has two paths. Sending 'left' units down the first path and
    // the rest down the other pays every token and both weighted totals.
    private static HistoricalFixtures.Fixture fixture() {
        var random = new Random(0);
        var recipes = new ArrayList<GraphRecipe<String>>();
        var stock = new LinkedHashMap<String, Long>();
        var required = new LinkedHashMap<String, Long>();
        for (int i = 0; i < 3; i++) {
            String raw = "raw" + i, token = "token" + i;
            long capacity = random.nextInt(300, 1000);
            long weight = random.nextInt(10_000, 100_000);
            long left = random.nextInt(1, (int) capacity);
            stock.put(raw, capacity);
            required.put(token, capacity);
            for (String side : List.of("left", "right")) {
                String a = side + i + "-0", b = side + i + "-1";
                recipes.add(HistoricalFixtures.r(a, Map.of(raw, 1L), Map.of(a, 1L)));
                recipes.add(HistoricalFixtures.r(b, Map.of(a, 1L), Map.of(b, 1L)));
                var outputs = new LinkedHashMap<String, Long>();
                outputs.put(token, 1L);
                outputs.put(side, weight);
                recipes.add(HistoricalFixtures.r(side + i, Map.of(b, 1L), outputs));
                required.merge(side, weight * (side.equals("left") ? left : capacity - left), Long::sum);
            }
        }
        recipes.add(HistoricalFixtures.r("assemble", required, Map.of("goal", 1L)));
        return new HistoricalFixtures.Fixture("side allocation", recipes, stock, "goal", 1, true);
    }

    private static HistoricalFixtures.Fixture packing() {
        var random = new Random(4917);
        var weights = new long[11][100];
        var stock = new LinkedHashMap<String, Long>();
        for (int r = 0; r < 10; r++) {
            long total = 0;
            for (int i = 0; i < 100; i++) {
                weights[r][i] = 1 + random.nextInt(100);
                weights[10][i] += weights[r][i];
                if (i % 2 == 0) total += weights[r][i];
            }
            stock.put("cap" + r, total);
        }
        long amount = 0;
        var recipes = new ArrayList<GraphRecipe<String>>();
        for (int i = 0; i < 100; i++) {
            var inputs = new LinkedHashMap<String, Long>();
            for (int r = 0; r < 10; r++) inputs.put("cap" + r, weights[r][i]);
            inputs.put("once" + i, 1L);
            stock.put("once" + i, 1L);
            recipes.add(HistoricalFixtures.r("r" + i, inputs, Map.of("goal", weights[10][i])));
            if (i % 2 == 0) amount += weights[10][i];
        }
        // Executing the even recipes funds every primitive input and delivers
        return new HistoricalFixtures.Fixture("ten capacities", recipes, stock, "goal", amount, true);
    }

    private static HistoricalFixtures.Fixture shared(int n) {
        // Two shared supplies. Firing every other one-shot recipe is a witness.
        // The target is the sum of the inputs, so both row capacities must be saturated.
        var stock = new LinkedHashMap<String, Long>();
        var recipes = new ArrayList<GraphRecipe<String>>();
        for (int i = 0; i < n; i++) {
            long a = 1 + i, b = 2 + (i * i + i) % n;
            stock.put("p" + i, 1L);
            recipes.add(HistoricalFixtures.r("r" + i, Map.of("a", a, "b", b, "p" + i, 1L), Map.of("goal", a + b)));
            if (i % 2 == 0) {
                stock.merge("a", a, Long::sum);
                stock.merge("b", b, Long::sum);
            }
        }
        return new HistoricalFixtures.Fixture("shared " + n, recipes, stock, "goal", stock.get("a") + stock.get("b"), true);
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
