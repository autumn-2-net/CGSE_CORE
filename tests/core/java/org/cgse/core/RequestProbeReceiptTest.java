// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.LongSupplier;

/** Interrupt the true request owner's optional quantity probes. No search result is manufactured. */
public final class RequestProbeReceiptTest {
    static final PlanningBudget.Exhausted STOP = new PlanningBudget.Exhausted(PlanningStatus.Stop.SEARCH_LIMIT);
    static class Clock implements LongSupplier {
        final String test;
        RequestPlanningWork<String> req;
        boolean fired;
        Clock(String test) { this.test=test; }
        public long getAsLong() {
            if (!fired && req!=null && !test.equals("control")) {
                // The public getter intentionally hides provisional results.
                // Inject at the actual handoff, before the next quantity probe.
                var selected = req.updates().latest().plan();
                  if (selected != null && selected.status().executable() == test.contains("paid")) {
                      fired=true;
                      if (!selected.status().executable() && (selected.amount()!=10 ||
                              !selected.missingExact().equals(Map.of("R", BigInteger.valueOf(7)))))
                          throw new AssertionError("incorrect provisional shortfall");
                      PlanVerifier.verify(selected.status().executable() ? selected : selected.fundedForVerification());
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

    private static void certificate(boolean bounded) throws Exception {
        var grow = new GraphRecipe<>("grow","grow",List.of(new GraphRecipe.Slot<>("C",1),
                new GraphRecipe.Slot<>("R",1)),Map.of("C",2L));
        var b=new PlanningBudget(0,1_000_000,1_000_000,8192,64L<<20,()->false,System::nanoTime);
        // Stop after the request publishes a certificate and before it reports
        // the completed attempt. A restricted receipt must not gain proof scope.
        class Boundary implements java.util.function.BooleanSupplier {
              RequestPlanningWork<String> request;
              GraphPlan<String> paid;

              public boolean getAsBoolean() {
                  if (request == null || paid != null || request.attempts().primary() != null) return false;
                  var p = request.latest().plan();
                  if (p == null || !p.status().executable() || p.amount() != 100) return false;
                  if (!bounded && (p.seedOptimality() == null || !p.seedOptimality().quantitiesParetoProven())) return false;
                  paid = p;
                  throw STOP;
              }
          }
          var run = new Boundary();
          b.enableMetrics();
        var owner = new RequestPlanningWork<>(new GraphCompiler<>(List.of(grow)), "C",100,Map.of("C",1L,"R",100L),
                  Set.of(),null,true,false,"REPORT_MISSING_ITEMS",CatalystPolicy.MINIMAL,false,bounded,b,run,r->{});
          run.request = owner;
        try (var scheduler=new PlanningScheduler(1,2,1,1000000)) {
              var plan=scheduler.submit(owner,b).get(10,TimeUnit.SECONDS);
              if (run.paid == null) throw new AssertionError("boundary missed");
              if (owner.attempts().primary().status().stop() != PlanningStatus.Stop.SEARCH_LIMIT)
                  throw new AssertionError("limit arrived after the handoff");
              PlanVerifier.verifyRuntimeInventory(plan);
              PlanVerifier.verify(plan);
            if (!plan.status().executable() || plan.amount()!=100) throw new AssertionError("full witness lost");
            if (bounded) {
                if (plan.seedOptimality()!=null || plan.status().plan() != PlanningStatus.Plan.FUNDED)
                    throw new AssertionError("restricted result promoted");
            } else if (run.paid.seedOptimality()==null || !run.paid.seedOptimality().equals(plan.seedOptimality()) ||
                    !run.paid.status().withRun(PlanningStatus.Stop.SEARCH_LIMIT).equals(plan.status()) || owner.attempts().primary().status().plan() != PlanningStatus.Plan.FUNDED)
                throw new AssertionError("full paid proof missing or reported as a quantity reduction");
        }
        if (b.reservedBytes()!=0) throw new AssertionError("certificate leak");
    }

    private static void scenario(String test) throws Exception {
        var clock=new Clock(test);
        var b=new PlanningBudget(1,1_000_000,1_000_000,8192,64L<<20,()->false,clock);
        b.enableMetrics();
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
            System.out.println(test+" fired="+clock.fired+" fallback="+owner.fallbackMode()+" result="+plan.status()+
                    " amount="+plan.amount()+" bill="+plan.missingExact()+" attempts="+owner.attempts());
            if (!clock.fired && !test.equals("control")) throw new AssertionError("probe not reached");
            if (test.endsWith("Cancel") || test.endsWith("Fatal")) throw new AssertionError("interruption hidden");
            if (plan.status().executable()) {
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
        if (args.length == 0) args = ("proof proofBounded control bill paid dagbill billLimit dagbillLimit dagpaid paidWrapped " +
                "dagpaidWrapped paidLimit dagpaidLimit paidCancel dagpaidCancel paidFatal dagpaidFatal").split(" ");
        for (String id : args) {
            if (id.startsWith("proof")) certificate(id.contains("Bounded"));
            else scenario(id);
        }
    }
}
