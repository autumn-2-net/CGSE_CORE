// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.LongSupplier;

/** Interrupt the true request owner's optional quantity probes. No search result is manufactured. */
public final class RequestProbeReceiptTest {
    static final PlanningBudget.Exhausted STOP = new PlanningBudget.Exhausted(PlanningBudget.Limit.SEARCH_LIMIT);
    static class Clock implements LongSupplier {
        final String test;
        RequestPlanningWork<String> req;
        boolean fired;
        Clock(String test) { this.test=test; }
        public long getAsLong() {
            if (!fired && req!=null && !test.equals("control")) {
                // The public getter intentionally hides provisional results.
                // Inject at the actual handoff, before the next quantity probe.
                GraphPlan<?> selected;
                try {
                    var field = RequestPlanningWork.class.getDeclaredField("selected");
                    field.setAccessible(true);
                    selected = (GraphPlan<?>) field.get(req);
                } catch (ReflectiveOperationException e) { throw new AssertionError(e); }
                if (selected!=null && selected.feasible()==test.contains("paid") && StackWalker.getInstance().walk(
                        frames -> frames.anyMatch(f -> f.getClassName().equals(RequestPlanningWork.class.getName()) &&
                                (f.getMethodName().equals("advancePrimary") || f.getMethodName().equals("advanceFallback"))))) {
                    fired=true;
                    if (test.endsWith("Cancel")) throw new CancellationException("explicit probe cancellation");
                    if (test.endsWith("Limit")) throw STOP;
                    if (test.endsWith("Wrapped")) throw new CompletionException(new IllegalStateException("optional probe"));
                    if (test.endsWith("Fatal")) throw new AssertionError("fatal optional probe");
                    throw new IllegalStateException("optional probe");
                }
            }
            return 1L;
        }
    }

    @SuppressWarnings("unchecked")
    private static PlanningScheduler.Work<GraphPlan<String>> child(RequestPlanningWork<String> request) {
        try {
            var f=RequestPlanningWork.class.getDeclaredField("current");
            f.setAccessible(true);
            return (PlanningScheduler.Work<GraphPlan<String>>)f.get(request);
        } catch (ReflectiveOperationException fault) { throw new AssertionError(fault); }
    }

    private static void certificate(boolean next,boolean bounded) throws Exception {
        var grow = new GraphRecipe<>("grow","grow",List.of(new GraphRecipe.Slot<>("C",1),
                new GraphRecipe.Slot<>("R",1)),Map.of("C",2L));
        var b=new PlanningBudget(0,1_000_000,1_000_000,8192,64L<<20,()->false,System::nanoTime,next);
        var owner=new RequestPlanningWork<>(new GraphCompiler<>(List.of(grow)), "C",100,Map.of("C",1L,"R",100L),
                Set.of(),null,true,false,"REPORT_MISSING_ITEMS",CatalystPolicy.MINIMAL,false,bounded,b,()->false,r->{});
        // One parent slice creates the real child. Drain only the child and
        // request the same public limited handoff a slice boundary would use.
        class Boundary implements PlanningScheduler.Work<GraphPlan<String>> {
            PlanningScheduler.Work<GraphPlan<String>> current;
            GraphPlan<String> paid, answer;
            public boolean advance(PlanningScheduler.Slice slice) {
                if (current==null) {
                    if (owner.advance(slice)) throw new AssertionError("no initial slice boundary");
                    current=child(owner);
                    return false;
                }
                if (!current.advance(slice)) return false;
                paid=current.result();
                answer=owner.limited(STOP);
                return true;
            }
            public GraphPlan<String> result() { return answer; }
            public void close() { owner.close(); }
        }
        var run=new Boundary();
        try (var scheduler=new PlanningScheduler(1,2,1,1000000)) {
            var plan=scheduler.submit(run,b).get(12,TimeUnit.SECONDS);
            System.out.println("child="+run.paid.result()+" "+run.paid.seedOptimality()+" request="+
                    plan.result()+" "+plan.seedOptimality()+" notes="+b.diagnostics());
            PlanVerifier.verify(plan);
            if (!plan.feasible() || plan.amount()!=100) throw new AssertionError("full witness lost");
            if (bounded) {
                if (plan.seedOptimality()!=null || plan.result()!=GraphPlan.Result.FEASIBLE_NOT_PROVEN_OPTIMAL)
                    throw new AssertionError("restricted result promoted");
            } else if (run.paid.seedOptimality()==null || !run.paid.seedOptimality().equals(plan.seedOptimality()) ||
                    run.paid.result()!=plan.result() || b.diagnostics().contains("craft_less@"))
                throw new AssertionError("full paid proof missing or reported as a quantity reduction");
        }
        if (b.reservedBytes()!=0) throw new AssertionError("certificate leak");
    }

