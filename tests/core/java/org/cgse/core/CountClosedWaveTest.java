// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.*;

/** Real scheduler. Stop an optional producer while every partition is still queued.
 * The request and its other producers remain live. No branch state or proof is assigned. */
public final class CountClosedWaveTest {
    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
    private static void await(CountDownLatch gate) {
        try { check(gate.await(5, TimeUnit.SECONDS), "Test gate timed out"); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new AssertionError(e); }
    }
    private static void run(String mode) throws Exception {
        boolean control = mode.equals("control");
        boolean retire = mode.equals("retire");
        boolean funded = mode.equals("funded");
        var budget = new PlanningBudget(0, 1_000_000, 1_000_000, 0, 64L << 20, () -> false, System::nanoTime);
        var catalog = new ArrayList<GraphRecipe<String>>();
        for (int i = 0; i < 17; i++) catalog.add(new GraphRecipe<>("r" + i, "r" + i,
                List.of(new GraphRecipe.Slot<>("ore", 1)), Map.of("plate", 1L)));
        var compiler = new GraphCompiler<>(catalog);
        var search = funded ? new IntegerCountSearch<>(compiler, "plate", 1,
                Map.of("ore", 1L), Map.of(), Set.of(), Set.of(), false, true, budget, 0, null, false) : CountAnytimeTest.press(budget, false, 0);
        var owner = new PlanChannel<String>(1);
        search.forward(owner, PlanChannel.Scope.EXACT);
        var release = new CountDownLatch(1);
        var occupied = new CountDownLatch(1);
        var proposals = new CountAnytimeParallelTest.Wave<>(search);
        if (funded) for (var recipe : catalog.subList(0, 2))
            proposals.proposals.add(CountAnytimeTest.proposal(search, compiler, "plate", budget, recipe.id()));
        var work = new PlanningScheduler.Work<Boolean>() {
            CompletableFuture<?> wave;
            long before, after;
            public boolean advance(PlanningScheduler.Slice slice) {
                if (wave != null) {
                    after = budget.searchWork();
                    return !control || search.step(slice);
                }
                // The coordinator uses one worker. The test gate holds the other until close.
                slice.fork(List.of(() -> {
                    occupied.countDown();
                    await(release);
                    return true;
                }));
                try {
                    await(occupied);
                    // An unfunded press must split its physical alternatives first.
                    if (funded) check(!proposals.advance(slice), "Expected pending verification");
                    else while (search.waitingFor() == null)
                        check(!search.step(slice), "Expected pending proof partitions");
                    wave = search.waitingFor();
                    check(wave != null && !wave.isDone(), "Expected queued workers");
                    check(owner.latest().revision() == 0, "Proof already existed before cutoff");
                    if (retire) owner.retire();
                    if (!control) search.close();
                    before = budget.searchWork();
                    return false;
                } finally { release.countDown(); }
            }
            public CompletableFuture<?> waitingFor() { return control ? search.waitingFor() : wave; }
            public Boolean result() { return owner.latest().status().originalInfeasible(); }
            public void close() { proposals.close(); }
        };
        boolean proof;
        try (var scheduler = new PlanningScheduler(2, 1, 4096, 10_000_000)) {
            proof = scheduler.submit(work, budget).get(10, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            search.close();
        }
        check(budget.reservedBytes() == 0, "Leaked " + budget.reservedBytes());
        System.out.println(mode + " ownerProof=" + proof + " childProof=" + search.infeasible() +
                " workAfterClose=" + (work.after - work.before));
        check(owner.latest().plan() == null && search.result() == null, "Closed producer published a plan");
        check(proof == control, "A child first proved its contradiction after it had been closed");
        if (!control) check(!search.infeasible() && work.after == work.before,
                "Queued work ran after stop, even though the producer had paid for no proof");
    }

    public static void main(String[] args) throws Exception {
        for (String mode : args.length == 0 ? new String[] { "control", "closed", "retire", "funded" } : args)
            run(mode);
    }
}
