// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;
import java.util.*;

/** Finite state expansion can finish its physical word before ancillary
 * work on this or a nested solver. Interrupt at each handoff. Preserve mode
 * still requires an independent startup check against the original catalog. */
public final class CapturedWordTransferTest {
    private enum From { CATALOG, SYMBOLIC, GRAPH, FORWARD }
    private static Object get(Object object,String name) throws ReflectiveOperationException {
        if (object==null) return null;
        var f=object.getClass().getDeclaredField(name); f.setAccessible(true); return f.get(object);
    }
    private static void set(Object object,String name,Object value) throws ReflectiveOperationException {
        var f=object.getClass().getDeclaredField(name); f.setAccessible(true); f.set(object,value);
    }
    private static final class Wear implements StateFamily<String> {
        public String id(){return "material-wear";}
        public boolean accepts(String key){return key.startsWith("tool:");}
        public long capacity(String key){return Long.parseLong(key.substring(5));}
        public String nominalAfterOne(String key){return "tool:"+(capacity(key)-1);}
    }
    private static CapturedRecipe.Input<String> ordinary(String key) {
        return new CapturedRecipe.Input<>(1,List.of(new CapturedRecipe.Candidate<>(
            new CapturedRecipe.Amount<>(key,1),null,false,false)),CapturedRecipe.InputMode.INDIVISIBLE);
    }
    private static CapturedCatalog.Entry<String> entry(String id,List<CapturedRecipe.Input<String>> inputs,String out) {
        return new CapturedCatalog.Entry<>(id,id,new CapturedRecipe<>(inputs,List.of(new CapturedRecipe.Amount<>(out,1)),false,false));
    }
    private static PlanningBudget budget(boolean next) {
        return new PlanningBudget(0,40_000_000,8192,8192,64L<<20,()->false,System::nanoTime,next);
    }
    private static void run(From from, String mode) throws Exception {
        boolean force=mode.contains("force"), preserve=mode.contains("guard"), next=mode.startsWith("next") || from == From.FORWARD, control=mode.contains("control");
        var state = new CapturedRecipe.Input<>(1,List.of(new CapturedRecipe.Candidate<>(
            new CapturedRecipe.Amount<>("tool:8",1),"tool:7",false,false,new Wear())),CapturedRecipe.InputMode.INDIVISIBLE);
        // A read slot makes the graph handoff observable even when the
        // symbolic stock-forward witness would solve an ordinary finish.
        var last = from == From.GRAPH ? new CapturedRecipe.Input<>(1,List.of(new CapturedRecipe.Candidate<>(
                new CapturedRecipe.Amount<>("tool:6",1),null,true,true)),CapturedRecipe.InputMode.INDIVISIBLE) : ordinary("tool:6");
        var e = List.of(entry("use",List.of(state,ordinary("raw")),"part"),
                entry("finish",List.of(last),"product"));
        var stock = new LinkedHashMap<String,Long>(); stock.put("raw",2L); stock.put("tool:8",1L);
        var b=budget(next); b.enableMetrics();
        boolean childSeen=false, ended=false, cut=false;
        try (var owner=new CapturedCatalog<>(e).begin("product",1,stock,Set.of(),Map.of(),preserve,force,b)) {
            for (int n=0;n<200_000 && !ended;n++) {
                var expansion=get(get(owner,"statePlanning"),"expansion");
                if (get(expansion,"reachable")!=null) {
                    set(expansion,"reachableExtended",true);
                    set(expansion,"reachableAllowance",0L);
                }
                var child=(CapturedCatalog<?>.Work)get(expansion,"planning");
                var symbol=get(child,"symbolic");
                // Pick the real stock-forward arm. It still owns all binding,
                // inventory and force checks, and must not use any loans.
                if (from == From.FORWARD && symbol!=null && !(boolean)get(symbol,"forwardTried")) {
                    var start=symbol.getClass().getDeclaredMethod("startForward");
                    start.setAccessible(true); start.invoke(symbol);
                }
                var reachable=get(child,"reachable");
                var graph=get(child,"solving");
                if (from == From.FORWARD && !control && !cut && get(reachable,"verification")!=null) {
                    b.compilationCharge(b.remainingCompilationWork());
                    cut=true;
                }
                PlanningBudget.Exhausted stop=null;
                try { ended=owner.step(); }
                catch (PlanningBudget.Exhausted limit) {
                    if(!cut) throw limit;
                    stop=limit;
                }
                if (childSeen) continue;
                GraphPlan<?> plan = switch (from) {
                    case CATALOG -> child != null && get(child, "result") != null ? child.result().plan() : null;
                    case SYMBOLIC -> (GraphPlan<?>) get(symbol, "verified");
                    case FORWARD -> (GraphPlan<?>) get(reachable, "result");
                    case GRAPH -> {
                        var physical = get(graph, "verified");
                        yield physical == get(graph, "productionVerified") ? (GraphPlan<?>) physical : null;
                    }
                };
                if (stop!=null && plan==null) throw new AssertionError("preempted before forward verification "+b.diagnostics(),stop);
                if (plan==null || !plan.feasible()) continue;
                var verifyBudget=budget(next);
                try (var replay=new PlanVerification<>(plan,verifyBudget)) { while(!replay.step()){} }
                if (!plan.initialExact().equals(Map.of("tool:8", java.math.BigInteger.ONE, "raw", java.math.BigInteger.TWO)))
                    throw new AssertionError("Unexpected physical inputs " + plan.initialExact());
                if (from == From.FORWARD && !control && !cut) throw new AssertionError("Forward cut missed");
                childSeen=true;
                if (!control) {
                    var answer=ended ? owner.result() : owner.limited(stop==null ? new PlanningBudget.Exhausted(PlanningBudget.Limit.SEARCH_LIMIT) : stop);
                    if (answer.coverage().complete() || answer.plan().feasible()==preserve ||
                            answer.plan().feasible() && (!answer.plan().patternTimesExact().equals(plan.patternTimesExact()) ||
                                    answer.plan().seedOptimality() != null || !answer.plan().alternatives().isEmpty()))
                        throw new AssertionError("transfer crossed the wrong boundary");
                    break;
                }
            }
            if (!childSeen || control && (!ended || !owner.result().plan().feasible()))
                throw new AssertionError("no verified finite child "+from+" "+mode+" "+b.diagnostics());
        }
        if (b.reservedBytes()!=0) throw new AssertionError("retained "+b.reservedBytes());
    }
    public static void main(String[] args) throws Exception {
        for (From from : From.values()) {
            String prefix = from == From.SYMBOLIC ? "next" : "";
            for (String mode : List.of("control", "cut", "force", "guard")) run(from, prefix + mode);
        }
        run(From.CATALOG, "next");
        run(From.CATALOG, "nextforce");
    }
}
