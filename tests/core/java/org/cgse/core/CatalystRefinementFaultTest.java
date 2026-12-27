// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;

/** The public factory may fail while refining an already completed catalyst trial. */
public final class CatalystRefinementFaultTest {
    private static final class Fixture implements LongSupplier,
            Function<CatalystPolicy, GraphPlanningWork<String>> {
        final String mode;
        final PlanningBudget budget;
        final GraphCompiler<String> growth, parts;
        int calls;
        boolean fired, armed;
        Fixture(String name) {
            boolean next = name.endsWith("Next");
            mode = next ? name.substring(0, name.length() - 4) : name;
            growth = new GraphCompiler<>(List.of(new GraphRecipe<>("grow", "grow", List.of(
                    new GraphRecipe.Slot<>("C", 1), new GraphRecipe.Slot<>("R", 1)), Map.of("C", 2L))));
            parts = new GraphCompiler<>(List.of(new GraphRecipe<>("make", "make",
                    List.of(new GraphRecipe.Slot<>("raw", 1)), Map.of("G", 1L))));
            budget = new PlanningBudget(1000, 1000000, 1000000, 8192, 64L << 20, () -> false, this, next);
        }
        void fail() {
            fired = true;
            switch (mode) {
                case "cancel" -> throw new CompletionException(new CancellationException("trial cancelled"));
                case "fatal" -> throw new CompletionException(new AssertionError("trial fatal"));
                case "wrapped" -> throw new CompletionException(new IllegalStateException("factory"));
                case "arithmetic" -> throw new ArithmeticException("optional trial arithmetic");
                case "limit" -> throw new PlanningBudget.Exhausted(PlanningBudget.Limit.MEMORY_LIMIT);
                default -> throw new IllegalStateException("refinement callback");
            }
        }
        @Override public long getAsLong() {
            if (armed && !fired) fail();
            return 0;
        }
        @Override public GraphPlanningWork<String> apply(CatalystPolicy policy) {
            int at = switch(mode) {
                case "control" -> 100;
                case "early", "preview" -> 2;
                case "strong" -> 4;
                default -> 3;
            };
            if (++calls == at && !mode.equals("clock") && !mode.equals("early")) fail();
            var trial = mode.equals("preview") ?
                    new GraphPlanningWork<>(parts, "G", 2, Map.of(), false, true, budget).catalysts(policy) :
                    new GraphPlanningWork<>(growth, "C", 100, Map.of("C", 1L, "R", 105L),
                            true, true, budget).catalysts(policy);
            if (calls == at && mode.equals("clock") || calls == 1 && mode.equals("early")) armed = true;
            return trial;
        }
    }

    private static void run(String name) throws Exception {
        var f = new Fixture(name);
        var owner = new CatalystPlanningWork<>(new CatalystPolicy(16, 10), f.budget, f);
        try {
            GraphPlan<String> plan;
            if (f.mode.equals("scheduler")) {
                try (var scheduler = new PlanningScheduler(1, 4, 64, 1_000_000)) {
                    plan = scheduler.submit(owner, f.budget).get(20, TimeUnit.SECONDS);
                }
            } else {
                while (!owner.step()) {}
                plan = owner.result();
            }
            if (Set.of("early","fatal","cancel").contains(f.mode)) throw new AssertionError("masked " + f.mode);
            if (f.fired == f.mode.equals("control")) throw new AssertionError("trigger " + f.mode);
            if (plan != owner.limited(new PlanningBudget.Exhausted(PlanningBudget.Limit.TIMEOUT)))
                throw new AssertionError("terminal result changed");
            if (f.mode.equals("preview")) {
                if (plan.feasible() || !plan.missing().equals(Map.of("raw",2L)) || plan.amount() != 2)
                    throw new AssertionError("lost preview " + plan.result());
                PlanVerifier.verify(plan.fundedForVerification());
                return;
            }
            long expected = Set.of("control","strong").contains(f.mode) ? 6 : 1;
            if (!plan.feasible() || !Objects.equals(plan.seeds().get("C"), expected) ||
                    !plan.patternTimes().equals(Map.of("grow",99L + expected)) || !plan.missingExact().isEmpty() ||
                    f.fired && plan.result() != GraphPlan.Result.FEASIBLE_NOT_PROVEN_OPTIMAL)
                throw new AssertionError("lost paid trial " + plan.result() + " " + plan.seeds());
            PlanVerifier.verify(plan);
        } catch (CancellationException ex) {
            if (!f.mode.equals("cancel") || !f.fired) throw ex;
        } catch (IllegalStateException ex) {
            if (!f.mode.equals("early") || !f.fired || !"refinement callback".equals(ex.getMessage())) throw ex;
        } catch (AssertionError fatal) {
            if (!f.mode.equals("fatal") || !f.fired || !"trial fatal".equals(fatal.getMessage())) throw fatal;
        } finally {
            owner.close();
            if (f.budget.reservedBytes() != 0) throw new AssertionError("retained " + f.budget.reservedBytes());
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 0) args = new String[]{"control", "controlNext", "factory", "factoryNext",
                "strong", "strongNext", "arithmetic", "clock", "scheduler", "wrapped", "preview",
                "limit", "early", "cancel", "fatal"};
        for (String name : args) run(name);
    }
}
