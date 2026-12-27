// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.lang.reflect.Field;
import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;

/** The first post-replay charge must not erase a better physical word. */
public final class CountDescentStopTest {
    private static Field field(String name) throws Exception {
        var f = CountSupplySearch.class.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    public static void main(String[] args) throws Exception {
        for (String mode : args.length == 0 ? new String[]{"funded", "cheaper", "cleanup", "control"} : args)
            run(mode);
    }

    @SuppressWarnings("unchecked")
    private static void run(String mode) throws Exception {
        boolean funded = mode.equals("funded") || mode.equals("control");
        boolean fault = !mode.equals("control") && !mode.equals("cleanup");
        var recipes = new LinkedHashMap<String, GraphRecipe<String>>();
        recipes.put("split", new GraphRecipe<>("split", "split", List.of(new GraphRecipe.Slot<>("ore", 23)),
                Map.of("product", 1L, "return", 1L)));
        recipes.put("binder", new GraphRecipe<>("binder", "binder", List.of(new GraphRecipe.Slot<>("ore", 1)), Map.of("paste", 1L)));
        recipes.put("recover", new GraphRecipe<>("recover", "recover",
                List.of(new GraphRecipe.Slot<>("return", 1), new GraphRecipe.Slot<>("paste", 1)), Map.of("product", 1L)));
        var compiler = new GraphCompiler<>(List.copyOf(recipes.values()));
        var stock = Map.of("ore", funded ? 503L : 502L);
        var watch = new AtomicReference<RefillWitnessCheck<String>>();
        var b = new PlanningBudget(1, 60_000_000, 60_000_000, 60_000_000, 128L << 20, () -> false,
                () -> watch.get() != null && watch.get().accepted() ? 2_000_001L : 1L, true);
        var phase = field("phase");
        var replayField = field("replay");
        var candidateField = field("candidate");
        var replay = CountSupplySearch.class.getDeclaredMethod("replay", AllocationSearch.Candidate.class);
        replay.setAccessible(true);
        try (var search = new CountSupplySearch<>(compiler, "product", 41, stock, Set.of(), false, b, 1L)) {
            while (!phase.get(search).toString().equals("DOMAIN"))
                if (search.step()) throw new AssertionError("No supply domain");
            // Supply a legal expensive first word rather than wait for a
            // specific producer order. Its assembly, replay, balancing,
            // new order and the second physical replay all use production code.
            var word = new PlanStep.Sequence(List.of(new PlanStep.Batch("split", 40),
                    new PlanStep.Batch("binder", 1), new PlanStep.Batch("recover", 1)));
            try (var seed = new AllocationSearch.Candidate<>(word, recipes, "product", 41, stock,
                    Map.of(), Set.of(), false, true, true, b, 1L).startupCatalog(compiler.verificationCatalog(), Set.of())) {
                while (!seed.step()) {}
                if (seed.plan == null || seed.plan.feasible()) throw new AssertionError("Missing conditional word");
                candidateField.set(search, seed.plan);
                replay.invoke(search, seed);
                while (search.result() == null)
                    if (search.step()) throw new AssertionError("First replay did not publish " + b.diagnostics());
            }
            var old = search.result();
            while (!phase.get(search).toString().equals("REPLAY")) {
                if (search.step() || !Set.of("DESCENT", "REPLAY").contains(phase.get(search).toString()))
                    throw new AssertionError("No improving descent " + phase.get(search) + " " + b.diagnostics());
            }
            var next = (GraphPlan<String>) candidateField.get(search);
            var verify = (RefillWitnessCheck<String>) replayField.get(search);
            if (next == old || next.feasible() != funded ||
                    !next.missingExact().equals(funded ? Map.of() : Map.of("ore", BigInteger.ONE)))
                throw new AssertionError("Unexpected descent " + next.missingExact());
            if (fault) watch.set(verify);
            boolean timedOut = false;
            try {
                while (search.result() == old && !search.step()) {}
            } catch (PlanningBudget.Exhausted stop) {
                if (!fault || stop.limit() != PlanningBudget.Limit.TIMEOUT || !verify.accepted()) throw stop;
                timedOut = true;
            }
            System.out.println(mode + " old=" + old.missingExact() + " new=" + next.missingExact() +
                    " published=" + search.result().missingExact() + " timeoutAfterAcceptance=" + timedOut +
                    " phase=" + phase.get(search) + " work=" + b.nodes());
            if (search.result() != next) throw new AssertionError("Accepted descent was not retained");
            if (funded) PlanVerifier.verify(next);
            else PlanVerifier.verify(next.fundedForVerification());
            if (mode.equals("cleanup")) while (!search.step()) {}
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Leaked " + b.reservedBytes());
    }
}
