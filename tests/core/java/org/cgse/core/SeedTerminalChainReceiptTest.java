// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;

/** Read-only handoff: a valid terminal bill may also carry an independent seed proof. */
public final class SeedTerminalChainReceiptTest {
    private static void check(GraphPlan<String> p) {
        PlanVerifier.verify(p.fundedForVerification());
        if (p.status().executable() || !p.missingExact().equals(Map.of("R", BigInteger.ONE)) ||
                !p.seeds().equals(Map.of("S",8L)) || !p.patternTimes().equals(Map.of("make",1L,"finish",1L)))
            throw new AssertionError("Not the same terminal charge " + p.status() + " " + p.missingExact() + " " + p.seeds());
    }

    private static void run(boolean force, boolean full, boolean cancel) {
        var recipe = new GraphRecipe<>("make","make",
                List.of(new GraphRecipe.Slot<>("S",8),new GraphRecipe.Slot<>("R",1)),Map.of("M",1L,"S",8L));
        var finish = new GraphRecipe<>("finish","finish",List.of(new GraphRecipe.Slot<>("M",1)),Map.of("T",1L));
        var compiler = new GraphCompiler<>(List.of(recipe,finish));
        var b = new PlanningBudget(0,2_000_000,2_000_000,8192,64L<<20,()->false,System::nanoTime);
        var work = new GraphPlanningWork<>(compiler,"T",1,Map.of("S",8L),true,force,b)
                .catalysts(CatalystPolicy.MINIMAL);
        try {
            boolean done;
            GraphPlan.SeedOptimality expected = null;
            while (!(done = work.step())) {
                var issued = work.latest().plan();
                if (issued == null) continue;
                PlanVerifier.verify(issued.status().executable() ? issued : issued.fundedForVerification());
                var proof = issued.seedOptimality();
                if (proof == null || !proof.cardinalityProven()) continue;
                check(issued);
                if (!proof.fundedPreview() || proof.types() != 1 || proof.lowerTypeBound() != 1)
                    throw new AssertionError("Invalid support evidence " + proof);
                expected = proof;
                if (!full) break;
            }
            if (!full && expected == null) throw new AssertionError("No published certificate before settlement");
            if (full) expected = work.result().seedOptimality();
            if (expected == null || !expected.cardinalityProven() || !expected.fundedPreview() ||
                    expected.types() != 1 || expected.lowerTypeBound() != 1 ||
                    full && !expected.quantitiesParetoProven())
                throw new AssertionError("No verified bound " + expected);
            if (cancel) b.cancel();
            else if (!done) b.charge(b.remainingWork());
            long before = b.nodes();
            GraphPlan<String> received;
            try {
                received = done ? work.result() : work.limited(new PlanningBudget.Exhausted(PlanningStatus.Stop.SEARCH_LIMIT));
            } catch(CancellationException expectedCancellation) {
                if (!cancel) throw expectedCancellation;
                return;
            }
            if (cancel || b.nodes()!=before) throw new AssertionError("Cancel or work handling");
            check(received);
            if (!Objects.equals(received.seedOptimality(),expected))
                throw new AssertionError("Equal charge dropped certified seed information");
        } finally {
            work.close();
            if (b.reservedBytes()!=0) throw new AssertionError("Leak " + b.reservedBytes());
        }
    }

    public static void main(String[] args) {
        for (boolean force : List.of(false, true)) {
            run(force, true, false);
            run(force, false, false);
            run(force, false, true);
        }
    }
}
