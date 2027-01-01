// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** A cheap competitor must not turn each mask scan into a separate worker submission. */
public final class DisjointSupplyCadenceTest {
    public static void main(String[] args) throws Exception {
        int direct = visitsForSameWork(false);
        int delegated = visitsForSameWork(true);
        if (direct != delegated)
            throw new AssertionError("Equal work took " + direct + " direct visits vs " + delegated + " delegated");
        run(1, 1);
        run(2, 0);
        run(2, 128);
        run(2, 1);
    }

    // Delegate after closing the issuing turn. The empty handoff must not
    // train the scheduler to issue progressively shorter worker visits.
    private static int visitsForSameWork(boolean delegate) {
        var budget = new PlanningBudget(0, 1_000_000, () -> false);
        var queue = new AnytimeQueue(budget);
        var group = queue.add("group", 128L * PlanningBudget.WORK_SCALE, 0);
        queue.add("peer", PlanningBudget.WORK_SCALE, 0);
        int work = 0, peers = 0, visits = 0;
        while (work < 1024) {
            var ticket = queue.select();
            if (ticket != group) {
                try (var turn = ticket.begin()) {
                    budget.charge(1);
                    peers++;
                }
                continue;
            }
            AnytimeQueue.Turn visit;
            if (delegate) {
                AnytimeQueue.Route route;
                try (var turn = ticket.begin()) {
                    route = turn.route();
                }
                visit = route.enter(Long.MAX_VALUE);
            } else visit = ticket.begin();
            try (visit) {
                visits++;
                do {
                    budget.charge(1);
                    work++;
                } while (work < 1024 && budget.continueTurn());
            }
        }
        if (peers == 0 || budget.searchWork() != work + peers)
            throw new AssertionError("Starved peer or mischarged handoff");
        return visits;
    }

    private static void run(int workers, int peerCost) throws Exception {
        // Every row removes two vertices of the same odd clique. Matching
        // them all is impossible, independently of branch or recipe order.
        int size = 9;
        var stock = new LinkedHashMap<String, Long>();
        var rows = new ArrayList<GraphRecipe<String>>();
        for (String side : List.of("left", "right")) {
            for (int i = 0; i < size; i++) {
                stock.put(side + i, 1L);
                for (int j = i + 1; j < size; j++) {
                    String id = "r" + rows.size();
                    rows.add(new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(side + i, 1),
                            new GraphRecipe.Slot<>(side + j, 1)), Map.of("out", 1L)));
                }
            }
        }
        var budget = new PlanningBudget(0, 1_000_000, 1L << 20, () -> false, System::nanoTime);
        var graph = new GraphCompiler<>(rows);
        var supply = DisjointSupply.begin(graph.producers("out"), "out", size, stock, budget);
        supply.checkScope(graph);
        var queue = new AnytimeQueue(budget);
        var cover = queue.add("cover");
        if (peerCost > 0) queue.add("peer");
        var order = new PlanningScheduler.Work<Boolean>() {
            long peerWork, waves;

            public boolean advance(PlanningScheduler.Slice slice) {
                while (slice.nextUncharged()) {
                    if (!supply.drain()) return false;
                    var ticket = queue.select();
                    try (var turn = ticket.begin()) {
                        if (ticket != cover) {
                            budget.charge(peerCost);
                            peerWork += peerCost;
                        } else if (supply.step(slice)) return true;
                        else if (supply.waitingFor() != null) {
                            waves++;
                            return false;
                        }
                    }
                }
                return false;
            }

            public CompletableFuture<?> waitingFor() { return supply.waitingFor(); }
            public Boolean result() { return supply.exhaustedStock() && supply.selection().isEmpty(); }
            public void close() { supply.close(); }
        };
        try (var scheduler = new PlanningScheduler(workers, 1, 4096, Long.MAX_VALUE)) {
            if (!scheduler.submit(order, budget).get(10, TimeUnit.SECONDS))
                throw new AssertionError("Lost full-stock exhaustion");
            long coverWork = budget.searchWork() - order.peerWork;
            if (coverWork <= 0 || budget.reservedBytes() != 0 || peerCost > 0 && order.peerWork == 0)
                throw new AssertionError("Starved peer, missing service or leaked cover");
            if (workers > 1 && peerCost != 1 && order.waves == 0)
                throw new AssertionError("No parallel cover with room to run");
            // Amortize at least one unit of useful work per worker dispatch.
            // The number of waves or branch visits need not be deterministic.
            if (order.waves * workers > coverWork)
                throw new AssertionError(order.waves + " waves of " + workers + " for " + coverWork + " work");
        }
    }
}
