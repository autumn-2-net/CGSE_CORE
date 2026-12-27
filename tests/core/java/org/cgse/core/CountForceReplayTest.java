// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.function.LongSupplier;

/** The original force contract was discharged by a productive target seed.
 * Observe the real branch, never replace its answer or its verifier. */
public final class CountForceReplayTest {
    private static final class Clock implements LongSupplier {
        IntegerCountBranch<String> root;
        GraphPlan<String> seen;
        boolean late, before;
        public long getAsLong() {
            if (seen == null && root != null && root.assembling != null) {
                var assembly = root.assembling;
                if (before) {
                    if (assembly.proposed != null) seen = assembly.proposed;
                } else if (assembly.plan != null) seen = assembly.plan;
            }
            return late && seen != null ? 1_000_001L : 1L;
        }
    }

    @SuppressWarnings("unchecked")
    private static IntegerCountBranch<String> first(IntegerCountSearch<String> search) throws Exception {
        var field = IntegerCountSearch.class.getDeclaredField("pending");
        field.setAccessible(true);
        return ((Deque<IntegerCountBranch<String>>) field.get(search)).getFirst();
    }

    private static void check(GraphPlan<String> plan) {
        if (plan == null || !plan.feasible() || plan.amount() != 2 || !plan.target().equals("T") ||
                plan.netProductionVerified() || !plan.missingExact().isEmpty() ||
                !plan.patternTimesExact().equals(Map.of("grow", BigInteger.ONE)) ||
                !plan.initialExact().equals(Map.of("T", BigInteger.ONE, "ore", BigInteger.ONE)))
            throw new AssertionError("expected one productive firing, net=1, gross=2");
        PlanVerifier.verify(plan);
        var budget = new PlanningBudget(0, 1_000_000, () -> false);
        try (var verification = new PlanVerification<>(plan, budget)) {
            while (!verification.step()) {}
            try (var proof = new ForceCraftProof<>(plan, verification, Map.of(), budget)) {
                while (!proof.step()) {}
                if (!proof.proved()) throw new AssertionError("force obligation");
            }
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("oracle memory");
    }

    private static void run(String mode) throws Exception {
        var clock = new Clock();
        clock.before = mode.startsWith("early");
        clock.late = clock.before || mode.startsWith("cut");
        var budget = new PlanningBudget(1, 1_000_000, 1_000_000, 0, 64L << 20,
                () -> false, clock, !mode.endsWith("old"));
        var grow = new GraphRecipe<>("grow", "grow",
                List.of(new GraphRecipe.Slot<>("T", 1), new GraphRecipe.Slot<>("ore", 1)), Map.of("T", 2L));
        var compiler = new GraphCompiler<>(List.of(grow));
        var stock = Map.of("T", 1L, "ore", 1L);
        GraphPlan<String> returned;
        PlanningBudget.Exhausted stop = null;
        try (var search = new IntegerCountSearch<>(compiler, "T", 2, stock, Map.of(),
                Set.of(), Set.of(), false, true, budget, System.nanoTime())) {
            var root = first(search);
            clock.root = root;
            if (mode.contains("lift")) root.compiledCandidate(new BigInteger[]{BigInteger.ONE}, new PlanStep.Batch("grow", 1));
            try {
                while (!search.step()) {}
            } catch (PlanningBudget.Exhausted exhausted) { stop = exhausted; }
            returned = search.result();
            if (search.infeasible()) throw new AssertionError("false impossibility");
            System.out.println(mode + " paid=" + (clock.seen != null) + " state=" + root.state +
                    " result=" + (returned == null ? "null" : returned.result()) +
                    " stop=" + (stop == null ? search.terminalLimit() : stop.limit()) +
                    " work=" + budget.searchWork());
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("search memory " + budget.reservedBytes());
        if (clock.before) {
            if (clock.seen == null || returned != null || stop == null || stop.limit() != PlanningBudget.Limit.TIMEOUT)
                throw new AssertionError("unverified proposal crossed publication boundary");
            return;
        }
        if (clock.seen != null) check(clock.seen);
        if (stop != null || returned == null) throw new AssertionError("lost verified target-seed plan", stop);
        check(returned);
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 0) args = ("plain early cut plainold earlyold cutold " +
                "plainlift earlylift cutlift plainliftold earlyliftold cutliftold").split(" ");
        for (String mode : args) run(mode);
    }
}
