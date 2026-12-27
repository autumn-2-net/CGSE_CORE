// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.CancellationException;

/** Read a real, newly committed publication prefix before checking its remaining alternatives. */
public final class CatalystArchiveCutTest {
    private static final List<GraphRecipe<String>> RING = List.of(
            new GraphRecipe<>("make","make",List.of(new GraphRecipe.Slot<>("A",1),
                    new GraphRecipe.Slot<>("feed",1)),Map.of("B",1L)),
            new GraphRecipe<>("return","return",List.of(new GraphRecipe.Slot<>("B",1)),Map.of("A",2L)),
            new GraphRecipe<>("finish","finish",List.of(new GraphRecipe.Slot<>("A",10)),Map.of("G",1L)),
            new GraphRecipe<>("fuel","fuel",List.of(new GraphRecipe.Slot<>("ore",1)),Map.of("feed",2L)));
    private static final GraphRecipe<String> X=new GraphRecipe<>("direct","direct",
            List.of(new GraphRecipe.Slot<>("X",1)),Map.of("G",1L));

    private static Object read(Object owner,String name) throws ReflectiveOperationException {
        var f=owner.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(owner);
    }

    private static void replay(GraphPlan<String> plan) {
        if (!plan.target().equals("G") || plan.amount()!=1 || plan.feasible() ||
                !plan.initialExact().equals(plan.missingExact()) || plan.missingExact().containsKey("G"))
            throw new AssertionError("incorrect bill "+plan.missingExact());
        for (var recipe : plan.recipes().values())
            if (!RING.contains(recipe) && !X.equals(recipe)) throw new AssertionError("foreign binding");
        PlanVerifier.verify(plan.fundedForVerification());
    }

    @SuppressWarnings("unchecked")
    private static void test(String mode) throws Exception {
        boolean next=mode.endsWith("Next"),before=mode.startsWith("before"),same=mode.startsWith("same");
        boolean cancel=mode.startsWith("cancel"),whole=mode.startsWith("whole");
        var b=new PlanningBudget(0,1_000_000,1_000_000,8192,64L<<20,()->false,System::nanoTime,next);
        var owner=new CatalystPlanningWork<String>(new CatalystPolicy(16,10),b,policy->{
            // Both public-factory views use empty stock and the same order. The controlled
            // split imports no negative proof. The 'same' control repeats the identical ring.
            var rows=same || policy.maxExtraCopies()==0?RING:List.of(X);
            var compiler=new GraphCompiler<>(rows);
            return new GraphPlanningWork<>(compiler,"G",1,Map.of(),false,true,b).catalysts(policy);
        });
        try {
            boolean reached=false;
            while (!owner.step()) {
                var pub=(RefillPublication<String>)read(owner,"publication");
                if (pub==null) continue;
                var prefix=pub.result();
                var paid=(GraphPlan<String>)read(owner,"preview");
                if ((before || same) != prefix.alternatives().isEmpty()) continue;
                reached=true;
                System.out.println(mode+" selected="+paid.missingExact()+"/"+paid.alternatives().size()+
                        " prefix="+prefix.missingExact()+"/"+prefix.alternatives().size());
                if (cancel) b.cancel();
                GraphPlan<String> answer;
                if (whole) {
                    while (!owner.step()) {}
                    answer=owner.result();
                } else answer=owner.limited(new PlanningBudget.Exhausted(PlanningBudget.Limit.SEARCH_LIMIT));
                if (cancel) throw new AssertionError("cancellation lost");
                System.out.println("retained="+answer.missingExact()+" options="+answer.alternatives().stream()
                        .map(GraphPlan::missingExact).toList());
                replay(answer);
                for (var option:answer.alternatives()) replay(option);
                if (before && !answer.alternatives().isEmpty()) throw new AssertionError("unfinished comparison published");
                if (same && (paid.alternatives().size()!=2 || answer.alternatives().size()!=2))
                    throw new AssertionError("earlier approved alternatives lost");
                if (!before && !same) {
                    if (!PlanRetention.sameWitness(prefix,answer)) throw new AssertionError("primary changed");
                    if (whole) {
                        // A third independent solve rebuilds the ring's word. Require
                        // the complete physical archive, not Java identity across trials.
                        var one=java.math.BigInteger.ONE;
                        var four=java.math.BigInteger.valueOf(4);
                        var expected=Set.of(Map.of("B",java.math.BigInteger.valueOf(5)),
                                Map.of("B",four,"ore",one),Map.of("B",one,"ore",four));
                        var actual=answer.alternatives().stream().map(GraphPlan::missingExact).toList();
                        if (actual.size()!=expected.size() || !new HashSet<>(actual).equals(expected))
                            throw new AssertionError("wrong final archive "+actual);
                    }
                    for (var seen:prefix.alternatives())
                        if (answer.alternatives().stream().noneMatch(p->whole ?
                                seen.missingExact().equals(p.missingExact()) && seen.initialExact().equals(p.initialExact()) &&
                                seen.seeds().equals(p.seeds()) && seen.patternTimesExact().equals(p.patternTimesExact()) &&
                                seen.recipes().equals(p.recipes()) : PlanRetention.sameWitness(seen,p)))
                            throw new AssertionError("committed alternative lost "+seen.missingExact());
                }
                break;
            }
            if (!reached) throw new AssertionError("no archive boundary "+b.diagnostics());
        } catch (CancellationException stop) {
            if (!cancel) throw stop;
        } finally {
            owner.close();
            if (b.reservedBytes()!=0) throw new AssertionError("retained "+b.reservedBytes());
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 0) args = ("cut cutNext whole wholeNext before beforeNext same sameNext cancel").split(" ");
        for (String mode:args) test(mode);
    }
}
