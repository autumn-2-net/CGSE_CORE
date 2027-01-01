// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;

import static org.cgse.core.CapturedRecipe.*;
import static org.cgse.core.HistoricalCompilerFusionTest.*;

/** A request can have partly used a work unit when another frontier is resumed. */
public final class FractionalServiceTest {
    private final PlanningBudget budget = new PlanningBudget(0, 65_536, 65_536, 8192, 64L << 20,
            () -> false, System::nanoTime);
    private final PlanningBudget.Meter reference = new PlanningBudget.Meter();
    private final ExecutorService worker;
    private final boolean migrate;
    private final int offset;

    private FractionalServiceTest(ExecutorService worker, boolean migrate, int offset) {
        this.worker = worker;
        this.migrate = migrate;
        this.offset = offset;
    }

    private boolean step(BooleanSupplier task, boolean switchPoint) throws Exception {
        if (switchPoint) {
            for (int i = 0; i < offset; i++) budget.operation(PlanningBudget.Operation.SCAN, 0);
            if (migrate) return worker.submit(() -> step(task, false)).get(5, TimeUnit.SECONDS);
        }
        try (var visit = reference.enter(budget)) { return task.getAsBoolean(); }
    }

    private void check(long actual, long expected) {
        if (actual != reference.search() || actual != expected)
            throw new AssertionError("local " + actual + " measured " + reference.search() + " expected " + expected);
    }

    private void stock(boolean stopEarly) throws Exception {
        var choices = List.of(new Candidate<>(new Amount<>("ore", 1L), null, false));
        var inputs = Collections.nCopies(32, new Input<>(1, choices));
        var recipe = new CapturedRecipe<>(inputs, List.of(new Amount<>("T", 1L)), false, false);
        var entries = List.of(new CapturedCatalog.Entry<>("r", "r", recipe));
        try (var f = CapturedStockFrontier.begin(entries, 1, i -> i, Set.of("ore", "T"),
                Map.of(), "T", 1, Map.of("ore", 32L), Set.of(), Map.of(), true, budget)) {
            if (f == null || step(f::step, false)) throw new AssertionError("expected a suspension");
            check(f.work(), 8);
            // The last scan before emission costs a fraction of a work
            // unit. Give the interrupted request one whole unit past
            // its first 32 scans so even the zero-offset run must stop.
            if (stopEarly) budget.charge(budget.remainingWork() - 1);
            try {
                boolean done = step(f::step, true);
                while (!done) done = step(f::step, false);
            } catch (ExecutionException | PlanningBudget.Exhausted cut) {
                var cause = cut instanceof ExecutionException ? cut.getCause() : cut;
                if (!stopEarly || !(cause instanceof PlanningBudget.Exhausted stop) ||
                        stop.limit() != PlanningStatus.Stop.SEARCH_LIMIT) throw cut;
                if (!f.path().isEmpty()) throw new AssertionError("emitted past the deadline");
                check(f.work(), reference.search());
                if (f.work() <= 8 || f.work() > 10) throw new AssertionError("miscounted stock visit");
                return;
            }
            if (stopEarly) throw new AssertionError("expected request limit");
            check(f.work(), reference.search());
            if (f.path().size() != 1 || f.path().get(0).entry() != 0 ||
                    f.path().get(0).ordinal().signum() != 0 || f.path().get(0).firings().intValueExact() != 1) {
                throw new AssertionError("failed to emit the funded batch");
            }
        }
    }

    private GraphCompiler<String> compiler() {
        return new GraphCompiler<>(List.of(recipe("use_A", Map.of("A", 1L), Map.of("T", 1L)),
                recipe("use_B", Map.of("B", 1L), Map.of("T", 1L))));
    }

    private void allocate() throws Exception {
        var owner = new AllocationSearch<>(compiler(), "T", 1, Map.of("A", 1L), Set.of(), Map.of(),
                false, true, Set.of(), budget, 0);
        try {
            for (int i = 1; i <= 11; i++) {
                if (step(owner::step, i == 11)) throw new AssertionError("missing split visit");
                check(owner.searchWork(), reference.search());
            }
            check(owner.searchWork(), 14);
        } finally { owner.discard(); }
    }

    private void expand() throws Exception {
        var c = compiler();
        var stock = Map.of("A", 1L, "B", 1L);
        var fixture = HistoricalCompilerFusionTest.budget(10_000_000);
        var graph = compile(c, "T", Map.of("T", 0), Set.of(), stock.keySet(), fixture);
        var proposal = preview(graph, stock, fixture);
        try (var pool = new GraphSupportNeighborhood<>(c, "T", 2, stock, Set.of(), Map.of(), Set.of(), false, true,
                budget, System.nanoTime())) {
            SupportRelayTest.publish(pool, null, graph, proposal);
            if (!pool.beginTurn() || step(pool::step, false) || step(pool::step, true))
                throw new AssertionError("missing residual scan");
            check(pool.work(), 1);
        }
    }

    private void run(String mode) throws Exception {
        switch (mode) {
            case "allocate" -> allocate();
            case "support" -> expand();
            case "emit" -> stock(false);
            case "yield" -> stock(true);
            default -> throw new IllegalArgumentException(mode);
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("memory leak");
    }

    /** Dividing scheduler time more finely must not give a strategy a
     * fresh work allowance each time it is resumed. Observe only committed
     * chunks and total debits, independent of the number of dispatches. */
    private static List<Integer> preemptions(int workers, long nanos, boolean pause) throws Exception {
        var ledger = new PlanningBudget(0, 10_000, 1L << 20, () -> false, System::nanoTime);
        var work = new PlanningScheduler.Work<List<Integer>>() {
            final List<Integer> chunks = new ArrayList<>();

            public boolean advance(PlanningScheduler.Slice slice) {
                while (slice.nextUncharged()) {
                    int paid = 0;
                    do {
                        ledger.charge(1);
                        paid++;
                    } while (paid < 5 && !ledger.yieldRequested());
                    chunks.add(paid);
                    if (chunks.size() == 100) return true;
                    if (pause) return false;
                }
                return false;
            }

            public List<Integer> result() { return List.copyOf(chunks); }
        };
        try (var scheduler = new PlanningScheduler(workers, 2, 13, nanos)) {
            var result = scheduler.submit(work, ledger).get(10, TimeUnit.SECONDS);
            if (ledger.searchWork() != result.stream().mapToInt(Integer::intValue).sum())
                throw new AssertionError("service charged on resume");
            return result;
        }
    }

    public static void main(String[] args) throws Exception {
        var uninterrupted = preemptions(1, TimeUnit.SECONDS.toNanos(10), false);
        if (!uninterrupted.contains(3)) throw new AssertionError("work boundary ignored");
        for (int width : new int[]{1, 3}) {
            if (!uninterrupted.equals(preemptions(width, 1, false))
                    || !uninterrupted.equals(preemptions(width, TimeUnit.SECONDS.toNanos(10), true)))
                throw new AssertionError("preemption changed the search");
        }
        var worker = Executors.newSingleThreadExecutor();
        try {
            for (String mode : args.length == 0 ? new String[]{"allocate", "support", "emit", "yield"} : args) {
                for (int n = 0; n < 4; n++) for (boolean migrate : new boolean[]{false, true}) {
                    try {
                        new FractionalServiceTest(worker, migrate, n).run(mode);
                    } catch (AssertionError failure) {
                        throw new AssertionError(mode + " SCAN=" + n + " migrate=" + migrate, failure);
                    }
                }
            }
        } finally { worker.shutdownNow(); }
    }
}
