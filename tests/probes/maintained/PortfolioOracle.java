// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/** The weighted partition in PortfolioOracle-0962d12682d6 through the live scheduler. */
public final class PortfolioOracle {
    private static final long WORK = 20_000_000;

    private static GraphRecipe<String> recipe(String id, Map<String, Long> in, Map<String, Long> out) {
        var slots = in.entrySet().stream().map(e -> new GraphRecipe.Slot<>(e.getKey(), e.getValue())).toList();
        return new GraphRecipe<>(id, id, slots, out);
    }

    private static final class Work implements PlanningScheduler.Work<GraphPlan<String>> {
        final PlanningBudget budget = new PlanningBudget(0, WORK, 256L << 20, () -> false, System::nanoTime);
        final IntegerCountSearch<String> search;
        final AtomicInteger closes = new AtomicInteger();
        final CountDownLatch peers;
        final Map<String, Long> stock;
        final int needB;
        boolean first = true;

        Work(List<GraphRecipe<String>> rows, Map<String, Long> stock, int needB, CountDownLatch peers) {
            this.stock = stock;
            this.needB = needB;
            this.peers = peers;
            budget.enableMetrics();
            search = new IntegerCountSearch<>(new GraphCompiler<>(rows), "Q", 1, stock,
                    Map.of(), Set.of(), Set.of(), false, true, budget, System.nanoTime());
        }

        public boolean advance(PlanningScheduler.Slice slice) {
            // Either instance can finish before a split. Run the satisfiable
            // and infeasible requests together with independent frontiers.
            if (first) {
                first = false;
                peers.countDown();
                try {
                    if (!peers.await(10, TimeUnit.SECONDS)) throw new AssertionError("Peer starved");
                } catch (InterruptedException stop) {
                    throw new AssertionError(stop);
                }
            }
            while (slice.nextUncharged()) {
                if (search.step(slice)) return true;
                if (search.waitingFor() != null) return false;
            }
            return false;
        }

        public CompletableFuture<?> waitingFor() { return search.waitingFor(); }
        public GraphPlan<String> result() { return search.result(); }
        public void close() { search.close(); closes.incrementAndGet(); }
    }

    // Each D_i must be produced. The only U_i can go to either a_i or b_i exactly once.
    private static boolean possible(int needA, int needB) {
        for (int subset = 0; subset < (1 << 12); subset++) {
            int a = 0, b = 0;
            for (int i = 0; i < 12; i++) {
                if ((subset & (1 << i)) != 0) a += i + 1;
                else b += i + 1;
            }
            if (a >= needA && b >= needB) return true;
        }
        return false;
    }

    private static Work instance(int needB, CountDownLatch peers) {
        var rows = new ArrayList<GraphRecipe<String>>();
        var stock = new LinkedHashMap<String, Long>();
        var goal = new LinkedHashMap<String, Long>();
        for (int i = 0; i < 12; i++) {
            stock.put("U" + i, 1L);
            goal.put("D" + i, 1L);
            var in = Map.of("U" + i, 1L);
            rows.add(recipe("a" + i, in, Map.of("D" + i, 1L, "A", (long) (i + 1))));
            rows.add(recipe("b" + i, in, Map.of("D" + i, 1L, "B", (long) (i + 1))));
        }
        goal.put("A", 39L);
        goal.put("B", (long) needB);
        rows.add(recipe("finish", goal, Map.of("Q", 1L)));

        return new Work(rows, stock, needB, peers);
    }

    private static void verify(Work work, GraphPlan<String> plan) {
        boolean paid = possible(39, work.needB);
        if (work.search.infeasible() == paid || (plan != null && plan.status().executable()) != paid)
            throw new AssertionError("Invalid partition result B=" + work.needB);
        if (paid) {
            AnytimeCaptureChecks.replay(plan, work.stock, "Q", 1);
            var counts = plan.patternTimesExact();
            for (int i = 0; i < 12; i++) {
                var a = counts.getOrDefault("a" + i, BigInteger.ZERO);
                var b = counts.getOrDefault("b" + i, BigInteger.ZERO);
                if (!a.add(b).equals(BigInteger.ONE)) throw new AssertionError("Repeated source " + i);
            }
        }
        if (work.closes.get() != 1 || work.budget.reservedBytes() != 0 || work.budget.searchWork() > WORK)
            throw new AssertionError("Portfolio lifecycle " + work.closes + " " + work.budget.reservedBytes());
    }

    public static void main(String[] args) throws Exception {
        for (int width : new int[]{1, 4, 8, 16}) {
            for (int repetition = 0; repetition < 5; repetition++) {
                var ready = new CountDownLatch(Math.min(width, 2));
                try (var scheduler = new PlanningScheduler(width, 8, 128, 1_000_000)) {
                    var funded = instance(39, ready);
                    var shortOne = instance(40, ready);
                    var a = scheduler.submit(funded, funded.budget);
                    var b = scheduler.submit(shortOne, shortOne.budget);
                    verify(funded, a.get(15, TimeUnit.SECONDS));
                    verify(shortOne, b.get(15, TimeUnit.SECONDS));
                    if (scheduler.peakActive() > width || scheduler.peakActive() < Math.min(width, 2))
                        throw new AssertionError("Worker count " + scheduler.peakActive());
                }
            }
        }
        System.out.println("PASS 20 funded partitions and 20 proven shortages at 1, 4, 8 and 16 workers");
    }
}
