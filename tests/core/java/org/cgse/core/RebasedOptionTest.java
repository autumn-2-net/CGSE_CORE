// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** A repriced alternative can become fully executable when the target stock
 * is a real physical loan. Recheck scope and production before selecting it. */
public final class RebasedOptionTest {
    private static GraphRecipe<String> borrow(long n) {
        return new GraphRecipe<>("loan", "loan",
                List.of(new GraphRecipe.Slot<>("T",1), new GraphRecipe.Slot<>("X",1)), Map.of("T",1+n));
    }

    private static void run(String mode) throws Exception {
        boolean control = mode.equals("primary");
        boolean shorted = mode.equals("short");
        boolean fake = mode.equals("stock");
        boolean alias = mode.equals("foreign");
        boolean wrong = mode.equals("amount");
        boolean accept = !control && !shorted && !fake && !alias && !wrong;
        var budget = new PlanningBudget(0,1_000_000,64L << 20,() -> false,System::nanoTime);
        var source = new GraphRecipe<>("source","source",List.of(new GraphRecipe.Slot<>("Y",1)),Map.of("T",1L));
        var loan = borrow(wrong ? 2 : 1);
        var c = new GraphCompiler<>(List.of(source,loan));
        var stock = shorted ? Map.of("T",1L) : Map.of("T",1L,"X",1L);
        var p = new GraphPlan<>("T",1,false,new PlanStep.Batch("source",1),Map.of("source",source),
                source.inputs(),Map.of(),source.inputs(),PlanningStatus.refill(false),0,0);
        PlanVerifier.verify(p.fundedForVerification());
        p.markNetProductionVerified();
        var option = fake
                ? new GraphPlan<String>("T",1,false,new PlanStep.Sequence(List.of()),Map.of(),
                        Map.of("T",1L),Map.of(),Map.of("T",1L),PlanningStatus.refill(false),0,0)
                : new GraphPlan<>("T",wrong?2:1,false,new PlanStep.Batch("loan",1),Map.of("loan",alias ? borrow(1) : loan),
                        loan.inputs(),Map.of(),shorted ? loan.inputs() : Map.of("T",1L),PlanningStatus.refill(false),0,0);
        PlanVerifier.verify(option.fundedForVerification());
        if (!fake) option.markNetProductionVerified();
        var archive = control ? p : p.withAlternatives(List.of(option));
        GraphPlan<String> answer;
        try (var normal = NormalizedArchiveTest.open(c, archive, stock, Set.of(), budget)) {
            while (normal.busy()) {
                normal.step();
                var partial = normal.result();
                if (partial != null) {
                    if (partial.status().executable() && !accept) throw new AssertionError("Early promotion");
                    PlanVerifier.verify(partial.fundedForVerification());
                    for (var o : partial.alternatives()) PlanVerifier.verify(o.fundedForVerification());
                }
            }
            answer = normal.result();
        }
        System.out.println(mode + " spent=" + budget.nodes() + " result=" + answer.status() +
                " bill=" + answer.missing() + " options=" + answer.alternatives().stream().map(GraphPlan::status).toList());
        if (answer.status().executable()!=accept || !answer.missing().equals(accept ? Map.of() : Map.of("Y",1L)))
            throw new AssertionError("funded route not selected or invalid alternative promoted");
        if (answer.alternatives().stream().anyMatch(value -> value.status().executable()))
            throw new AssertionError("funded route hidden among alternatives");
        if (accept && (!answer.initial().equals(stock) || answer.recipes().get("loan") != loan ||
                !answer.patternTimesExact().containsKey("loan"))) throw new AssertionError("wrong binding");
        PlanVerifier.verify(answer.fundedForVerification());
        if (budget.reservedBytes()!=0) throw new AssertionError("rebase leak " + budget.reservedBytes());
    }

