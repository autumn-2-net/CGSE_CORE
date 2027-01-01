// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.function.LongSupplier;

import static org.cgse.core.CapturedRecipe.*;

/** Direct CapturedCatalog.plan calls. Observe only public production diagnostics. */
public final class ApiSymbolicReceiptTest {
    static final class Probe extends IllegalStateException { Probe() { super("after-symbolic-check"); } }
    static final class Clock implements LongSupplier {
        final String mode;
        PlanningBudget budget;
        int calls;
        boolean fired;
        Clock(String mode) { this.mode=mode; }
        @Override public long getAsLong() {
            String event = mode.endsWith("Saved") ? "retained verified preview" : "verified; mode=FULL; result=";
            if (budget!=null && !fired && budget.diagnostics().contains(event) &&
                    ++calls==(mode.contains("Row") ? 2 : 1)) {
                fired=true;
                if (mode.startsWith("control")) return 1;
                if (mode.startsWith("deadline")) return 2_000_000;
                if (mode.startsWith("cancel")) throw new CompletionException(new CancellationException("order-cancel"));
                if (mode.startsWith("fatal")) throw new CompletionException(new AssertionError("order-fatal"));
                if (mode.startsWith("limit")) throw new CompletionException(new PlanningBudget.Exhausted(PlanningStatus.Stop.SEARCH_LIMIT));
                throw new Probe();
            }
            return 1;
        }
    }
    static Input<String> slot(String... keys) {
        return new Input<>(1,Arrays.stream(keys).map(k -> new Candidate<>(new Amount<>(k,1),null,false)).toList());
    }
    @SafeVarargs
    static CapturedCatalog.Entry<String> row(String id, Input<String>... inputs) {
        return new CapturedCatalog.Entry<>(id,id,new CapturedRecipe<>(List.of(inputs),List.of(new Amount<>("T",1)),false,false));
    }
    static void test(String mode) {
        var clock=new Clock(mode);
        var budget=new PlanningBudget(1,4_000_000,4_000_000,8192,64L<<20,()->false,clock);
        clock.budget=budget;
        boolean saved=mode.endsWith("Saved"), bill=mode.endsWith("Bill");
        var reusable=new Input<>(1,List.of(new Candidate<>(new Amount<>("D",1),null,true,false)));
        boolean direct=mode.endsWith("Direct");
        long amount=saved ? 2L : 1L;
        var catalog=new CapturedCatalog<>(saved ? AnytimeCaptureChecks.linkedTurnover() : direct ? List.of(row("P",slot("A","B"),reusable),row("Q",slot("Z","Y"))) :
                List.of(row("P",slot("A","B"))));
        Map<String,Long> stock=saved ? AnytimeCaptureChecks.linkedStock() : direct ? Map.of("A",1L,"D",1L) : bill ? Map.of() : Map.of("B",1L);
        try {
            var answer=catalog.plan("T",amount,stock,false,true,budget);
            if (!clock.fired) throw new AssertionError("did not pass requested boundary");
            if (mode.startsWith("fatal") || mode.startsWith("cancel")) throw new AssertionError("dropped interruption");
            var plan=answer.plan();
            if (answer.coverage().complete() || !plan.target().equals("T") || plan.amount()!=amount ||
                    !plan.initialExact().equals(PlanVerifier.initialExact(plan.steps(),plan.recipes(),"T",amount,plan.seeds())))
                throw new AssertionError("scope or physical replay mismatch "+plan.status());
            if (plan.status().executable()) {
                if (bill || direct && !plan.initial().equals(stock) || saved && !plan.patternTimes().equals(Map.of("P#0", 1L, "feed#0", 1L)) ||
                        !direct && !saved && !plan.initialExact().equals(Map.of("B",BigInteger.ONE))) throw new AssertionError("incorrect stock");
                PlanVerifier.verify(plan);
            } else {
                PlanVerifier.verify(plan.fundedForVerification());
                boolean complete=bill && mode.startsWith("control");
                if (complete ? plan.status().plan() != PlanningStatus.Plan.REFILL ||
                        !new GraphPlan.RefillOptimality(true,true).equals(plan.refillOptimality()) :
                        !plan.status().conditionalPreview()) throw new AssertionError("incorrect proof scope "+plan.status());
                if (plan.missingExact().isEmpty() || saved && !(plan.missing().equals(Map.of("Z",1L)) ||
                        plan.missing().equals(Map.of("Y",1L))) ||
                        !bill && !saved || bill && !(plan.missingExact().equals(Map.of("A",BigInteger.ONE)) ||
                    plan.missingExact().equals(Map.of("B",BigInteger.ONE)))) throw new AssertionError("lost paid witness "+plan.status());
            }
        } catch (RuntimeException | AssertionError error) {
            Throwable cause=error;
            while (cause instanceof CompletionException && cause.getCause()!=null) cause=cause.getCause();
            if (!clock.fired) throw error;
            if (mode.startsWith("cancel") && cause instanceof CancellationException && "order-cancel".equals(cause.getMessage())) return;
            if (mode.startsWith("fatal") && cause instanceof AssertionError && "order-fatal".equals(cause.getMessage())) return;
            throw error;
        } finally {
            if (budget.reservedBytes()!=0) throw new AssertionError("leaked ownership");
        }
    }

    public static void main(String[] args) {
        for (var mode:args.length==0?"control controlDirect faultDirect deadlineDirect controlBill controlSaved deadline deadlineBill deadlineSaved cancel fatal fault faultRow faultBill faultRowBill limitBill faultSaved".split(" "):args) test(mode);
    }
}
