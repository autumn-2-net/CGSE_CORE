// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;

import static java.math.BigInteger.*;
import static org.cgse.core.CapturedRecipe.*;

public final class CapturedWindowClockTest {
    private static final int SLOTS = 129, LIMIT = 131_072, PEER = 45_000;

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static PlanningBudget budget(long work) {
        return new PlanningBudget(0, work, 2_000_000, 8192, 16L << 20, () -> false, System::nanoTime)
                .unitCompatibility((a, b) -> true);
    }

    private static Input<Integer> slot(int size, int... keys) {
        var choices = new ArrayList<Candidate<Integer>>();
        for (int key : keys) choices.add(new Candidate<>(new Amount<>(key, size), null, false));
        return new Input<>(1, choices, InputMode.INDIVISIBLE);
    }

    // Force an unrelated visit during this call without a timing race.
    private static void peer(Runnable action) {
        var visit = new FutureTask<Void>(action, null);
        var thread = new Thread(visit);
        thread.start();
        try {
            thread.join();
            visit.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        } catch (ExecutionException e) {
            throw new AssertionError(e.getCause());
        }
    }

    // Empty key zero connects every slot. Each private key must pay once.
    // A resumed projection and its peer share only the request clock.
    private static long window(boolean migrate, long limit, int debit, boolean cancel, boolean expect) {
        var b = budget(limit);
        var stock = new LinkedHashMap<Integer, Long>() {
            long at;
            @Override public Long getOrDefault(Object key, Long fallback) {
                if (at == 0 && b.searchWork() >= SLOTS) {
                    at = b.searchWork();
                    peer(() -> { if (cancel) b.cancel(); else b.charge(debit); });
                }
                return super.getOrDefault(key, fallback);
            }
        };
        var inputs = new ArrayList<Input<Integer>>();
        for (int i = 1; i <= SLOTS; i++) {
            stock.put(i, 1L);
            inputs.add(slot(1, 0, i));
        }
        var outputs = List.of(new Amount<>(-1, 1));
        var order = new CapturedRecipe<>(inputs, outputs, true, false);
        var blocked = new CapturedRecipe<>(List.of(slot(1, -2)), outputs, true, false);
        var entries = List.of(new CapturedCatalog.Entry<>("order", "order", order),
                new CapturedCatalog.Entry<>("blocked", "blocked", blocked));
        try (var flow = new CapturedFlowAllocation<>(entries, Map.of(-1, List.of(0, 1)), -1, 1,
                stock, Set.of(), Map.of(), false, b).symbolic(GraphMode.FULL, false)) {
            if (migrate) {
                check(!flow.step(), "one step completed the migration fixture");
                peer(() -> { while (!flow.step()) {} });
            } else while (!flow.step()) {}
            check(!cancel && stock.at > 0 && b.searchWork() <= limit, "request accounting");
            check(expect && flow.results().size() == 1, "missing funded allocation");
            var result = flow.results().get(0);
            check(result.entry() == 0 && result.firings().equals(ONE), "wrong firing");
            var left = new HashMap<>(stock);
            try (var domain = order.domain(b)) {
                for (var item : domain.resolve(result.ordinal()).slots())
                    check(item.amount() == 1 && left.remove(item.key()) != null, "invalid stock debit");
            }
            check(left.isEmpty(), "unpaid input");
        } catch (PlanningBudget.Exhausted e) {
            check(!expect && !cancel && stock.at > 0 && e.limit() == PlanningBudget.Limit.SEARCH_LIMIT
                    && b.searchWork() > limit, "unexpected exhaustion");
        } catch (CancellationException e) {
            check(cancel && stock.at > 0, "unexpected cancellation");
        } finally {
            check(b.reservedBytes() == 0, "slot workspace leak");
        }
        return b.searchWork() - debit;
    }

    private static void terminal() {
        var b = budget(LIMIT);
        var recipe = new CapturedRecipe<>(List.of(slot(1, 1, 2), slot(2, 1, 2)), List.of(new Amount<>(3, 1)), false, false);
        var stock = Map.of(1, 1L, 2, 2L);
        try (var domain = recipe.domain(b);
             var trial = new CapturedTerminalMatching<>(stock, Map.of(), Map.of(3, List.of(0)),
                     Set.of(), 3, 1, false, GraphMode.FULL, b)) {
            trial.addSource(0, recipe, domain);
            check(!trial.step(), "terminal fixture");
            b.compilationCharge(LIMIT / 8);
            peer(() -> { while (!trial.step()) {} });
            check(trial.declined() == null && trial.missing().isEmpty() && trial.results().size() == 1, "terminal matching");
            var v = trial.results().get(0);
            var row = domain.resolve(v.ordinal());
            check(v.firings().equals(ONE) && new GraphRecipe<>("r", "r", row.slots(), row.outputs()).inputs().equals(stock),
                    "terminal payment");
        }
        check(b.reservedBytes() == 0, "terminal workspace leak");
    }

    // Original units from CapturedTerminalPricingTest.stockFirst. A legal
    // allocation uses (2,0,2), (2,0,2), (0,3,1), (2,0,1) in row order.
    private static void mixed() {
        var b = budget(LIMIT);
        int[][] keys = {{1, 2, 0}, {3, 0, 1}, {0, 3, 1}, {1, 3, 0}};
        int[][] prices = {{40, 80, 64}, {1, 48, 18}, {80, 10, 50}, {15, 12, 24}};
        var stock = new HashMap<>(Map.of(0, valueOf(160), 1, valueOf(198), 2, valueOf(80), 3, valueOf(34)));
        var left = new HashMap<>(stock);
        var rows = new ArrayList<Map<Integer, BigInteger>>();
        try (var m = new CapturedStackMatching<>(stock, b)) {
            for (int i = 0; i < keys.length; i++) {
                var costs = new LinkedHashMap<Integer, BigInteger>();
                for (int j = 0; j < 3; j++) costs.put(keys[i][j], valueOf(prices[i][j]));
                rows.add(new HashMap<>());
                check(m.add(costs.keySet(), ONE, valueOf(i == 3 ? 3 : 4), rows.get(i), costs), "mixed capture");
            }
            b.charge(8_000);
            while (!m.step()) {}
            check(m.declined() == null, "mixed search");
            for (int i = 0; i < keys.length; i++) {
                int need = i == 3 ? 3 : 4;
                for (int j = 0; j < 3; j++) {
                    int key = keys[i][j];
                    var paid = rows.get(i).getOrDefault(key, ZERO);
                    check(paid.signum() >= 0, "negative payment");
                    need -= paid.intValueExact();
                    left.merge(key, paid.multiply(valueOf(-prices[i][j])), BigInteger::add);
                }
                check(need == 0, "partial row");
            }
            check(left.equals(stock) && Collections.min(left.values()).signum() >= 0, "unnecessary refill");
        }
        check(b.reservedBytes() == 0, "mixed workspace leak");
    }

    public static void main(String[] args) {
        long own = window(false, LIMIT, 0, false, true);
        check(window(true, LIMIT, PEER, false, true) == own, "migration changed own work");
        window(false, LIMIT, 0, true, false);
        check(window(false, LIMIT, PEER, false, true) == own, "peer charged to local search");
        window(false, own + PEER - 1, PEER, false, false);
        window(false, own + PEER, PEER, false, true);
        terminal();
        mixed();
    }
}
