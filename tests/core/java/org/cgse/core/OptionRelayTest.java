// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.CancellationException;

/** Check externally visible receipts across catalyst trials of the same order. */
public final class OptionRelayTest {
    private enum Cut { FIRST, MERGED, FINISH, CANCEL }

    private static final GraphRecipe<String> DIRECT = new GraphRecipe<>("direct", "direct",
            List.of(new GraphRecipe.Slot<>("X", 1)), Map.of("G", 1L));

    private static Set<Map<String, Long>> replay(GraphPlan<String> archive) {
        var prices = new HashSet<Map<String, Long>>();
        for (var bill : OpeningLifecycle.options(archive)) {
            if (bill.status().executable() || bill.amount() != 1 || !"G".equals(bill.target()) ||
                    !bill.initialExact().equals(bill.missingExact()) || bill.missingExact().containsKey("G"))
                throw new AssertionError("Wrong order or stock " + bill.missing());
            for (var id : bill.patternTimes().keySet()) {
                var r = bill.recipes().get(id);
                if (!DIRECT.equals(r) && !OrderUnionTest.CATALOG.contains(r))
                    throw new AssertionError("Foreign binding");
            }
            PlanVerifier.verifyRuntimeInventory(bill.fundedForVerification());
            if (!prices.add(bill.missing()) && archive.alternativesCompared())
                throw new AssertionError("Duplicate after comparisons");
        }
        return prices;
    }

    private static void run(boolean same, Cut at) {
        var ring = new GraphCompiler<>(OrderUnionTest.CATALOG);
        var direct = new GraphCompiler<>(List.of(DIRECT));
        var b = new PlanningBudget(0, 1_000_000, 1_000_000, 8192, 64L << 20, () -> false, System::nanoTime);
        var owner = new CatalystPlanningWork<String>(new CatalystPolicy(16, 10), b,
                policy -> new GraphPlanningWork<>(same || policy.maxExtraCopies() == 0 ? ring : direct,
                        "G", 1, Map.of(), false, true, b).catalysts(policy));
        var expected = new HashSet<>(OrderUnionTest.EXPECTED);
        if (!same) expected.add(Map.of("X", 1L));
        try {
            var seen = new HashSet<Map<String, Long>>();
            var checked = Collections.newSetFromMap(new IdentityHashMap<GraphPlan<String>, Boolean>());
            while (!owner.step()) {
                var shown = owner.latest().plan();
                if (shown == null || !checked.add(shown)) continue;
                var paid = replay(shown);
                boolean joined = paid.containsAll(expected);
                if (!joined && at != Cut.FIRST) continue;
                if (joined) seen.addAll(paid);
                if (at == Cut.FINISH) continue;
                if (at == Cut.CANCEL) b.cancel();
                long work = b.nodes();
                var answer = owner.limited(new PlanningBudget.Exhausted(PlanningStatus.Stop.SEARCH_LIMIT));
                if (at == Cut.CANCEL || work != b.nodes()) throw new AssertionError("Invalid interruption");
                if (!PlanRetention.sameWitness(shown, answer) || !replay(answer).containsAll(paid))
                    throw new AssertionError("Lost approved prices " + paid + " on " + at);
                return;
            }
            if (at != Cut.FINISH || !seen.containsAll(expected))
                throw new AssertionError("No visible archive before completion " + same + " " + at + " " + seen);
            var answer = owner.result();
            var delivered = replay(answer);
            if (!delivered.containsAll(expected) || !delivered.equals(replay(owner.latest().plan())))
                throw new AssertionError("Incomplete final archive " + delivered);
            if (!same && !answer.missing().equals(Map.of("X", 1L)))
                throw new AssertionError("Lost selected production route");
        } catch (CancellationException stop) {
            if (at != Cut.CANCEL || !b.requestCancelled()) throw stop;
        } finally {
            owner.close();
            if (b.reservedBytes() != 0) throw new AssertionError("Archive leak");
        }
    }

    public static void main(String[] args) {
        for (var same : List.of(true, false)) for (var cut : Cut.values()) run(same, cut);
    }
}
