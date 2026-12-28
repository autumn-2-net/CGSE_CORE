// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.CancellationException;

/** A completed fold must not debit the same request a second time on every force-proof slice. */
public final class PhysicalCompletionBoundaryTest {
    private static final class Clock implements java.util.function.LongSupplier {
        boolean late;
        public long getAsLong() { return late ? 1_000_001L : 1L; }
    }
    private static void run(String test) {
        run(test, false);
        if (test.equals("force")) run(test, true);
    }
    private static void run(String test, boolean dependent) {
        var clock = new Clock();
        var b = new PlanningBudget(1, 1_000_000, 1_000_000, 8192, 64L<<20, () -> false, clock, true);
        var recipes = new LinkedHashMap<String,GraphRecipe<String>>();
        var steps = new ArrayList<PlanStep>();
        for (int i=1; i<=32; i++) {
            String id = "r"+i;
            recipes.put(id,new GraphRecipe<>(id,id, List.of(new GraphRecipe.Slot<>("X"+(i-1),1)), Map.of("X"+i,1L)));
            steps.add(new PlanStep.Batch(id,1));
        }
        // The original pair has an immediate gain/output-ratio proof.
        // In the incremental variant the second operation has a better
        // ratio but needs a token made exclusively by the first one.
        recipes.put("grow",new GraphRecipe<>("grow","grow", List.of(new GraphRecipe.Slot<>("T",1),
                new GraphRecipe.Slot<>("X32",1)), dependent ? Map.of("T",2L,"tag",1L) : Map.of("T",2L)));
        steps.add(new PlanStep.Batch("grow",1));
        recipes.put("grow2",new GraphRecipe<>("grow2","grow2", List.of(new GraphRecipe.Slot<>(dependent ? "tag" : "T",1),
                new GraphRecipe.Slot<>("Y",1)), Map.of("T",3L)));
        steps.add(new PlanStep.Batch("grow2",1));
        var word = new PlanStep.Sequence(steps);
        var stock = Map.of("T", 2L, "X0", 1L, "Y", 1L);
        boolean cancel = test.endsWith("Cancel"), deadline = test.endsWith("Deadline");
        try (var assembly = new PlanAssembly<>("T",5,false,word,recipes,Map.of(),stock,Set.of(),null,b,
                System.nanoTime(),CatalystPolicy.MINIMAL,GraphMode.FULL,true)) {
            while (!assembly.step()) {}
            var plan = assembly.result();
            PlanVerifier.verify(plan);
            if (test.startsWith("assembly")) {
                if (deadline) clock.late = true;
                else if (cancel) b.cancel();
                else b.charge(b.remainingWork());
                long paid = b.searchWork();
                if (!assembly.step() || b.searchWork()!=paid || assembly.result()!=plan)
                    throw new AssertionError("assembly replay");
            } else try (var v = new PlanVerification<>(plan,b)) {
                while (!v.step()) {}
                if (test.equals("force")) {
                    long extra = 0;
                    int slices = 0;
                    try (var proof = new ForceCraftProof<>(plan,v,Map.of(),b)) {
                        while (!proof.step()) {
                            slices++;
                            long paid = b.searchWork();
                            if (!v.step()) throw new AssertionError("completed verifier regressed");
                            extra += b.searchWork() - paid;
                        }
                        if (!proof.proved()) throw new AssertionError("cannot skip growth");
                    }
                    System.out.println("force slices="+slices+" extra="+extra);
                    if (slices == 0) {
                        if (dependent) throw new AssertionError("no interrupted proof");
                        long paid = b.searchWork();
                        if (!v.step() || !v.step()) throw new AssertionError("completed verifier regressed");
                        extra += b.searchWork() - paid;
                    }
                    if (extra!=0) throw new AssertionError("repeated paid fold");
                } else {
                    if (deadline) clock.late = true;
                    else if (cancel) b.cancel();
                    else b.charge(b.remainingWork());
                    long paid = b.searchWork();
                    if (!v.step() || b.searchWork()!=paid) throw new AssertionError("verification replay");
                }
            }
            if (cancel) throw new AssertionError("cancel ignored");
        } catch (CancellationException ex) {
            if (!cancel) throw ex;
        } finally {
            if (b.reservedBytes()!=0) throw new AssertionError("physical accounting leak");
        }
    }
    public static void main(String[] args) {
        if (args.length == 0) args = new String[]{"assembly","verify","force"};
        for (String test : args) run(test);
    }
}
