// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** An improved paid catalyst loan is already verified in the portfolio.
 * Handoff must not require a second independent replay for that same word. */
public final class SeedOwnerHandoffTest {
    private static Object read(Object owner, String key) throws Exception {
        var field = owner.getClass().getDeclaredField(key);
        field.setAccessible(true);
        return field.get(owner);
    }

    private static GraphRecipe<String> make(String id, long loan) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>("S", loan), new GraphRecipe.Slot<>("R", 1)),
                Map.of("T", 1L, "S", loan));
    }

    @SuppressWarnings("unchecked")
    private static void check(String mode) throws Exception {
        boolean change = !mode.equals("same");
        boolean child = mode.startsWith("child");
        boolean next = mode.endsWith("Next");
        boolean force = !mode.equals("ordinary");
        boolean full = mode.startsWith("full");
        var indirect = new GraphRecipe<>("smaller", "smaller", List.of(
                new GraphRecipe.Slot<>("S", 4), new GraphRecipe.Slot<>("R", 1)), Map.of("M", 1L, "S", 4L));
        var finish = new GraphRecipe<>("finish", "finish", List.of(new GraphRecipe.Slot<>("M", 1)), Map.of("T", 1L));
        var rules = !change ? List.of(make("first", 8)) :
                next ? List.of(make("first", 8), make("smaller", 4)) : List.of(make("first", 8), indirect, finish);
        var b = new PlanningBudget(0, 2_000_000, 2_000_000, 8192, 64L << 20, () -> false, System::nanoTime, next);
        var work = new GraphPlanningWork<>(new GraphCompiler<>(rules), "T", 1, Map.of("S", 8L, "R", 1L),
                true, force, b).catalysts(CatalystPolicy.MINIMAL);
        try {
            while (read(work, "seedOptimization") == null)
                if (work.step()) throw new AssertionError("No seed search " + work.result().result() + " " + b.diagnostics());
            var search = (SeedPortfolio<String>) read(work, "seedOptimization");
            var first = search.result();
            if (!first.feasible() || !first.seeds().equals(Map.of("S", 8L))) throw new AssertionError("Initial " + first.seeds());
            PlanVerifier.verify(first);
            while (!search.step()) {
                if (child && search.result().seeds().equals(Map.of("S", 4L))) break;
            }
            var winner = search.result();
            if (!winner.feasible() || !winner.netProductionVerified() || !winner.seeds().equals(Map.of("S",change ? 4L : 8L)))
                throw new AssertionError("Portfolio " + winner.seeds() + " " + b.diagnostics());
            PlanVerifier.verify(winner);
            long at = b.nodes();
            boolean done = !child && work.step();
            if (full) while (!done) done = work.step();
            if (!done && !child && read(work, "seedOptimization") != null) throw new AssertionError("No handoff");
            if (!done) b.charge(b.remainingWork());
            long before = b.nodes();
            var stop = mode.startsWith("memory") ? PlanningBudget.Limit.MEMORY_LIMIT : PlanningBudget.Limit.SEARCH_LIMIT;
            var answer = done ? work.result() : work.limited(new PlanningBudget.Exhausted(stop));
            System.out.println(mode + " first=" + first.seeds() + " verified=" + winner.seeds() +
                    " work=" + at + " done=" + done + " answer=" + answer.result() + " seeds=" + answer.seeds());
            if (!answer.feasible() || !PlanRetention.sameWitness(answer, winner) ||
                    !Objects.equals(answer.seedOptimality(), winner.seedOptimality()) || b.nodes() != before)
                throw new AssertionError("Improved paid witness or its proof lost");
            PlanVerifier.verify(answer);
            for (var option : answer.alternatives()) PlanVerifier.verify(option.fundedForVerification());
            if (!work.step() || work.result() != answer || b.nodes() != before) throw new AssertionError("Not terminal");
        } finally {
            work.close();
            if (b.reservedBytes() != 0) throw new AssertionError("Leak " + b.reservedBytes());
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 0) args = "same ordinary child childNext owner ownerNext memory full fullNext".split(" ");
        for (String mode : args) check(mode);
    }
}
