// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.CancellationException;

/** A finite feed bound need not bound the target. The conservation analysis still
 * owns its original proof if the sparse count workspace is refused. */
public final class SparseConservationHandoffTest {
    static List<GraphRecipe<String>> exchanges(int n, boolean feed) {
        var result = new ArrayList<GraphRecipe<String>>();
        for (int from = 0; from < n; from++) for (int jump = 1; jump <= 2; jump++) {
            var in = new ArrayList<GraphRecipe.Slot<String>>();
            in.add(new GraphRecipe.Slot<>("K" + from, 1));
            if (feed) in.add(new GraphRecipe.Slot<>("F", 1));
            String id = from + "+" + jump;
            result.add(new GraphRecipe<>(id, id, in, Map.of("K" + ((from + jump) % n), 1L)));
        }
        result.add(new GraphRecipe<>("out", "out", List.of(new GraphRecipe.Slot<>("K" + (n-1), 1)),
                Map.of("T", 1L)));
        return result;
    }

    private static void run(int n, int quantity, int kib, boolean feed, int cancelAfter) {
        var recipes = exchanges(n, feed);
        var stock = Map.of("K0", 1L, "F", (long)n);
        var b = new PlanningBudget(0, 1_000_000, (long)kib << 10, () -> false, System::nanoTime);
        var q = new QuantityAnalysis<>(new GraphCompiler<>(recipes), "T", quantity, stock, Set.of(),
                Map.of(), Set.of(), b, true);
        int steps = 0;
        try {
            while (!q.step()) {
                if (++steps == cancelAfter) b.cancel();
            }
            // The word 0+1, 1+1, ..., out suffices for one. Every exchange
            // preserves K0+...+K(n-1)+T exactly. A second T is impossible.
            if (q.blocked() != (quantity > 1)) throw new AssertionError("wrong bound " + n + "/" + quantity + "/" + kib);
            if (b.explicitlyCancelled()) throw new AssertionError("ignored cancellation");
        } catch (CancellationException ex) {
            if (!b.explicitlyCancelled()) throw ex;
        } finally {
            q.discard();
            if (b.reservedBytes() != 0) throw new AssertionError("retained workspace");
        }
    }

    // Lend the exact same sparse pass to another worker, then take back
    // the suspended cursors on the serial path under the original budget.
    private static void borrow(int quantity, boolean cancel) throws Exception {
        var b = new PlanningBudget(0, 1_000_000, () -> false);
        var q = new QuantityAnalysis<>(new GraphCompiler<>(exchanges(16, false)), "T", quantity,
                Map.of("K0", 1L), Set.of(), Map.of(), Set.of(), b, true);
        var queue = new AnytimeQueue(b);
        queue.add("proof");
        var channel = new PlanChannel<String>(1);
        try (var pool = new PlanningScheduler(2, 1, 4, Long.MAX_VALUE)) {
            while (!q.eliminating()) if (q.step()) throw new AssertionError("No reduction");
            var job = pool.submit(new PlanningScheduler.Work<Boolean>() {
                PlanningWave wave;
                public boolean advance(PlanningScheduler.Slice slice) {
                    if (wave != null) {
                        wave.join();
                        q.collect();
                        if (cancel) { q.discard(); return true; }
                        return q.step();
                    }
                    wave = queue.stream(slice, channel, ticket -> true, (ticket, exchange) -> {
                        if (!q.paired()) throw new AssertionError("Missing overlapping request");
                        if (q.reduce() || cancel) exchange.requestOwner();
                    }, ticket -> q.requestBounds());
                    if (wave == null) throw new AssertionError("No donation");
                    return false;
                }
                public java.util.concurrent.CompletableFuture<?> waitingFor() { return PlanningWave.observe(wave); }
                public Boolean result() { return q.blocked(); }
            }, b);
            if (job.get(10, java.util.concurrent.TimeUnit.SECONDS) != (!cancel && quantity > 1))
                throw new AssertionError("Changed proof after worker handoff");
        } finally {
            q.discard();
            if (b.reservedBytes() != 0) throw new AssertionError("Retained sibling");
        }
    }

    public static void main(String[] args) throws Exception {
        borrow(1, true);
        borrow(1, false);
        borrow(2, false);
        for (int n : new int[]{3, 6}) for (int kib : new int[]{n == 3 ? 67 : 135, 192, 576, 4096})
            for (int quantity : new int[]{1, 2}) for (boolean feed : new boolean[]{true, false})
                for (int cut : new int[]{-1, 2*n + 4, 4*n + 12}) run(n, quantity, kib, feed, cut);
    }
}
