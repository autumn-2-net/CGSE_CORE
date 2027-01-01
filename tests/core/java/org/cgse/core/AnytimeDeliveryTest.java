// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import static org.cgse.core.AnytimeCaptureChecks.*;

/** Stop at actual publication boundaries, without a step number or a synthetic child result. */
public final class AnytimeDeliveryTest {
    private enum Cut { COMPLETE, SEARCH, LAST_ROW, EXACT_CAP, CANCEL }

    /** The last charged prefix is observable independently of the
     * owner's representation of partially registered coverage. */
    private static long charged(GraphMode mode, boolean funded, boolean reverse) {
        var stock = funded ? Map.of("spare", 1L, "raw", 1L) : Map.of("spare", 1L);
        var b = budget(1_000_000);
        try (var w = new CapturedCatalog<>(chain(reverse), false).begin("G", 1, stock, false, true, b)
                .graphMode(mode).catalysts(CatalystPolicy.MINIMAL).conditionalPreviews(true)) {
            while (!w.step()) {}
            chainPlan(w.result().plan(), stock, reverse);
            return b.threadTicks();
        } finally { clean(b); }
    }

    private static void run(GraphMode mode, boolean funded, boolean reverse, Cut cut) {
        var stock = funded ? Map.of("spare", 1L, "raw", 1L) : Map.of("spare", 1L);
        var b = budget(1_000_000);
        var work = new CapturedCatalog<>(chain(reverse), false).begin("G", 1, stock, false, true, b)
                .graphMode(mode).catalysts(CatalystPolicy.MINIMAL).conditionalPreviews(true);
        var tracker = new Tracker(work.updates(), b);
        var name = mode + "/" + (funded ? "funded" : "bill") + "/" + cut + "/reverse=" + reverse;
        CapturedCatalog.Result<String> answer;
        View paid = null;
        boolean reached = false;
        try (work) {
            long edge = charged(mode, funded, reverse);
            for (int i = 0; i < GUARD; i++) {
                require(!work.step(), name + " did not yield for binding registration");
                tracker.restricted();
                if (tracker.previous.plan() == null || b.threadTicks() < edge) continue;
                reached = true;
                paid = tracker.previous;
                chainPlan(paid.plan(), stock, reverse);
                break;
            }
            require(reached, name + " did not publish the final paid prefix");
            require(!work.originalProofComplete(), name + " support acquired negative authority");
            if (cut == Cut.CANCEL) {
                b.cancel();
                try {
                    work.limited(new PlanningBudget.Exhausted(PlanningStatus.Stop.SEARCH_LIMIT));
                    throw new AssertionError(name + " ignored cancellation");
                } catch (CancellationException expected) {
                    paid.unchanged();
                    System.out.println("CANCELLED " + name);
                    return;
                }
            }
            if (cut == Cut.COMPLETE || cut == Cut.EXACT_CAP) {
                if (cut == Cut.EXACT_CAP) {
                    b.compilationCharge(b.remainingCompilationWork());
                    b.charge(b.remainingWork());
                }
                long before = b.threadTicks();
                int steps = 0;
                while (!work.step()) {
                    require(++steps < GUARD, name + " no completion");
                    tracker.restricted();
                }
                answer = work.result();
                require(b.threadTicks() == before, name + " coverage charged the solve twice");
            } else {
                PlanningBudget.Exhausted stop;
                if (cut == Cut.LAST_ROW) {
                    long before = b.threadTicks();
                    work.step();
                    require(before == b.threadTicks(), name + " charged registration");
                    tracker.restricted();
                    b.compilationCharge(b.remainingCompilationWork());
                    try {
                        // A competing task consumes the next unit during or
                        // just after registration. Delivery still owes both bindings.
                        b.compilationCharge(1);
                        throw new AssertionError(name + " competing task escaped compilation cap");
                    } catch (PlanningBudget.Exhausted exhausted) {
                        stop = exhausted;
                        require(stop.limit() == PlanningStatus.Stop.SEARCH_LIMIT, name + " unexpected compilation stop");
                    }
                } else stop = searchCut(b);
                long search = b.searchWork(), compilation = b.compilationWork();
                answer = work.limited(stop);
                require(work.limited(stop) == answer, name + " non-idempotent terminal handoff");
                require(search == b.searchWork() && compilation == b.compilationWork(), name + " post-limit billing");
            }
            tracker.restricted();
            chainPlan(tracker.previous.plan(), stock, reverse);
            chainPlan(answer.plan(), stock, reverse);
            var scopes = answer.coverage().domains();
            require(!answer.coverage().complete() && scopes.size() == 2, name + " lost or enlarged coverage " + scopes);
            var make = scopes.stream().filter(s -> s.id().equals("make")).findFirst().orElseThrow();
            var finish = scopes.stream().filter(s -> s.id().equals("finish")).findFirst().orElseThrow();
            require(make.expanded().signum() == 0 && make.total().equals(BigInteger.TWO) &&
                    make.additional().equals(List.of(reverse ? BigInteger.ZERO : BigInteger.ONE)),
                    name + " wrong binding " + make);
            require(finish.expanded().equals(BigInteger.ONE) && finish.additional().isEmpty(),
                    name + " singleton coverage changed " + finish);
            require(!work.originalProofComplete(), name + " transferred a local negative");
        } finally {
            clean(b);
            tracker.stable();
        }
        require(work.result() == answer, name + " close lost the result");
        paid.unchanged();
        var replay = CapturedProof.verify(work.certificate(1_000_000, 16 * MIB), 1_000_000, 16 * MIB);
        require(replay.coverage() == CountProof.Verdict.VERIFIED && replay.witnessPresent() == funded,
                name + " invalid scope certificate " + replay);
        if (funded) require(replay.execution() == CountProof.Verdict.VERIFIED, name + " invalid execution");
        System.out.println("OK " + name + " " + answer.plan().status() + " " + answer.plan().missingExact()
                + " search=" + b.searchWork() + " compile=" + b.compilationWork());
    }

    public static void main(String[] args) {
        for (var mode : GraphMode.values()) for (boolean funded : List.of(false, true))
            for (var cut : Cut.values()) run(mode, funded, cut == Cut.LAST_ROW || cut == Cut.EXACT_CAP, cut);
    }
}
