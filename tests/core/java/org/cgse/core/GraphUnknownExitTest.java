// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;

import static org.cgse.core.AnytimeCaptureChecks.*;

/** An interrupted search may carry a paid witness with or without a proof. */
public final class GraphUnknownExitTest {
    private enum Stop { FAULT, LIMIT, CANCEL }

    private static void noReceipt(Stop stop) {
        var b = budget(2_000_000, 2_000_000);
        var make = producer("R", 1);
        var work = new GraphPlanningWork<>(new GraphCompiler<>(List.of(make)), "T", 2,
                Map.of("R", 1L), Set.of(), Map.of("reserve", 1L), true, true, b, GraphMode.FULL);
        try {
            var fault = new IllegalStateException("inconclusive");
            if (stop == Stop.FAULT) {
                try {
                    work.afterFailure(fault);
                    throw new AssertionError("unclaimed failure hidden");
                } catch (IllegalStateException signal) {
                    require(signal == fault, "changed failure");
                }
            } else {
                var answer = work.limited(searchCut(b));
                require(answer.status().stop() == PlanningStatus.Stop.SEARCH_LIMIT && answer.missingExact().isEmpty(),
                        "empty trial invented a paid result");
            }
            require(work.latest().plan() == null && !work.originalProofComplete(), "premature proof");
        } finally { work.close(); clean(b); }
    }

    private static GraphRecipe<String> producer(String material, long units) {
        return new GraphRecipe<>(material, material, List.of(new GraphRecipe.Slot<>(material, units)),
                Map.of("T", 1L, "reserve", 1L));
    }

    private static void run(GraphMode mode, int sources, Stop stop) {
        var b = budget(2_000_000, 2_000_000);
        var rows = new ArrayList<>(List.of(producer("R", 1)));
        if (sources == 2) rows.add(new GraphRecipe<>("other", "other",
                List.of(new GraphRecipe.Slot<>("R", 2)), Map.of("T", 1L)));
        if (sources == 3) rows.addAll(List.of(producer("S", 1), producer("U", 1)));
        var stock = Map.of("R", 1L);
        var seeds = Map.of("reserve", 1L);
        var work = new GraphPlanningWork<>(new GraphCompiler<>(rows), "T", 2, stock, Set.of(), seeds,
                true, true, b, mode).catalysts(CatalystPolicy.MINIMAL);
        try {
            while (work.latest().plan() == null) {
                if (work.step() && work.latest().plan() == null) throw new AssertionError("no bill");
            }
            var bill = work.latest().plan();
            replay(bill, stock, "T", 2);
            require(bill.missingExact().equals(Map.of("R", BigInteger.ONE)), "wrong first bill");
            boolean proof = work.originalProofComplete();
            require(!proof || mode == GraphMode.FULL, "restricted proof");
            require(!proof || bill.status().plan() == PlanningStatus.Plan.REFILL, "unreported stock obstruction");
            if (stop == Stop.CANCEL) b.cancel();
            try {
                var plan = stop == Stop.LIMIT ? work.limited(searchCut(b))
                        : work.afterFailure(new IllegalStateException("inconclusive"));
                require(stop != Stop.CANCEL, "cancel ignored");
                require(plan.status().conditionalPreview() != proof && work.originalProofComplete() == proof,
                        "changed proof scope");
                require(plan.missingExact().equals(bill.missingExact()) &&
                        plan.patternTimesExact().equals(bill.patternTimesExact()) && plan.seeds().equals(seeds),
                        "lost the checked bill");
                replay(plan, stock, "T", 2);
                for (var option : plan.alternatives()) replay(option, stock, "T", 2);
            } catch (CancellationException cancelled) {
                if (stop != Stop.CANCEL) throw cancelled;
            }
        } finally { work.close(); clean(b); }
    }

    public static void main(String[] args) {
        noReceipt(Stop.FAULT);
        noReceipt(Stop.LIMIT);
        for (var mode : GraphMode.values()) for (int sources = 1; sources <= 3; sources++)
            for (var stop : Stop.values()) run(mode, sources, stop);
    }
}
