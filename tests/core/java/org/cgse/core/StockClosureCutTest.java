// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;
import java.util.*;

/** A first missing prerequisite is already a conclusive negative in an
 * optimistic closure. The remaining prerequisites cannot undo that fact. */
public final class StockClosureCutTest {
    private static Object get(Object object, String field) throws Exception {
        var f = object.getClass().getDeclaredField(field); f.setAccessible(true); return f.get(object);
    }
    private static void mount(Object object, String field, Object val) throws Exception {
        var f = object.getClass().getDeclaredField(field); f.setAccessible(true); f.set(object,val);
    }
    private static PlanningBudget budget(long work) {
        return new PlanningBudget(0, work, 2_000_000, 0, 64L << 20, () -> false, System::nanoTime, true);
    }
    private static void direct(boolean targetAbsent) throws Exception {
        var required = new LinkedHashSet<String>();
        for (int i=0; i<24; i++) required.add("X"+i);
        var b=budget(1);
        var compiler = new GraphCompiler<String>(List.of());
        var stock = targetAbsent ? Map.<String,Long>of() : Map.of("T",1L);
        try (var closure = new MissingStockAnalysis<>(compiler,"T",stock,Set.of(),required,Set.of(),false,b)) {
            try {
                if (!closure.step() || !closure.blocked()) throw new AssertionError("closed without blocker");
            } catch (PlanningBudget.Exhausted stop) {
                throw new AssertionError("targetAbsent="+targetAbsent+" blocked="+get(closure,"blocked")+
                        " complete="+get(closure,"complete")+" searchWork="+b.searchWork(),stop);
            }
        }
        if (b.reservedBytes()!=0) throw new AssertionError("closure leak");
    }
    private static GraphRecipe<String> arc(String id,String from,String to,long n) {
        return new GraphRecipe<>(id,id,List.of(new GraphRecipe.Slot<>(from,1)),Map.of(to,n));
    }
    private static boolean freezeDone(Object builder) throws Exception {
        return builder==null || (boolean)get(builder,"declined") ||
                (int)get(builder,"freezing")==((Map<?,?>)get(builder,"resources")).size();
    }
    private static void upstream(boolean natural) throws Exception {
        // Nonnegative net production, impossible to start. All K_i are
        // available both initially and at completion, independently of X.
        var compiler = new GraphCompiler<>(List.of(arc("grow","X","X",2),arc("make","X","T",1)));
        var stock = new LinkedHashMap<String,Long>();
        for (int i=0;i<32;i++) stock.put("K"+i,1L);
        var b = budget(2_000_000);
        var work = new GraphPlanningWork<>(compiler,"T",1,stock,Set.of(),stock,false,true,b)
                .missingPreview(false);
        try {
            if (!natural) {
                // Select the real quantity pass directly, without dependency
                // on the ordering of optional positive portfolios.
                mount(work,"quantities",new QuantityAnalysis<>(compiler,"T",1,stock,Set.of(),stock,Set.of(),b,true));
                mount(work,"phase",12);
            }
            Object cut=null;
            for (int i=0;i<100000;i++) {
                var q=get(work,"quantities");
                var m=q==null ? get(work,"missingAnalysis") : get(q,"startup");
                if (cut==null && m!=null && ((Integer)get(m,"indexing"))==2 &&
                        freezeDone(get(m,"building")) && ((Queue<?>)get(m,"ready")).isEmpty()) {
                    // Neither input can ever fire. Leave enough for the
                    // closure itself, but not all 32 unrelated key scans.
                    b.charge(b.remainingWork()-4);
                    cut=m;
                }
                if (work.step()) break;
            }
            if (cut==null) throw new AssertionError("fixture missed activation closure, result="+work.result().result());
            if (work.result().result()!=GraphPlan.Result.INFEASIBLE || !work.originalProofComplete())
                throw new AssertionError("lost activation proof during seed checks");
        } finally { work.close(); }
        if (b.reservedBytes()!=0) throw new AssertionError("owner leak "+b.reservedBytes());
    }
    public static void main(String[] args) throws Exception {
        for (String test : args.length == 0 ? new String[] { "target", "seed", "quantity", "natural" } : args) switch (test) {
            case "target" -> direct(true);
            case "seed" -> direct(false);
            case "quantity" -> upstream(false);
            case "natural" -> upstream(true);
            default -> throw new IllegalArgumentException(args[0]);
        }
    }
}
