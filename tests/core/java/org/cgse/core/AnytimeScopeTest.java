// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;
import static org.cgse.core.AnytimeCaptureChecks.*;

/** Exercise API ownership, original-vs-restricted proofs and exact binding identity independently. */
public final class AnytimeScopeTest {
    private static GraphRecipe<String> direct(String id, String resource) {
        return new GraphRecipe<>(id, "producer-" + id, List.of(new GraphRecipe.Slot<>(resource, 1)), Map.of("G", 1L));
    }

    private static void graph(GraphMode mode, boolean funded) throws Exception {
        var b = budget(1_000_000);
        var rules = List.of(direct("a", "rawA"), direct("b", "rawB"));
        var stock = funded ? Map.of("rawA", 1L) : Map.<String, Long>of();
        var g = new GraphPlanningWork<>(new GraphCompiler<>(rules), "G", 1, stock,
                Set.of(), Map.of(), false, true, b, mode).catalysts(CatalystPolicy.MINIMAL).missingPreview(false);
        var tracker = new Tracker(g.updates(), b);
        try {
            int i = 0;
            boolean done;
            do {
                require(++i < GUARD, "graph did not finish");
                done = g.step();
                var now = tracker.sample();
                if (mode == GraphMode.ACYCLIC || funded) require(!now.proof(), "foreign graph proof");
                if (now.plan() != null) {
                    require(funded && now.plan().feasible(), "disabled graph preview escaped");
                    replay(now.plan(), stock);
                }
            } while (!done);
            var p = g.result();
            boolean exact = mode == GraphMode.FULL && !funded;
            require(g.originalProofComplete() == exact && p.feasible() == funded && p.missingExact().isEmpty(),
                    "graph outcome " + mode + " " + p.result());
            if (exact) require(p.result() == GraphPlan.Result.INFEASIBLE, "no complete proof in control");
            if (funded) replay(p, stock);
            var latest = tracker.sample();
            require(latest.proof() == exact && (latest.plan() != null) == funded, "wrong graph snapshot");
            System.out.println("OK graph " + mode + " funded=" + funded + " proof=" + exact);
        } finally {
            g.close();
            tracker.stable();
            clean(b);
        }
    }

    private static void disabled(GraphMode mode) throws Exception {
        var b = budget(1_000_000);
        var capture = new CapturedCatalog<>(chain(false), false);
        try (var work = capture.begin("G", 1, Map.of("spare", 1L), false, true, b)
                .graphMode(mode).catalysts(CatalystPolicy.MINIMAL).conditionalPreviews(false)) {
            var tracker = new Tracker(work.updates(), b);
            boolean done;
            int steps = 0;
            do {
                require(++steps < GUARD, "disabled trial did not finish");
                done = work.step();
                tracker.restricted();
                require(tracker.previous.plan() == null, "disabled symbolic preview escaped");
            } while (!done);
            var answer = work.result();
            require(!answer.plan().feasible() && answer.plan().missingExact().isEmpty() &&
                    !answer.coverage().complete() && !work.originalProofComplete(), "nested trial imported debt");
            System.out.println("OK disabled preview " + mode);
        } finally { clean(b); }
    }

    private static GraphPlan<String> simple(GraphRecipe<String> rule, boolean funded) {
        String key = rule.inputs().keySet().iterator().next();
        var opening = Map.of(key, 1L);
        return new GraphPlan<>("G", 1, false, new PlanStep.Batch(rule.id(), 1),
                Map.of(rule.id(), rule), opening, Map.of(), funded ? Map.of() : opening,
                funded ? GraphPlan.Result.FEASIBLE_NOT_PROVEN_OPTIMAL : GraphPlan.Result.INCOMPLETE_MODEL, 0, 0);
    }

    private static void bindings(boolean foreign) {
        var b = budget(100_000);
        var oldRule = direct("other", "Y");
        var real = direct("make", "X");
        var stock = Map.of("X", 1L);
        var old = simple(oldRule, false);
        // The equal-by-value clone is a distinct recipe object outside this compiler.
        var offer = simple(foreign ? direct("make", "X") : real, true);
        replay(old, stock);
        replay(offer, stock);
        var compiler = new GraphCompiler<>(List.of(oldRule, real));
        var check = new RefillWitnessCheck<>(compiler, stock, Set.of(), Map.of(), Set.of(), true, b);
        try (var transfer = new RefillPublication<>(old, offer, b).recheck(check)) {
            int steps = 0;
            while (!transfer.step()) {
                require(++steps < GUARD, "publication stalled");
                if (foreign) require(!transfer.result().feasible(), "early foreign approval");
            }
            var p = transfer.result();
            replay(p, stock);
            require(foreign ? p.steps() == old.steps() : p.steps() == offer.steps(),
                    "incorrect binding accepted " + foreign);
            System.out.println("OK publication foreign=" + foreign);
        } finally { clean(b); }
    }