    private static void scenario(String test) throws Exception {
        var clock=new Clock(test);
        var b=new PlanningBudget(1,1_000_000,1_000_000,8192,64L<<20,()->false,clock,true);
        var p=new GraphRecipe<>("P","P",List.of(new GraphRecipe.Slot<>("R",1)),Map.of("T",1L));
        boolean fallback=test.startsWith("dag");
        var owner=new RequestPlanningWork<>(new GraphCompiler<>(List.of(p)), "T",10,Map.of("R",3L),Set.of(),null,
                false,true,"REPORT_MISSING_ITEMS",CatalystPolicy.MINIMAL,fallback,false,b,()->false,r->{});
        clock.req=owner;
        try {
            GraphPlan<String> plan;
            if (fallback) plan=owner.limited(STOP);
            else try (var scheduler=new PlanningScheduler(1,2,32,1_000_000)) {
                plan=scheduler.submit(owner,b).get(12,TimeUnit.SECONDS);
            }
            System.out.println(test+" fired="+clock.fired+" fallback="+owner.fallbackMode()+" result="+plan.result()+
                    " amount="+plan.amount()+" bill="+plan.missingExact()+" attempts="+owner.attempts());
            if (!clock.fired && !test.equals("control")) throw new AssertionError("probe not reached");
            if (test.endsWith("Cancel") || test.endsWith("Fatal")) throw new AssertionError("interruption hidden");
            if (plan.feasible()) {
                if (plan.amount()<1 || plan.amount()>3 || test.equals("control") && plan.amount()!=3)
                    throw new AssertionError("invalid reduced amount");
                PlanVerifier.verify(plan);
            } else {
                if (test.contains("paid") || plan.amount()!=10 || !plan.missingExact().equals(Map.of("R", BigInteger.valueOf(7))))
                    throw new AssertionError("lost full verified preview");
                PlanVerifier.verify(plan.fundedForVerification());
            }
        } catch (Throwable failed) {
            Throwable t=failed;
            while ((t instanceof CompletionException || t instanceof ExecutionException) && t.getCause()!=null) t=t.getCause();
            if (clock.fired && test.endsWith("Cancel") && t instanceof CancellationException) return;
            if (clock.fired && test.endsWith("Fatal") && t instanceof AssertionError && t.getMessage().equals("fatal optional probe")) return;
            throw failed;
        } finally {
            owner.close();
            if (b.reservedBytes()!=0) throw new AssertionError("probe leak "+b.reservedBytes());
        }
    }
    public static void main(String[] args) throws Exception {
        if (args.length == 0) args = ("proof proofNext proofBounded proofBoundedNext control bill paid dagbill dagpaid paidWrapped " +
                "dagpaidWrapped paidLimit dagpaidLimit paidCancel dagpaidCancel paidFatal dagpaidFatal").split(" ");
        for (String id : args) {
            if (id.startsWith("proof")) certificate(id.endsWith("Next"),id.contains("Bounded"));
            else scenario(id);
        }
    }
}
