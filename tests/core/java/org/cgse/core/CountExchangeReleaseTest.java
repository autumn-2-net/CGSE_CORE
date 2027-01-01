// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;

/** A failed incoming proof exchange must free its private count model before ACYCLIC. */
public final class CountExchangeReleaseTest {
    static final long WORK = 1_000_000, MEMORY = 8L << 20;
    static final Map<String, Long> STOCK = Map.of("ore", 1L);
    static final class Stop implements BooleanSupplier {
        String at;
        PlanningBudget budget;
        long afterCompilation;
        boolean fired;
        public boolean getAsBoolean() {
            if (at == null || fired || budget.searchWork() <= afterCompilation) return false;
            fired = true;
            if (at.equals("fault")) throw new IllegalStateException("simulated inventory monitor");
            if (at.equals("fatal")) throw new LinkageError("simulated fatal");
            return true;
        }
    }
    private static RecipeCountModel<String> create(GraphCompiler<String> c, PlanningBudget b) {
        return RecipeCountModel.create(c, "plate", 1, STOCK, Map.of(), Set.of(), Set.of(), false, b);
    }
    public static void main(String[] args) {
        for (String mode : args.length == 0 ? "aligned control work cancel fault fatal".split(" ") : args)
            sample(mode);
    }

    private static void sample(String mode) {
        long at = trial(mode, -1);
        trial(mode, at);
    }
    private static long trial(String mode, long at) {
        var press = new GraphRecipe<>("press", "press",
                List.of(new GraphRecipe.Slot<>("ore", 1)), Map.of("plate", 1L));
        var other = new GraphRecipe<>("other", "other", press.slots(), press.outputs());
        var c = new GraphCompiler<>(List.of(press, other));
        boolean aligned = mode.equals("aligned");
        var receiver = aligned ? c : new GraphCompiler<>(List.of(other, press));
        var memory = new PlanningMemory(MEMORY);
        var stop = new Stop();
        var b = stop.budget = new PlanningBudget(0, WORK, WORK, 0, MEMORY, stop, System::nanoTime).memory(memory);
        try {
            var base = create(c, b);
            try (var proofs = new OrderProofs<>(base, b)) {
                // One ore excludes two batches of either recipe. Only
                // the reversed receiver pays for a coordinate change.
                var row = new ExactLinearProgram.Constraint(Map.of(0, BigInteger.ONE.negate()), BigInteger.TWO.negate());
                var secondRow = new ExactLinearProgram.Constraint(Map.of(1, BigInteger.ONE.negate()), BigInteger.TWO.negate());
                proofs.publish(base, List.of(new CountConflict(List.of(row)), new CountConflict(List.of(secondRow))));
                if (!proofs.hasCountConflicts()) throw new AssertionError("missing scope");
                if (at < 0) {
                    try (var second = create(receiver, b)) {
                        if (second == null || (second.recipes.get(0) == press) != aligned) throw new AssertionError();
                        return b.searchWork();
                    }
                }
                // Pay through the independently measured second compiler.
                // Registration is lazy. The first preparation visits compile
                // the model and receive the translated facts before tree search.
                stop.afterCompilation = at;
                if (aligned || mode.equals("work")) b.charge(WORK - at);
                if (Set.of("cancel", "fault", "fatal").contains(mode)) stop.at = mode;
                long held = b.reservedBytes(), shared = memory.used();
                boolean accepted = false, registered = false;
                try (var search = new IntegerCountSearch<>(receiver, "plate", 1, STOCK, Map.of(), Set.of(), Set.of(),
                        false, false, b, 0, proofs)) {
                    registered = true;
                    try {
                        while (!search.prepare()) {}
                    } catch (RuntimeException | Error failure) {
                        // The failed handoff itself must retire the private
                        // model before the caller's automatic close can help.
                        if (b.reservedBytes() != held || memory.used() != shared || !proofs.hasCountConflicts())
                            throw new AssertionError("failed preparation did not restore ownership", failure);
                        throw failure;
                    }
                    if (aligned) {
                        accepted = search.admitted() && b.searchWork() == WORK && !b.workRejected();
                    } else {
                        if (!mode.equals("control")) throw new AssertionError("expected stop");
                        while (!search.step()) {}
                        PlanVerifier.verify(search.result());
                        accepted = search.result() != null && search.result().status().executable() && !search.infeasible();
                    }
                } catch (PlanningBudget.Exhausted limit) {
                    if (!mode.equals("work") || limit.limit() != PlanningStatus.Stop.SEARCH_LIMIT ||
                            b.searchWork() <= WORK) throw limit;
                    accepted = true;
                } catch (CancellationException ex) {
                    if (!mode.equals("cancel") || !stop.fired) throw ex;
                    accepted = true;
                } catch (IllegalStateException ex) {
                    if (!mode.equals("fault") || !stop.fired || !ex.getMessage().startsWith("simulated")) throw ex;
                    accepted = true;
                } catch (LinkageError ex) {
                    if (!mode.equals("fatal") || !stop.fired) throw ex;
                    accepted = true;
                }
                if (!registered || !accepted) throw new AssertionError("unexpected result or eager failure");
            }
            long retired = b.reservedBytes(), used = memory.used();
            var next = b.independentSolve(() -> false);
            boolean available = next.tryReserve(MEMORY);
            if (available) next.release(MEMORY);
            System.out.println("mode=" + mode + " at=" + at + " reserved=" + retired +
                    " shared=" + used + " second_budget_full=" + available + " " + b.diagnostics());
            if (!available || retired != 0 || used != 0) throw new AssertionError("proof import leaked its count model");
            return at;
        } finally { b.closeMemory(); }
    }
}
