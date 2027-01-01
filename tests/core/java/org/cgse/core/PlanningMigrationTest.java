// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;

/** Scheduling a child under a single dispatch, and accounting after actual worker handoffs. */
public final class PlanningMigrationTest {
    private static PlanningBudget budget() {
        return new PlanningBudget(0, 100_000, 100_000, 8192, 32L << 20, () -> false, System::nanoTime);
    }

    private static void singleDispatch(int workers) throws Exception {
        var input = new CapturedRecipe.Input<>(1, List.of(new CapturedRecipe.Candidate<>(
                new CapturedRecipe.Amount<>("iron", 2), null, false)));
        var recipe = new CapturedRecipe<>(List.of(input), List.of(new CapturedRecipe.Amount<>("gear", 1)), true, false);
        var catalog = new CapturedCatalog<>(List.of(new CapturedCatalog.Entry<>("make", "mill", recipe)));
        var budget = budget();
        var work = catalog.begin("gear", 3, Map.of("iron", 6L), false, true, budget);
        try (var pool = new PlanningScheduler(workers, 1, 1, 1)) {
            // Bound the number of empty slices even if a nested owner forgets it already has a permit.
            var guard = new PlanningScheduler.Work<CapturedCatalog.Result<String>>() {
                int turns;
                @Override public boolean advance(PlanningScheduler.Slice slice) {
                    if (++turns > 5000) throw new AssertionError("nested planner starved, work " + budget.nodes());
                    return work.advance(slice);
                }
                @Override public CompletableFuture<?> waitingFor() { return work.waitingFor(); }
                @Override public CapturedCatalog.Result<String> result() { return work.result(); }
                @Override public void close() { work.close(); }
            };
            var result = pool.submit(guard, budget).get(30, TimeUnit.SECONDS);
            if (!result.plan().status().executable() || !result.plan().initialExact().equals(Map.of("iron", BigInteger.valueOf(6))))
                throw new AssertionError("incorrect stock at quantum one");
            if (budget.reservedBytes() != 0) throw new AssertionError("captured owner leaked");
        }
    }

    private static GraphRecipe<String> recipe(String name, long cost, long output) {
        return new GraphRecipe<>(name, name, List.of(new GraphRecipe.Slot<>("iron", cost)), Map.of("gear", output));
    }

    private static void allocation(boolean migrate) throws Exception {
        var rules = List.of(recipe("small", 2, 3), recipe("large", 3, 5));
        var b = budget();
        var worker = Executors.newSingleThreadExecutor();
        try {
            // This is real work of a different continuation in the SAME request.
            worker.submit(() -> { b.threadWork(); b.charge(20_000); }).get();
            try (var search = new SeriesBatchAllocation<>(new GraphCompiler<>(rules), "gear", 13L,
                    Map.of("iron", 8L), Map.of(), Set.of(), true, false, b, System.nanoTime())) {
                for (int turn = 0; ; ++turn) {
                    if (turn == 5000) throw new AssertionError("stalled series");
                    boolean done = migrate && (turn & 1) != 0 ?
                            worker.submit(search::step).get(30, TimeUnit.SECONDS) : search.step();
                    if (done) break;
                }
                var plan = search.result();
                // 5 + 5 + 3 is the only funded solution.
                if (plan == null || !plan.status().executable() || !plan.initialExact().equals(Map.of("iron", BigInteger.valueOf(8))))
                    throw new AssertionError("lost series, migrated=" + migrate);
            }
            if (b.reservedBytes() != 0) throw new AssertionError("series leaked");
        } finally {
            worker.shutdownNow();
        }
    }

    private static void fractions() throws Exception {
        var b = budget();
        var m = new PlanningBudget.Meter();
        var other = Executors.newSingleThreadExecutor();
        try {
            for (int i = 0; i < 4; i++) {
                Runnable part = () -> {
                    b.charge(2000);
                    b.compilationCharge(3000);
                    try (var turn = m.enter(b)) {
                        b.operation(PlanningBudget.Operation.SCAN, 0);
                        b.compilationScan();
                    b.refillVisit();
                    }
                };
                if ((i & 1) == 0) part.run();
                else other.submit(part).get(30, TimeUnit.SECONDS);
            }
            if (m.search() != 1 || m.compilation() != 1 || m.work() != 2 ||
                    b.searchWork() != 8001 || b.compilationWork() != 12001)
                throw new AssertionError("a slice rounded fractional work or charged unrelated service");
            try (var turn = m.enter(b)) {
                other.submit(() -> b.charge(100)).get(30, TimeUnit.SECONDS);
                b.charge(1);
                if (turn.search() != 2 || turn.work() != 3)
                    throw new AssertionError("concurrent sibling counted as local service");
            }
            var wide = new PlanningBudget(0, Long.MAX_VALUE, () -> false);
            var wideMeter = new PlanningBudget.Meter();
            long n = Long.MAX_VALUE / PlanningBudget.WORK_SCALE;
            try (var turn = wideMeter.enter(wide)) {
                wide.charge(n);
                wide.compilationCharge(n);
                if (wide.threadWork() != n + n || turn.work() != n + n ||
                        turn.search() != n || turn.compilation() != n)
                    throw new AssertionError("combined clock overflow");
            }
        } finally {
            other.shutdownNow();
        }
    }

