// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;

/** Shared schedule leases must outlive unrelated pressure and transfer across workers. */
public final class CountContinuationPressureTest {
    private static final int N = 80;
    private static final Map<Integer, Long> STOCK = Map.of(0, 11L);

    private static BigInteger[] counts(int n) {
        var v = new BigInteger[N];
        Arrays.fill(v, BigInteger.valueOf(n));
        return v;
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static void test(boolean global, ExecutorService worker) throws Exception {
        long cap = 32L << 20;
        var memory = new PlanningMemory(global ? cap : 2 * cap);
        var b = new PlanningBudget(0, 1_000_000, 1_000_000, 8192, cap, () -> false, System::nanoTime).memory(memory);
        var rival = new PlanningBudget(0, 100, cap, () -> false, System::nanoTime).memory(memory);
        var filler = global ? rival : b;
        var rules = new LinkedHashMap<String, GraphRecipe<Integer>>();
        List<PlanStep> steps = new ArrayList<>();
        for (int i = 1; i <= N; i++) {
            String id = "r" + i;
            rules.put(id, new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(i - 1, 1)), Map.of(i, 1L)));
            steps.add(new PlanStep.Batch(id, 1));
        }
        var word = new PlanStep.Sequence(steps);
        PlanVerifier.verify(new GraphPlan<>(N, 1, false, word, rules, Map.of(0, 1L),
                Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0));
        try (var model = RecipeCountModel.create(new GraphCompiler<>(List.copyOf(rules.values())),
                N, 1, STOCK, Map.of(), Set.of(), Set.of(), true, b);
             var pool = new CountScheduleContinuations<>(model, b)) {
            // A parked task keeps its own workspace. A fixed queue length may
            // not retire paid search when the whole frontier fits.
            var parked = new ArrayList<CountSchedule<Integer>>();
            for (int i = 1; i <= 11; i++) {
                var cursor = pool.acquire(counts(i));
                check(!cursor.step() && pool.retain(cursor), "Could not retain a live cursor");
                parked.add(cursor);
            }
            Collections.shuffle(parked, new Random(17));
            for (var cursor : parked) {
                int runs = 1;
                while (runs <= parked.size() && !cursor.sameCounts(counts(runs))) runs++;
                check(runs <= parked.size(), "Lost count identity");
                var key = counts(runs);
                try (var item = worker.submit(() -> pool.acquire(key)).get(10, TimeUnit.SECONDS)) {
                    check(item == cursor, "Live cursor replaced with a cold restart under no pressure");
                }
            }
            check(!pool.hasPending(), "Lease not transferred");
            // Keep the same live search workspace in both runs. Only the
            // owner filling the remaining space differs.
            long search = 8L << 20;
            b.reserve(search);
            long warm = b.availableBytes() - (6L << 20);
            filler.reserve(warm);
            try {
                var active = pool.acquire(counts(1));
                check(b.availableBytes() < b.reservedBytes(), "fixture did not cross the old thresholds");
                check(!active.step() && pool.retain(active), "half-full account discarded a live schedule");
                try (var execution = CountExecution.deferred(model, b);
                     var branch = new IntegerCountBranch<>(model, execution, N, 1, STOCK, Map.of(), Set.of(),
                             false, true, b, 0, List.of()).shareSchedules(pool)) {
                    branch.run(List.of(), List.of(), List.of(), null, () -> false);
                }
                try (var leased = worker.submit(() -> pool.acquire(counts(1))).get(10, TimeUnit.SECONDS)) {
                    check(leased == active && !pool.hasPending(), "branch restart rebuilt the paid search");
                    var older = pool.acquire(counts(2));
                    var newer = pool.acquire(counts(3));
                    check(pool.retain(older) && pool.retain(newer), "cannot park sibling schedules");
                    pool.remember(counts(1), word);
                    for (int i = 0; i < 2; i++)
                        pool.programs.put(steps.get(i), new SummaryComputation.Fold<>(
                                SequenceSummary.recipe(rules.get("r" + (i + 1))), BigInteger.ONE));
                    check(pool.witness(counts(1)) == word && pool.programs.get(steps.get(0)) != null &&
                            pool.programs.get(steps.get(1)) != null, "cache refused despite available space");

                    long fill = b.availableBytes() - 31;
                    filler.reserve(fill);
                    try (var scope = b.retained(pool)) {
                        b.reserve(31);
                        b.release(31);
                        check(!b.tryReserveSpare(32) && !worker.submit(() -> b.tryReserve(32)).get(10, TimeUnit.SECONDS)
                                && b.availableBytes() == 31, "a probe or unrelated worker evicted an entry");
                        check(b.tryReserve(32), "summary was unavailable for a real reservation");
                        b.release(32);
                        check(pool.programs.get(steps.get(0)) == null && pool.programs.get(steps.get(1)) != null,
                                "one byte discarded the whole cache");
                        long request = b.availableBytes() + 1;
                        b.reserve(request);
                        b.release(request);
                        request = b.availableBytes() + 1;
                        check(!b.tryReserve(request) && pool.witness(counts(1)) == word,
                                "speculation discarded a completed program");
                        b.reserve(request);
                        b.release(request);
                        check(pool.witness(counts(1)) == null && older.resumableIn(model, b),
                                "discarded a search before the optional witness");
                        request = b.availableBytes() + 1;
                        b.reserve(request);
                        b.release(request);
                        check(!older.resumableIn(model, b) && newer.resumableIn(model, b) &&
                                leased.resumableIn(model, b), "evicted a lease or too many searches");
                    } finally { filler.release(fill); }
                    try (var pending = pool.takePending()) {
                        check(pending == newer && !pool.hasPending(), "lost the last queued schedule");
                    }
                    worker.submit(() -> { while (!leased.step()) b.check(); }).get(10, TimeUnit.SECONDS);
                    check(leased.result() == CountSchedule.Result.WITNESS, "leased schedule failed to resume");
                    PlanVerifier.verify(new GraphPlan<>(N, 1, false, leased.witness(), rules, Map.of(0, 1L),
                            Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0));
                }
            } finally {
                filler.release(warm);
                b.release(search);
            }
        } finally {
            check(b.reservedBytes() == 0 && rival.reservedBytes() == 0 && memory.used() == 0, "leaked reservations");
            b.closeMemory();
            rival.closeMemory();
        }
    }

    public static void main(String[] args) throws Exception {
        var worker = Executors.newSingleThreadExecutor();
        try {
            test(false, worker);
            test(true, worker);
        } finally { worker.shutdownNow(); }
    }
}
