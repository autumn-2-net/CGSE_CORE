// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;

/** Read-only handoff: a valid terminal bill may also carry an independent seed proof. */
public final class SeedTerminalChainReceiptTest {
    private static Object read(Object owner, String name) throws Exception {
        var f = owner.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(owner);
    }

    private static void check(GraphPlan<String> p) {
        PlanVerifier.verify(p.fundedForVerification());
        if (p.feasible() || !p.missingExact().equals(Map.of("R", BigInteger.ONE)) ||
                !p.seeds().equals(Map.of("S",8L)) || !p.patternTimes().equals(Map.of("make",1L,"finish",1L)))
            throw new AssertionError("Not the same terminal charge " + p.result() + " " + p.missingExact() + " " + p.seeds());
    }

    @SuppressWarnings("unchecked")
    private static void run(String mode) throws Exception {
        boolean early = mode.equals("bound");
        boolean full = mode.equals("full");
        boolean cancel = mode.equals("cancel");
        var recipe = new GraphRecipe<>("make","make",
                List.of(new GraphRecipe.Slot<>("S",8),new GraphRecipe.Slot<>("R",1)),Map.of("M",1L,"S",8L));
        var finish = new GraphRecipe<>("finish","finish",List.of(new GraphRecipe.Slot<>("M",1)),Map.of("T",1L));
        var compiler = new GraphCompiler<>(List.of(recipe,finish));
        var b = new PlanningBudget(0,2_000_000,2_000_000,8192,64L<<20,()->false,System::nanoTime,false);
        var work = new GraphPlanningWork<>(compiler,"T",1,Map.of("S",8L),true,!mode.equals("ordinary"),b)
                .catalysts(CatalystPolicy.MINIMAL);
        try {
            while (read(work,"seedOptimization")==null) {
                if (work.step()) throw new AssertionError("No seed stage " + work.result().result() + " " + b.diagnostics());
            }
            var first = (GraphPlan<String>)read(work,"positiveRefillVerified");
            var search = (SeedPortfolio<String>)read(work,"seedOptimization");
            var end = false;
            while (!(end=search.step())) {
                var proof = search.result().seedOptimality();
                if (early && proof!=null && proof.cardinalityProven()) break;
            }
            var winner = search.result();
            check(winner);
            var expected = winner.seedOptimality();
            if (expected==null || !expected.cardinalityProven() || !expected.fundedPreview() ||
                    expected.types()!=1 || expected.lowerTypeBound()!=1)
                throw new AssertionError("No verified bound " + expected);
            if (first != null && (!first.conditionalPreview() || first.seedOptimality() != null ||
                    !first.initialExact().equals(winner.initialExact()) || !first.missingExact().equals(winner.missingExact())))
                throw new AssertionError("Expected a provisional word at the same physical price");
            if (first != null) PlanVerifier.verify(first.fundedForVerification());
            boolean done = false;
            if (full || mode.equals("owner")) done=work.step();
            if (full) while (!done) done=work.step();
            if (cancel) b.cancel();
            else if (!done) b.charge(b.remainingWork());
            long before = b.nodes();
            GraphPlan<String> received;
            try {
                received = done ? work.result() : work.limited(new PlanningBudget.Exhausted(PlanningBudget.Limit.SEARCH_LIMIT));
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

    public static void main(String[] args) throws Exception {
        if (args.length==0) args="full child bound owner ordinary cancel".split(" ");
        for (var mode:args) run(mode);
    }
}