    private static void lower(boolean hotFirst, boolean migrate) throws Exception {
        long q = Long.MAX_VALUE / 200;
        var rules = List.of(new GraphRecipe<>("a", "a", List.<GraphRecipe.Slot<String>>of(),
                        Map.of("A", 1L, "shared", 1L)),
                new GraphRecipe<>("b", "b", List.<GraphRecipe.Slot<String>>of(), Map.of("B", 1L, "shared", 1L)),
                new GraphRecipe<>("end", "end", List.of(new GraphRecipe.Slot<>("A", 1),
                        new GraphRecipe.Slot<>("B", 100), new GraphRecipe.Slot<>("shared", 101)), Map.of("T", 1L)));
        var worker = Executors.newSingleThreadExecutor();
        var b = new PlanningBudget(0, 2_000_000, 64L << 20, () -> false, System::nanoTime);
        try {
            worker.submit(() -> { b.threadWork(); b.charge(65536); }).get();
            try (var search = new CountDemandSearch<>(new GraphCompiler<>(rules), "T", q, Map.of(), Set.of(),
                    Map.of("A", 1L), Set.of(), false, true, b, System.nanoTime()).structuralOnly()) {
                for (int turn = 0; ; turn++) {
                    if (turn == 5000) throw new AssertionError("stalled lower");
                    boolean hot = hotFirst ^ (turn != 0 && migrate);
                    if (hot ? worker.submit(() -> search.step()).get(30, TimeUnit.SECONDS) : search.step()) break;
                }
                var plan = search.result();
                if (plan == null || !plan.status().executable() || !plan.patternTimesExact().equals(Map.of(
                        "a", BigInteger.valueOf(q + 1), "b", BigInteger.valueOf(q * 100), "end", BigInteger.valueOf(q))) ||
                        !b.diagnostics().contains("count_demand_lower") || b.diagnostics().contains("count_demand_projection"))
                    throw new AssertionError("lost exact lower after migration: " + b.diagnostics());
                PlanVerifier.verify(plan);
            }
            if (b.reservedBytes() != 0) throw new AssertionError("lower leaked");
        } finally {
            worker.shutdownNow();
        }
    }

    private static void terminal() throws Exception {
        // Demand-first rows of the same balanced purchase model. Each of the
        // four input routes costs eight units. The stock pins the split.
        var rows = new ArrayList<BalancedFlow.Material<String>>();
        int[][] terms = {{0, 0, 0, 0, 1}, {1, 1, 0, 0, -1}, {0, 0, 1, 1, -1},
                {-3, -6, 0, -1, 0}, {-3, -2, -1, -1, 0}, {-2, 0, -2, -3, 0}, {0, 0, -5, -3, 0}};
        long[] demand = {8, 0, 0, -49, -26, -27, -26};
        var rates = new CountTerminalPrices(terms.length, 5, null);
        for (int i = 0; i < terms.length; i++) {
            var m = new BalancedFlow.Material<>("TABwxyz".substring(i, i + 1));
            m.index = i;
            m.raw = i >= 3;
            for (int j = 0; j < terms[i].length; j++)
                if (terms[i][j] != 0) m.term(j, BigInteger.valueOf(terms[i][j]));
            rows.add(m);
        }
        for (int i = rows.size() - 1; i >= 0; i--)
            if (!rates.price(rows.get(i), BigInteger.valueOf(demand[i]))) throw new AssertionError("row");
        if (!rates.balanced()) throw new AssertionError("lossy fixture");
        var b = budget();
        var worker = Executors.newSingleThreadExecutor();
        try {
            worker.submit(() -> { b.threadWork(); b.charge(20000); }).get();
            var lots = new CountTerminalLots<>(rows, BigInteger.valueOf(8), 5, rates, rates, b);
            for (int i = 0; i < rows.size(); i++) if (lots.step()) throw new AssertionError("unexpected initial prune");
            boolean done = worker.submit(() -> {
                for (int turn = 0; turn < 5000; turn++) if (lots.step()) return true;
                return false;
            }).get(30, TimeUnit.SECONDS);
            if (!done || lots.skipped() || !Arrays.equals(lots.counts(), new BigInteger[]{
                    BigInteger.TWO, BigInteger.valueOf(6), BigInteger.ONE, BigInteger.valueOf(7), BigInteger.valueOf(8)}))
                throw new AssertionError("priced split interrupted by worker handoff " + Arrays.toString(lots.counts()));
        } finally {
            worker.shutdownNow();
        }
    }

    public static void main(String[] args) throws Exception {
        terminal();
        fractions();
        if (args.length == 0 || args[0].equals("lower")) {
            lower(false, false);
            lower(false, true);
            lower(true, true);
        }
        if (args.length == 0 || args[0].equals("series")) {
            allocation(false);
            allocation(true);
        }
        if (args.length == 0 || args[0].equals("captured")) {
            singleDispatch(1);
            singleDispatch(3);
        }
    }
}