    private enum Exit { COMPLETE, LIMIT, CANCEL, FALLBACK }

    // The primary adapter is an anonymous Work. Discover its captured owner by type, not a generated field name.
    private static Object child(RequestPlanningWork<String> request) throws Exception {
        var current = field(request, "current");
        if (current == null) return null;
        for (var f : current.getClass().getDeclaredFields()) {
            if (!CapturedCatalog.Work.class.isAssignableFrom(f.getType())) continue;
            f.setAccessible(true);
            return f.get(current);
        }
        return null;
    }

    private static void request(GraphMode mode, boolean funded, Exit exit) throws Exception {
        var b = budget(1_000_000);
        var reports = new AtomicInteger();
        var stock = funded ? Map.of("spare", 1L, "raw", 1L) : Map.of("spare", 1L);
        var catalog = new CapturedCatalog<>(chain(false), false);
        var q = new RequestPlanningWork<String>(null, catalog, "G", 1, stock, Set.of(), null,
                false, false, "anytime", CatalystPolicy.MINIMAL, true, true, b, () -> false,
                ignored -> reports.incrementAndGet()).graphMode(mode);
        var tracker = new Tracker(q.updates(), b);
        PlanningBudget secondary = null;
        try {
            GraphPlan<String> p = null;
            if (exit == Exit.FALLBACK) {
                require(mode == GraphMode.FULL, "invalid test setup");
                // An empty first attempt is legitimately eligible for an independent ACYCLIC call.
                var stop = searchCut(b);
                long before = b.searchWork();
                p = q.limited(stop);
                secondary = q.activeBudget();
                require(secondary != b && b.searchWork() == before && secondary.nodes() > 0,
                        "fallback reused first account");
                var first = q.attempts().primary();
                var next = q.attempts().fallback();
                require(first.stoppedBy() == stop.limit() && first.refill() == null &&
                        !first.fullInfeasibilityProven() && next.mode() == GraphMode.ACYCLIC &&
                        !next.fullInfeasibilityProven() && q.fallbackMode() && reports.get() == 1,
                        "bad fallback receipt " + q.attempts());
            } else {
                boolean ready = false;
                for (int i = 0; i < GUARD; i++) {
                    boolean done = q.advance(null);
                    tracker.restricted();
                    if (tracker.previous.plan() != null)
                        chainPlan(tracker.previous.plan(), stock, false);
                    if (done) { p = q.result(); break; }
                    var symbolic = field(child(q), "symbolic");
                    if (field(symbolic, "verified") == null) continue;
                    ready = true;
                    chainPlan(tracker.previous.plan(), stock, false);
                    if (exit == Exit.COMPLETE) continue;
                    if (exit == Exit.CANCEL) {
                        b.cancel();
                        try {
                            q.limited(new PlanningBudget.Exhausted(PlanningBudget.Limit.SEARCH_LIMIT));
                            throw new AssertionError("cancel converted to delivery");
                        } catch (CancellationException expected) {
                            require(reports.get() == 0 && !q.fallbackMode(), "cancel started fallback");
                            System.out.println("CANCELLED request " + mode + " funded=" + funded);
                            return;
                        }
                    }
                    var stop = searchCut(b);
                    long s = b.searchWork(), c = b.compilationWork();
                    p = q.limited(stop);
                    require(b.searchWork() == s && b.compilationWork() == c, "continued after cut");
                    require(q.attempts().primary().stoppedBy() == stop.limit(), "wrong attempt stop");
                    break;
                }
                require(ready && exit != Exit.CANCEL && p != null, "no request handoff " + mode + " " + exit);
                require(!q.fallbackMode() && reports.get() == 0 && q.attempts().fallback() == null,
                        "primary receipt should have ended request");
                var first = q.attempts().primary();
                require(first.mode() == mode && !first.fullInfeasibilityProven() &&
                        (funded ? first.refill() == null : first.refill() == GraphPlan.Result.INCOMPLETE_MODEL),
                        "wrong proof scope " + first);
            }
            chainPlan(p, stock, false);
            require(q.result() == p, "unstable result");
            Cost saved = secondary == null ? null : Cost.of(secondary);
            tracker.restricted();
            chainPlan(tracker.previous.plan(), stock, false);
            if (saved != null) require(saved.equals(Cost.of(secondary)), "polled fallback account was charged");
            System.out.println("OK request " + mode + " " + exit + " funded=" + funded);
        } finally {
            q.close();
            tracker.stable();
            if (secondary != null) clean(secondary);
            clean(b);
        }
    }

    public static void main(String[] args) throws Exception {
        for (boolean foreign : List.of(false, true)) bindings(foreign);
        for (var mode : GraphMode.values()) {
            disabled(mode);
            for (boolean funded : List.of(false, true)) {
                graph(mode, funded);
                for (var exit : Exit.values())
                    if (exit != Exit.FALLBACK || mode == GraphMode.FULL) request(mode, funded, exit);
            }
        }
    }
}
