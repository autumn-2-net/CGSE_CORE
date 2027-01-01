// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.CancellationException;
import static org.cgse.core.AnytimeCaptureChecks.*;

/** A saved bill survives a new trial. Only a guarded, funded word can improve it. */
public final class AnytimePromotionTest {
    private enum Cut { SAVED, BEFORE_UPGRADE, FUNDED, COMPLETE, CANCEL }

    private static void sameWord(GraphPlan<String> snapshot, GraphPlan<String> selected, Map<String, Long> stock) {
        replay(snapshot, stock, "T", 2);
        require(snapshot.preserveSeeds() == selected.preserveSeeds() &&
                snapshot.status().executable() == selected.status().executable() &&
                snapshot.initialExact().equals(selected.initialExact()) &&
                snapshot.missingExact().equals(selected.missingExact()) &&
                snapshot.seeds().equals(selected.seeds()) &&
                snapshot.patternTimesExact().equals(selected.patternTimesExact()), "snapshot changed the selected bill");
        for (String id : snapshot.patternTimesExact().keySet())
            require(snapshot.recipes().get(id) == selected.recipes().get(id), "detached binding " + id);
        require(snapshot.seedOptimality() == null, "restricted optimality claim");
    }

    // Measure the last prefix before promotion independently of how the
    // support trial, binding recovery and startup check split their steps.
    private static long run(Cut cut, boolean preserve, long edge) {
        var catalog = new CapturedCatalog<>(linkedTurnover());
        var stock = linkedStock();
        var b = budget(4_000_000);
        var w = catalog.begin("T", 2, stock, preserve, true, b).conditionalPreviews(true);
        var tracker = new Tracker(w.updates(), b, 2);
        View saved = null;
        long prior = -1;
        try (w) {
            CapturedCatalog.Result<String> answer = null;
            for (int i = 0; i < GUARD; i++) {
                long before = b.threadTicks();
                boolean done = w.step();
                tracker.restricted();
                var plan = tracker.previous.plan();
                if (plan == null) continue;
                if (saved == null) {
                    require(plan.status().conditionalPreview(), "missing initial conditional receipt");
                    replay(plan, stock, "T", 2);
                    saved = tracker.previous;
                }
                if (!plan.status().executable()) sameWord(plan, saved.plan(), stock);
                else {
                    if (prior < 0) prior = before;
                    require(tracker.previous.revision() > saved.revision(), "upgrade without revision");
                    require(!preserve || plan.seeds().getOrDefault("T", 0L) >= 1,
                            "promoted before preserving the circulating target");
                    replay(plan, stock, "T", 2);
                }
                if (done) {
                    require(cut == Cut.COMPLETE, "missed " + cut);
                    answer = w.result();
                    break;
                }
                if (cut == Cut.CANCEL) {
                    b.cancel();
                    try {
                        w.limited(new PlanningBudget.Exhausted(PlanningStatus.Stop.SEARCH_LIMIT));
                        throw new AssertionError("cancel suppressed");
                    } catch (CancellationException expected) {
                        saved.unchanged();
                        return -1;
                    }
                }
                if (cut == Cut.SAVED || cut == Cut.BEFORE_UPGRADE && b.threadTicks() >= edge ||
                        cut == Cut.FUNDED && plan.status().executable()) {
                    var stop = searchCut(b);
                    long s = b.searchWork(), c = b.compilationWork();
                    answer = w.limited(stop);
                    require(s == b.searchWork() && c == b.compilationWork(), "continued after budget stop");
                    break;
                }
            }
            require(saved != null && answer != null, "missing " + cut + " boundary");
            var result = answer.plan();
            require(!answer.coverage().complete() && !w.originalProofComplete(), "promoted a support proof");
            boolean funded = cut == Cut.FUNDED || cut == Cut.COMPLETE;
            require(result.status().executable() == funded, "premature upgrade or lost funded result " + cut);
            if (!funded) sameWord(result, saved.plan(), stock);
            else replay(result, stock, "T", 2);
            tracker.restricted();
            sameWord(tracker.previous.plan(), result, stock);
            var verdict = CapturedProof.verify(w.certificate(1_000_000, 16 * MIB), 1_000_000, 16 * MIB);
            require(verdict.coverage() == CountProof.Verdict.VERIFIED &&
                    (!funded || verdict.execution() == CountProof.Verdict.VERIFIED), "wrong owner " + verdict);
        } finally {
            clean(b);
            tracker.stable();
        }
        saved.unchanged();
        replay(saved.plan(), stock, "T", 2);
        return prior;
    }

    private static void direct(boolean preserve) {
        var stock = Map.of("A", 1L, "D", 1L, "T", 2L);
        var b = budget(4_000_000);
        try (var w = new CapturedCatalog<>(turnover(false)).begin("T", 2, stock, preserve, true, b)
                .conditionalPreviews(true)) {
            while (!w.step()) {}
            var result = w.result().plan();
            require(result.status().executable() && !w.originalProofComplete(), "lost direct stock solution");
            require(result.patternTimes().equals(Map.of("P#0", 1L)), "wrong direct execution");
            require(!preserve || result.seeds().getOrDefault("T", 0L) >= 1, "lost direct target seed");
            replay(result, stock, "T", 2);
        } finally { clean(b); }
    }

    private static void downstream(boolean preserve) {
        var stock = Map.of("A", 1L, "D", 1L, "T", 2L);
        var b = budget(4_000_000);
        try (var work = new CapturedCatalog<>(turnover(true)).begin("out", 2, stock, preserve, true, b)
                .conditionalPreviews(true)) {
            while (!work.step()) {}
            var plan = work.result().plan();
            require(plan.status().executable(), "reused intermediate offered paid output");
            replay(plan, stock, "out", 2);
        } finally { clean(b); }
    }

    public static void main(String[] args) {
        for (boolean preserve : List.of(false, true)) {
            direct(preserve);
            downstream(preserve);
            var edge = run(Cut.COMPLETE, preserve, -1);
            require(edge > 0, "no promotion");
            run(Cut.SAVED, preserve, edge);
            if (preserve) run(Cut.BEFORE_UPGRADE, true, edge);
            run(Cut.FUNDED, preserve, edge);
            run(Cut.CANCEL, preserve, edge);
        }
    }
}
