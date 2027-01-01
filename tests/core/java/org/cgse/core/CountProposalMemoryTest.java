// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicLong;

/** A paid projection may outlive a temporary shortage. No ready sibling
 * means the owner has to return without claiming a contradiction. */
public final class CountProposalMemoryTest {
    private static final Map<String, Long> STOCK = Map.of("ore", 4L, "fuel", 4L);

    private static GraphCompiler<String> compiler() {
        return new GraphCompiler<>(List.of(
                new GraphRecipe<>("left", "left", List.of(new GraphRecipe.Slot<>("ore", 1)), Map.of("x", 1L)),
                new GraphRecipe<>("right", "right", List.of(new GraphRecipe.Slot<>("fuel", 1)), Map.of("y", 1L)),
                new GraphRecipe<>("join", "join", List.of(new GraphRecipe.Slot<>("x", 1), new GraphRecipe.Slot<>("y", 1)),
                        Map.of("T", 1L))));
    }

    private static PlanningBudget budget() {
        return new PlanningBudget(0, 50_000, 50_000, 0, 1L << 20, () -> false, System::nanoTime);
    }

    public static void main(String[] args) {
        check(index(true) == index(false), "A resumed index repeated the measurement");
        for (var mode : Mode.values()) run(mode);
    }

    private static long index(boolean block) {
        var b = budget();
        var graph = compiler();
        try (var model = RecipeCountModel.create(graph, "T", 4, STOCK, Map.of(), Set.of(), Set.of(), true, b);
             var index = new CountDemandIndex<>(graph, model, "T", true, false, null)) {
            if (block) {
                long held = b.availableBytes();
                b.reserve(held);
                var request = new AtomicLong();
                try {
                    check(!index.step(request::set) && !index.ready() && request.get() > 0 && request.get() <= held,
                            "Expected a pending workspace request");
                } finally { b.release(held); }
            }
            CountFrontierChecks.finish(b, 1, index::step);
            check(index.ready(), "Lost measured projection");
        }
        check(b.reservedBytes() == 0, "Index leak");
        return b.searchTicks();
    }

    private enum Mode { RESUME, NO_ROOM, CANCEL, LIMIT }

    private static void run(Mode mode) {
        var b = budget();
        b.enableAlgorithmMetrics();
        try (var job = new CountProposals<>(compiler(), "T", 4, STOCK, Set.of(), null,
                Map.of(), Set.of(), false, true, true, b, 0)) {
            check(!job.step(), "Missing shared model");
            long held = b.availableBytes();
            b.reserve(held);
            try {
                check(!job.step() && job.result() == null, "A single refusal closed the portfolio");
                if (mode == Mode.NO_ROOM) {
                    check(!job.step() && job.step() && job.result() == null, "No producer can free space");
                    long end = b.serviceTicks();
                    check(job.step() && b.serviceTicks() == end, "Ended portfolio resumed without cause");
                    var metrics = b.algorithmMetrics().algorithms();
                    for (var id : List.of("count_proposal_demand", "count_proposal_cycle"))
                        check(metrics.get(id).dispatches() == 1, "Retried while blocked");
                }
            } finally { b.release(held); }
            if (mode == Mode.RESUME) {
                for (int i = 0; !job.step(); i++) check(i < 5_000, "Stalled resumption");
                check(job.result() != null && job.result().status().executable(), "No verified result after release");
                PlanVerifier.verify(job.result());
            } else if (mode != Mode.NO_ROOM) {
                if (mode == Mode.CANCEL) b.cancel();
                else b.charge(b.remainingWork());
                try {
                    for (int i = 0; !job.step(); i++) check(i < 5_000, "Stalled interruption");
                    throw new AssertionError("Suppressed " + mode);
                } catch (CancellationException expected) {
                    check(mode == Mode.CANCEL, "Wrong stop");
                } catch (PlanningBudget.Exhausted expected) {
                    check(mode == Mode.LIMIT && expected.limit() == PlanningStatus.Stop.SEARCH_LIMIT, "Lost work limit");
                }
                check(job.result() == null, "Unchecked candidate escaped on interruption");
            }
        }
        check(b.reservedBytes() == 0 && b.peakBytes() <= b.memoryLimitBytes(), "Proposal leak");
    }

    private static void check(boolean condition, String message) { if (!condition) throw new AssertionError(message); }
}