    // Sweep the actual charge curve. Before the new ledger is complete,
    // the old payment is the only admissible one. A *completed* ledger
    // must survive even an interruption in its option transfer.
    private static void rebaseCuts(boolean covered) {
        var costly = new GraphRecipe<>("costly", "costly", List.of(new GraphRecipe.Slot<>("X",2)), Map.of("T",1L));
        var loan = borrow(1);
        var c = new GraphCompiler<>(List.of(costly, loan));
        var stock = covered ? Map.of("T",1L, "X",1L) : Map.of("T",1L);
        var held = new GraphPlan<>("T",1,false,new PlanStep.Batch("costly",1),Map.of("costly",costly),
                costly.inputs(),Map.of(), Map.of("X",1L), PlanningStatus.refill(false),0,0);
        var next = new GraphPlan<>("T",1,false,new PlanStep.Batch("loan",1),Map.of("loan",loan),
                loan.inputs(),Map.of(),covered ? Map.of("T",1L) : loan.inputs(),PlanningStatus.refill(false),0,0);
        PlanVerifier.verify(held.fundedForVerification());
        PlanVerifier.verify(next.fundedForVerification());
        held.markNetProductionVerified();
        next.markNetProductionVerified();
        var archive = next.withAlternatives(List.of(held));
        long complete = -1;
        boolean early = false;
        for (long bytes = 1L << 16; ; ) {
            var b = new PlanningBudget(0, 65_536, bytes, () -> false, System::nanoTime);
            try (var normal = NormalizedArchiveTest.open(c, archive, stock, Set.of(), b)) {
                boolean stopped = false;
                try {
                    while (normal.busy()) normal.step();
                } catch (PlanningBudget.Exhausted ex) {
                    if (ex.limit() != PlanningStatus.Stop.MEMORY_LIMIT) throw ex;
                    stopped = true;
                }
                var answer = normal.result();
                if (answer == null) {
                    if (!stopped) throw new AssertionError("unreported ledger loss");
                    early = true;
                    answer = held;
                } else {
                    if (!answer.steps().equals(next.steps()) || answer.status().executable() != covered ||
                            !answer.missing().equals(covered ? Map.of() : Map.of("X",1L)))
                        throw new AssertionError("Incomplete rebase at " + bytes);
                }
                PlanVerifier.verify(answer.fundedForVerification());
            }
            if (b.reservedBytes() != 0 || b.peakBytes() > bytes) throw new AssertionError("Memory at " + bytes);
            if (complete < 0) { complete = b.peakBytes(); bytes = 1; }
            else if (++bytes > complete) break;
        }
        if (!early) throw new AssertionError("No interruption before publication");
        if (!covered) {
            var b = new PlanningBudget(0, 65_536, 65_536, () -> false, System::nanoTime);
            try (var book = NormalizedArchiveTest.open(c, archive, stock, Set.of(), b)) {
                while (book.busy() && book.result() == null) book.step();
                if (!book.busy()) throw new AssertionError("Expected a live second receipt");
                long pressure = 65_536 - b.reservedBytes();
                b.reserve(pressure);
                try {
                    while (book.busy()) book.step();
                    throw new AssertionError("Failed to interrupt the second receipt");
                } catch (PlanningBudget.Exhausted ex) {
                    if (ex.limit() != PlanningStatus.Stop.MEMORY_LIMIT ||
                            !book.result().missing().equals(Map.of("X",1L)))
                        throw new AssertionError("Lost the earlier improvement");
                    PlanVerifier.verify(book.result().fundedForVerification());
                } finally { b.release(pressure); }
            }
            if (b.reservedBytes() != 0) throw new AssertionError("Interrupted receipt leaked memory");
        }
    }

    public static void main(String[] args) throws Exception {
        rebaseCuts(true);
        rebaseCuts(false);
        for (String mode : args.length == 0 ? new String[]{"primary","short","stock","foreign","amount","valid"} : args)
            run(mode);
    }
}
