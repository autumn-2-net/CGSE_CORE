// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;
import java.util.*;

/** White-box tests of the two negative signals. Test every intermediate
 * transition of CountSupplySearch as an interruption can publish blocked. */
public final class StockBarrierTest {
    private static PlanningBudget budget() {
        return new PlanningBudget(0, 2_000_000, 2_000_000, 0, 64L << 20, () -> false, System::nanoTime, true);
    }
    private static GraphRecipe<String> arc(String id, String from, long a, String to, long b) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(from,a)),Map.of(to,b));
    }
    private static GraphRecipe<String> card(String id, String key) {
        return new GraphRecipe<>(id,id,List.of(new GraphRecipe.Slot<>("ore",1,0),new GraphRecipe.Slot<>(key,1,1,true)),
                Map.of("T",1L));
    }
    private static void check(boolean ok, String label) {
        if (!ok) throw new AssertionError(label);
    }
    private static void scan(String tag, GraphCompiler<String> c, Map<String,Long> held,
                             Set<String> external, Set<String> excluded, boolean force, boolean expected) {
        var b = budget();
        try (var m = new MissingStockAnalysis<>(c,"T",held,external,Set.of(),excluded,force,b)) {
            while (!m.step()) {}
            check(m.blocked() == expected,tag+" incorrect startup closure");
        }
        check(b.reservedBytes()==0,tag+" leak");
    }
    private static void indexes() {
        var source = arc("in","R",1,"P",1);
        var out = new GraphRecipe<>("out","out",List.of(new GraphRecipe.Slot<>("P",2),new GraphRecipe.Slot<>("Y",1)),
                Map.of("T",1L));
        var other = arc("other","P",1,"Y",1);
        for (int mode=0;mode<3;mode++) {
            var c = new GraphCompiler<>(List.of(source,other,out));
            if (mode == 1) {
                var b=budget();
                check(LargeSourceSelectionTest.prepareIndex(c, b)!=null,"source index");
                check(b.reservedBytes()==0,"source leak");
            }
            if (mode == 2) {
                scan("cold",c,Map.of(),Set.of(),Set.of(),true,true);
                scan("build",c,Map.of(),Set.of(),Set.of(),true,true);
                check(c.catalogIndex()==null,"disabled cache prepared a catalog index");
                var b = new PlanningBudget(0, 2_000_000, () -> false);
                try (var analysis = new MissingStockAnalysis<>(c,"T",Map.of(),Set.of(),Set.of(),Set.of(),true,b)) {
                    while (!analysis.step()) {}
                    check(analysis.blocked(), "cache warmup changed closure");
                }
                check(c.catalogIndex()!=null && b.cachePreparationWork()>0 && b.reservedBytes()==0,"catalog index");
            }
            // 1 P in stock plus two pushes from R. Other consumes one,
            // leaving two for the final step. With in excluded these
            // initial P cannot satisfy the out port.
            var held = Map.of("R",2L,"P",1L);
            scan("funded"+mode,c,held,Set.of(),Set.of(),true,false);
            scan("excluded"+mode,c,held,Set.of(),Set.of("in"),true,true);
            scan("external"+mode,c,Map.of(),Set.of("P"),Set.of("in"),true,false);
            scan("unforced"+mode,c,Map.of("T",1L),Set.of(),Set.of(),false,false);
            scan("forced"+mode,c,Map.of("T",1L),Set.of(),Set.of(),true,true);
        }
    }
    private static void funded(String tag, List<GraphRecipe<String>> choices, List<GraphRecipe<String>> word,
            Map<String,Long> held, Map<String,Long> required, long amount, boolean preserve) {
        var tally = new HashMap<>(held);
        for (var r : word) {
            check(choices.contains(r),tag+" outside catalog");
            r.dispatchInputs(1).forEach((key,q)->check(tally.merge(key,-q,Long::sum)>=0,tag+" unpaid "+key));
            r.dispatchOutputs(1).forEach((key,q)->tally.merge(key,q,Long::sum));
        }
        check(tally.merge("T",-amount,Long::sum)>=0,tag+" delivery");
        required.forEach((key,q)->check(tally.getOrDefault(key,0L)>=q,tag+" seed "+key));
        for (boolean reverse : new boolean[]{false,true}) {
            var order = new ArrayList<>(choices);
            if (reverse) Collections.reverse(order);
            var c = new GraphCompiler<>(order);
            for (int round = 0; round < 2; round++) {
                var b=budget();
                try (var s = new CountSupplySearch<>(c,"T",amount,held,Set.of(),preserve,b,System.nanoTime())) {
                    boolean done;
                    do {
                        done = s.step();
                        check(!s.blocked(),tag+" blocked reverse="+reverse+" round="+round+" work="+b.nodes());
                    } while (!done);
                }
                check(b.reservedBytes()==0,tag+" supply leak");
            }
        }
    }
    private static void counts() {
        var a=card("bad","C0");
        var b=card("good","C1");
        funded("different physical configurations with identical relaxed columns",List.of(a,b),List.of(b),
                Map.of("ore",1L,"C1",1L),Map.of(),1,false);
        var g=arc("grow","X",1,"X",2);
        var out=arc("finish","X",1,"T",1);
        var x=arc("feed","R",1,"X",1);
        funded("self growth with retained startup",List.of(g,out),List.of(g,out),Map.of("X",1L),Map.of("X",1L),1,true);
        funded("unselected alternate producer",List.of(g,out,x),List.of(out),Map.of("X",1L),Map.of(),1,true);
        var t=new GraphRecipe<>("g","g",List.of(new GraphRecipe.Slot<>("T",1),new GraphRecipe.Slot<>("ore",1)),Map.of("T",2L));
        funded("productive target startup",List.of(t),List.of(t,t),Map.of("ore",2L,"T",1L),Map.of(),3,false);
        var pay=arc("pay","R",1,"T",1);
        var budget=budget();
        try (var s=new CountSupplySearch<>(new GraphCompiler<>(List.of(pay)),"T",1,Map.of(),Set.of(),
                false,budget,System.nanoTime())) {
            while(!s.step()) {}
            check(s.blocked(),"lost producer-free quantity contradiction");
        }
        check(budget.reservedBytes()==0,"raw contradiction leak");
    }
    public static void main(String[] args) {
        if (args.length==0 || args[0].equals("indexes")) indexes();
        if (args.length==0 || args[0].equals("counts")) counts();
    }
}
