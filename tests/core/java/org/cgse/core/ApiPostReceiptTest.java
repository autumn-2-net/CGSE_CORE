// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.function.LongSupplier;

/** Uses only public API. A one-shot fault after an ACCEPTED source candidate.
 * No private fields, scheduler fixture or synthetic work object. */
@SuppressWarnings("deprecation")
public final class ApiPostReceiptTest {
    static final class Probe extends IllegalStateException { Probe() { super("post-receipt"); } }
    static final class Clock implements LongSupplier {
        final String mode;
        PlanningBudget budget;
        boolean fired;
        Clock(String mode) { this.mode=mode; }
        @Override public long getAsLong() {
            if (budget!=null && !fired &&
                    (mode.startsWith("before") || budget.diagnostics().contains("outcome=ACCEPTED; origin=SOURCE_GRAPH")
                    && (!budget.nextEnabled() || budget.candidates().firstVerifiedElapsedNanos()>=0))) {
                fired=true;
                if (mode.startsWith("control")) return 1;
                if (mode.startsWith("deadline")) return 2_000_000;
                if (mode.startsWith("cancel")) throw new CompletionException(new CancellationException("order-cancel"));
                if (mode.startsWith("fatal")) throw new CompletionException(new AssertionError("order-fatal"));
                if (mode.startsWith("limit")) throw new CompletionException(new PlanningBudget.Exhausted(PlanningBudget.Limit.SEARCH_LIMIT));
                if (mode.startsWith("wrapped")) throw new CompletionException(new Probe());
                throw new Probe();
            }
            return 1;
        }
    }

    static GraphRecipe<String> row(String id, String input, String output) {
        return new GraphRecipe<>(id,id,List.of(new GraphRecipe.Slot<>(input,1)),Map.of(output,1L));
    }
    static CapturedCatalog.Entry<String> entry(String id, String input, String output) {
        var item=new CapturedRecipe.Candidate<>(new CapturedRecipe.Amount<>(input,1),null,false);
        var slot=new CapturedRecipe.Input<>(1,List.of(item));
        var recipe=new CapturedRecipe<>(List.of(slot),List.of(new CapturedRecipe.Amount<>(output,1)),false,false);
        return new CapturedCatalog.Entry<>(id,id,recipe);
    }

    static void test(String mode) {
        var clock=new Clock(mode);
        var b=new PlanningBudget(1,1_000_000,1_000_000,8192,64L<<20,()->false,clock,mode.endsWith("Next"));
        clock.budget=b;
        var stock=Map.of("ore",1L);
        var compiler=new GraphCompiler<>(List.of(row("a","ore","mid"),row("b","mid","goal")));
        boolean captured=mode.contains("Captured"),dag=mode.contains("Dag");
        try {
            GraphPlan<String> plan;
            if (captured) {
                var catalog=new CapturedCatalog<>(List.of(entry("a","ore","mid"),entry("b","mid","goal")));
                plan=catalog.plan("goal",1,stock,false,true,b).plan();
            } else if (dag) {
                plan=GraphFallback.plan(compiler,"goal",1,stock,Set.of(),Map.of(),false,true,b);
            } else {
                plan=new GraphPlanner<>(compiler).plan("goal",1,stock,false,true,b);
            }
            if (!clock.fired) throw new AssertionError("did not encounter paid receipt");
            if (mode.startsWith("before") || mode.startsWith("fatal") || mode.startsWith("cancel"))
                throw new AssertionError("non-secondary failure was lost");
            if (!plan.feasible() || !plan.target().equals("goal") || plan.amount()!=1 ||
                    !plan.initialExact().equals(Map.of("ore",BigInteger.ONE)) ||
                    !plan.missingExact().isEmpty() || !plan.seeds().isEmpty())
                throw new AssertionError("wrong physical receipt "+plan.result());
            if (!captured && !plan.patternTimesExact().equals(Map.of("a",BigInteger.ONE,"b",BigInteger.ONE)))
                throw new AssertionError("wrong physical count");
            if (dag && plan.result()!=GraphPlan.Result.FEASIBLE_NOT_PROVEN_OPTIMAL)
                throw new AssertionError("acyclic proof escaped");
            PlanVerifier.verify(plan);
        } catch (RuntimeException | AssertionError error) {
            Throwable cause=error;
            while (cause instanceof CompletionException && cause.getCause()!=null) cause=cause.getCause();
            if (!clock.fired) throw error;
            if (mode.startsWith("before") && cause instanceof Probe) return;
            if (mode.startsWith("cancel") && cause instanceof CancellationException && "order-cancel".equals(cause.getMessage())) return;
            if (mode.startsWith("fatal") && cause instanceof AssertionError && "order-fatal".equals(cause.getMessage())) return;
            throw error;
        } finally {
            if (b.reservedBytes()!=0 || compiler.cacheMetrics().activeSearches()!=0)
                throw new AssertionError("leaked ownership");
        }
    }

    public static void main(String[] args) {
        for (var mode:args.length==0?"control deadline before cancel fatal fault wrapped limit faultNext controlCaptured faultCaptured limitCaptured controlDag faultDag".split(" "):args) test(mode);
    }
}
