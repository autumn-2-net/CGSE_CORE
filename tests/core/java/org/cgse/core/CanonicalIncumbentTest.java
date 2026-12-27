// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** RefillPlanningSearch owns the primary before it spends on any archive. */
public final class CanonicalIncumbentTest {
    private static void set(Object object, String field, Object value) throws Exception {
        var f = object.getClass().getDeclaredField(field);
        f.setAccessible(true);
        f.set(object, value);
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static void enterCanonical(RefillPlanningSearch<String> owner,
            MissingMaterialExpansion<String> expansion, GraphPlan<String> verified) throws Exception {
        var f = expansion.getClass().getDeclaredField("phase");
        set(expansion, "phase", Enum.valueOf((Class)f.getType(), "DONE"));
        set(expansion, "result", verified);
        set(owner, "canonical", expansion);
    }

    private static GraphPlan<String> bill(GraphRecipe<String> recipe, Map<String, Long> gap) {
        var p = new GraphPlan<>("T", 1, false, new PlanStep.Batch(recipe.id(), 1), Map.of(recipe.id(), recipe),
                recipe.inputs(), Map.of(), gap, GraphPlan.Result.MISSING_INPUT, 0, 0);
        PlanVerifier.verify(p.fundedForVerification());
        p.markNetProductionVerified();
        return p;
    }

    private static void run(String mode) throws Exception {
        boolean paid = mode.startsWith("paid");
        boolean early = mode.endsWith("Early");
        int limit = switch(mode) {
            case "paidEarly" -> 639;
            case "paidArchive" -> 640;
            case "gapEarly" -> 832;
            case "gapArchive" -> 833;
            default -> 65536;
        };
        var stock = paid ? Map.of("T",1L, "X",1L) : Map.of("T",1L);
        var b = new PlanningBudget(0, 65536, limit, () -> false, System::nanoTime);
        var costly = new GraphRecipe<>("costly", "costly", List.of(new GraphRecipe.Slot<>("X",2)), Map.of("T",1L));
        var borrow = new GraphRecipe<>("loan", "loan",
                List.of(new GraphRecipe.Slot<>("X",1), new GraphRecipe.Slot<>("T",1)), Map.of("T",2L));
        var c = new GraphCompiler<>(List.of(costly,borrow));
        var held = bill(costly, Map.of("X", paid ? 1L : 2L));
        var main = bill(borrow, paid ? Map.of("T",1L) : borrow.inputs());
        var archive = paid ? main.withAlternatives(List.of(held)) : main;
        var expansion = new MissingMaterialExpansion<>(c,archive,stock,Set.of(),Set.of(),true,true,b);
        GraphPlan<String> answer;
        try (var owner = new RefillPlanningSearch<>(c,held,null,stock,Set.of(),Set.of(),true,false,b)) {
            enterCanonical(owner, expansion, archive);
            for (int i = 0; !owner.step(); i++) if (i > 10000) throw new AssertionError("loop");
            answer = owner.result();
        }
        System.out.println(mode + " result=" + answer.result() + " bill=" + answer.missing() +
                " recipes=" + answer.recipes().keySet() + " work=" + b.nodes() + " live=" + b.reservedBytes());
        if (b.reservedBytes()!=0) throw new AssertionError("leak");
        if (answer.steps() != (early ? held : main).steps() || answer.feasible() != (!early && paid) ||
                !answer.missing().equals(early ? held.missing() : paid ? Map.of() : Map.of("X",1L)))
            throw new AssertionError("old bill escaped or partial rebase published");
        PlanVerifier.verify(answer.fundedForVerification());
    }

    public static void main(String[] args) throws Exception {
        for (String arg: args.length == 0 ? new String[]{"paid","paidEarly","paidArchive","gap","gapEarly","gapArchive"} : args)
            run(arg);
    }
}
