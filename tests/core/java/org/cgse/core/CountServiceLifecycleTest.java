// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;

/** Service completion, projection and control experiments on identical boxes. */
public final class CountServiceLifecycleTest {
    private static final List<ExactLinearProgram.Constraint> ONE_OF_TWO = List.of(
            new ExactLinearProgram.Constraint(Map.of(0, ONE, 1, ONE), ONE),
            new ExactLinearProgram.Constraint(Map.of(0, ONE.negate(), 1, ONE.negate()), ONE.negate()));

    public static void main(String[] args) {
        terminalReceipt();
        delayedActivation();
        views(null);
        views(CountViewCursor.Engine.LCG);
        views(CountViewCursor.Engine.PB);
        directedRepair(null);
        directedRepair("count_neighborhood_incumbent");
        directedRepair("count_neighborhood_binary");
        quickTrial(true);
        quickTrial(false);
    }

    private static PlanningBudget budget() {
        return new PlanningBudget(0, 100_000, 16L << 20, () -> false, System::nanoTime);
    }

    // Both closures know the strict objective. A faster feasible rounding
    // cannot terminate improvement with the old or a more expensive point.
    private static void directedRepair(String only) {
        var off = new HashSet<>(List.of("count_neighborhood_binary", "count_neighborhood_relaxed",
                "count_neighborhood_incumbent", "count_neighborhood_pump"));
        if (only != null) off.remove(only);
        var half = new ExactRational(ONE, TWO);
        var budget = budget().disableAlgorithms(off);
        try (var search = new CountNeighborhood(ONE_OF_TWO, new BigInteger[]{ZERO, ZERO}, new BigInteger[]{ONE, ONE},
                new ExactRational[]{half, half}, budget).incumbent(new BigInteger[]{ONE, ZERO}, new BigInteger[]{TWO, ONE})) {
            CountFrontierChecks.finish(budget, 1, search::step);
            if (only == null ? search.counts() != null : !Arrays.equals(search.counts(), new BigInteger[]{ZERO, ONE}))
                throw new AssertionError("Lost or fabricated improvement in " + only);
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Restricted solver retained its private box");
    }

    private static void delayedActivation() {
        var budget = budget();
        try (var reduction = new CountReduction(ONE_OF_TWO, new BigInteger[]{ZERO, ZERO},
                new BigInteger[]{ONE, ONE}, budget)) {
            CountFrontierChecks.finish(budget, 1, reduction::step);
            int[] opened = new int[1];
            CountCursor.Factory factory = (rows, lower, upper, owner) -> {
                if (owner != budget || ++opened[0] != 1) throw new AssertionError("Repeated construction");
                return new CountDomainSearch(rows, lower, upper, owner);
            };
            try (var inactive = CountCursor.Binding.deferred(reduction, factory)) {
                if (inactive.cursor() != null) throw new AssertionError("Unpaid work");
            }
            if (opened[0] != 0) throw new AssertionError("Closing an idle strategy started its search");
            try (var active = CountCursor.Binding.deferred(reduction, factory)) {
                CountFrontierChecks.finish(budget, 1, () -> active.advance(budget) == TaskState.FINISHED);
                var point = active.counts();
                if (point == null || !point[0].add(point[1]).equals(ONE) || active.infeasible())
                    throw new AssertionError("Failed to lift a delayed candidate into the original box");
            }
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Retained a deferred search");
    }

    private static void terminalReceipt() {
        var budget = budget();
        // Draining a terminal outbox can span multiple owner turns. A costly
        // point or conflict must be raised once with the same receipt.
        for (boolean point : List.of(true, false)) {
            var calls = new int[2];
            var cursor = new CountCursor() {
                @Override public boolean step() { return ++calls[0] == 2; }
                @Override public BigInteger[] counts() { return point ? new BigInteger[]{ONE} : null; }
                @Override public void close() { calls[1]++; }
            };
            var receipt = CountCursor.Binding.original(cursor);
            try (receipt) {
                if (receipt.advance(budget) == TaskState.FINISHED || receipt.advance(budget) != TaskState.FINISHED)
                    throw new AssertionError("Invalid count cursor transition");
                var value = receipt.counts();
                if ((value != null) != point || receipt.advance(budget) != TaskState.FINISHED ||
                        value != receipt.counts() || receipt.infeasible())
                    throw new AssertionError("Terminal output lost or silently upgraded");
            }
            receipt.close();
            if (!Arrays.equals(calls, new int[]{2, 1})) throw new AssertionError("Replayed or released twice");
        }
    }

    private static void views(CountViewCursor.Engine only) {
        var disabled = new HashSet<String>();
        for (var engine : CountViewCursor.Engine.values()) if (engine != only && !disabled.add(engine.id))
            throw new AssertionError("Duplicate algorithm id " + engine.id);
        var budget = budget().disableAlgorithms(disabled);
        try (var models = CountModelViews.create(ONE_OF_TWO, new BigInteger[]{ZERO, ZERO},
                new BigInteger[]{ONE, ONE}, budget); var search = new CountViewSearch(models, budget)) {
            models.compileLight();
            var owners = new AnytimeQueue(budget);
            owners.add(search);
            for (int visit = 0; ; visit++) {
                if (visit > 1000) throw new AssertionError("Non-runnable service stayed ready");
                try (var turn = owners.select().begin()) {
                    search.resume();
                    var state = search.advance();
                    if (state == TaskState.YIELDED || state == TaskState.RUNNABLE) continue;
                    if (only == null) {
                        if (state != TaskState.FINISHED || search.infeasible() || search.resumable() || search.counts() != null)
                            throw new AssertionError("Disabled services manufactured a conclusion");
                    } else {
                        if (state != TaskState.WAITING || !only.id.equals(search.candidateOrigin().algorithm()))
                            throw new AssertionError("Wrong producing algorithm " + search.candidateOrigin());
                        var point = search.counts();
                        if (point[0].min(point[1]).signum() < 0 || !point[0].add(point[1]).equals(ONE))
                            throw new AssertionError("Not a feasible original vector");
                        long cost = budget.searchWork();
                        if (search.advance() != TaskState.WAITING || budget.searchWork() != cost)
                            throw new AssertionError("Repeated pending work");
                        search.feedback(search.candidateOrigin(), CountViewSearch.CandidateOutcome.VERIFIED, 0);
                    }
                    break;
                }
            }
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Retained a view");
    }

    private static void quickTrial(boolean saturate) {
        var disabled = new HashSet<String>();
        for (var service : CountAlgorithm.values()) if (service != CountAlgorithm.DOMAINS)
            disabled.add(service.quickId);
        var budget = budget().disableAlgorithms(disabled);
        // Saturating the capacity would require one item, while neither item
        // is available. The real, unsaturated domain has the all-zero point.
        var rows = List.of(ONE_OF_TWO.get(0),
                new ExactLinearProgram.Constraint(Map.of(0, ONE), ZERO),
                new ExactLinearProgram.Constraint(Map.of(1, ONE), ZERO));
        try (var quick = new CountQuickSolve(rows, new BigInteger[]{ZERO, ZERO},
                new BigInteger[]{ONE, ONE}, budget, saturate)) {
            while (quick.advance() != TaskState.FINISHED) {}
            if (quick.infeasible() || !quick.learnedConflicts().isEmpty() ||
                    !saturate && !Arrays.equals(quick.counts(), new BigInteger[]{ZERO, ZERO}))
                throw new AssertionError("Failed to isolate a restricted face");
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Retained a trial");
    }
}
