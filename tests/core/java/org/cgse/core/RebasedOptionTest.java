// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** A repriced alternative can become fully executable when the target stock
 * is a real physical loan. Recheck scope and production before selecting it. */
public final class RebasedOptionTest {
    private static void set(Object owner, String name, Object value) throws ReflectiveOperationException {
        var f = owner.getClass().getDeclaredField(name); f.setAccessible(true); f.set(owner, value);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void complete(MissingMaterialExpansion<String> work, GraphPlan<String> archive) throws Exception {
        var f = work.getClass().getDeclaredField("phase");
        set(work,"phase",Enum.valueOf((Class) f.getType(),"DONE"));
        set(work,"result",archive);
    }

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
        boolean boundary = mode.equals("boundary");
        boolean accept = !control && !shorted && !fake && !alias && !wrong;
        var budget = new PlanningBudget(0,1_000_000,64L << 20,() -> false,System::nanoTime);
        var source = new GraphRecipe<>("source","source",List.of(new GraphRecipe.Slot<>("Y",1)),Map.of("T",1L));
        var loan = borrow(wrong ? 2 : 1);
        var c = new GraphCompiler<>(List.of(source,loan));
        var stock = shorted ? Map.of("T",1L) : Map.of("T",1L,"X",1L);
        var p = new GraphPlan<>("T",1,false,new PlanStep.Batch("source",1),Map.of("source",source),
                source.inputs(),Map.of(),source.inputs(),GraphPlan.Result.MISSING_INPUT,0,0);
        PlanVerifier.verify(p.fundedForVerification());
        p.markNetProductionVerified();
        var option = fake
                ? new GraphPlan<String>("T",1,false,new PlanStep.Sequence(List.of()),Map.of(),
                        Map.of("T",1L),Map.of(),Map.of("T",1L),GraphPlan.Result.MISSING_INPUT,0,0)
                : new GraphPlan<>("T",wrong?2:1,false,new PlanStep.Batch("loan",1),Map.of("loan",alias ? borrow(1) : loan),
                        loan.inputs(),Map.of(),shorted ? loan.inputs() : Map.of("T",1L),GraphPlan.Result.MISSING_INPUT,0,0);
        PlanVerifier.verify(option.fundedForVerification());
        if (!fake) option.markNetProductionVerified();
        var archive = control ? p : p.withAlternatives(List.of(option));
        var expansion = new MissingMaterialExpansion<>(c,archive,stock,Set.of(),Set.of(),true,true,budget);
        complete(expansion,archive);
        GraphPlan<String> answer;
        if (boundary) {
            try (var owner = new RefillPlanningSearch<>(c,p,null,stock,Set.of(),Set.of(),true,false,budget)) {
                set(owner,"canonical",expansion);
                while (!owner.step()) {}
                answer = owner.result();
            }
        } else {
            var owner = new GraphPlanningWork<>(c,"T",1,stock,false,true,budget);
            try {
                set(owner,"missingExpansion",expansion);
                set(owner,"missingExpansionRequiresDeficits",true);
                set(owner,"phase",21);
                while (!owner.step()) {}
                answer = owner.result();
            } finally { owner.close(); }
        }
        System.out.println(mode + " spent=" + budget.nodes() + " result=" + answer.result() +
                " bill=" + answer.missing() + " options=" + answer.alternatives().stream().map(GraphPlan::result).toList());
        if (answer.feasible()!=accept || !answer.missing().equals(accept ? Map.of() : Map.of("Y",1L)))
            throw new AssertionError("funded route not selected or invalid alternative promoted");
        if (answer.alternatives().stream().anyMatch(GraphPlan::feasible))
            throw new AssertionError("funded route hidden among alternatives");
        if (accept && (!answer.initial().equals(stock) || answer.recipes().get("loan") != loan ||
                !answer.patternTimesExact().containsKey("loan"))) throw new AssertionError("wrong binding");
        PlanVerifier.verify(answer.fundedForVerification());
        if (budget.reservedBytes()!=0) throw new AssertionError("rebase leak " + budget.reservedBytes());
    }

    public static void main(String[] args) throws Exception {
        for (String mode : args.length == 0 ? new String[]{"primary","short","stock","foreign","amount","valid","boundary"} : args)
            run(mode);
    }
}
