// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/** Stop between the producer's last publication and its synchronous adapter. */
public final class AnytimeHandoffTest {
    enum Signal { LIMIT, MEMORY, REPORT, FAIL_RESULT, LOWER, CANCEL, WRAP_CANCEL, FATAL, RUN }
    enum Kind { WORD, BILL, PROOF, PORTION }
    static GraphCompiler<String> graph(Kind k) {
        if (k == Kind.WORD)
            return new GraphCompiler<>(List.of(new GraphRecipe<>("grow", "grow", List.of(
                    new GraphRecipe.Slot<>("C",1), new GraphRecipe.Slot<>("R",1)), Map.of("C",2L))));
        return new GraphCompiler<>(List.of(new GraphRecipe<>("make","make",List.of(new GraphRecipe.Slot<>("R",5)),Map.of("C",1L))));
    }
    static Map<String, Long> supply(Kind k) {
        return k == Kind.WORD ? Map.of("C",1L,"R",105L) : k == Kind.PORTION ? Map.of("R",17L) : Map.of();
    }
    static void require(boolean v,String m) {
        if (!v) throw new AssertionError(m);
    }
    static void checkPlan(PlanningSnapshot<String> s,Kind k,boolean bounded) {
        boolean ok = k == Kind.WORD;
        require(s.requestedAmount()==(ok?100:k==Kind.PORTION?8:1),"quantity changed");
        if (s.originalInfeasible()) require(!ok && !bounded,"proof leaked");
        var p=s.plan();
        if (p == null) return;
        require(p.target().equals("C") && p.preserveSeeds()==ok, "identity");
        require(!bounded || p.seedOptimality()==null && p.result()!=GraphPlan.Result.FEASIBLE,"restricted optimum");
        PlanVerifier.verify(p.feasible()?p:p.fundedForVerification());
        if (ok) {
            require(p.amount()==100 && p.seeds().getOrDefault("C",0L)>=1,"growth witness");
            for(var key:p.initial().keySet()) {
                long debt=Math.max(0,p.initial().get(key)-supply(k).getOrDefault(key,0L));
                require(p.missing().getOrDefault(key,0L)==debt,"wrong growth bill "+p.missing());
            }
        } else {
            long stock = supply(k).getOrDefault("R",0L);
            long used = 5*p.amount();
            long debt = Math.max(0,used-stock);
            require(p.patternTimes().equals(Map.of("make",p.amount())) && p.initial().equals(Map.of("R",used)), "word");
            require(p.missing().equals(debt==0?Map.of():Map.of("R",debt)), "debt");
            require(p.feasible()==(debt==0), "status");
            if(debt!=0) require(p.amount()==s.requestedAmount(),"partial debt");
        }
    }
    private static RuntimeException signal(Signal s) {
        return switch(s) {
            case LIMIT -> new PlanningBudget.Exhausted(PlanningBudget.Limit.SEARCH_LIMIT);
            case MEMORY -> new PlanningBudget.Exhausted(PlanningBudget.Limit.MEMORY_LIMIT);
            case REPORT, FAIL_RESULT -> new IllegalStateException("report");
            case CANCEL -> new CancellationException("control");
            case WRAP_CANCEL -> new CompletionException(new IllegalStateException("stage", new CancellationException("nested")));
            case FATAL -> new CompletionException(new IllegalStateException("stage", new AssertionError("fatal control")));
            default -> throw new AssertionError(s);
        };
    }
    private static boolean cut(Kind k, PlanningSnapshot<String> s) {
        return switch(k) {
            case WORD -> s.plan()!=null && s.plan().feasible();
            case PROOF -> s.originalInfeasible() && s.plan()==null;
            case BILL -> s.plan()!=null && !s.plan().feasible();
            case PORTION -> s.plan()!=null && s.plan().feasible() && s.plan().amount()<s.requestedAmount();
        };
    }
    @SuppressWarnings("unchecked")
    private static void run(Kind kind, Signal failure, boolean next, boolean bounded) throws Exception {
        var b=new PlanningBudget(0,1_500_000,4_000_000,8192,64L<<20,()->false,System::nanoTime,next);
        var c=graph(kind);
        var r=new RequestPlanningWork<>(c,"C",kind==Kind.WORD?100L:kind==Kind.PORTION?8L:1L,
                supply(kind),Set.of(),null,kind==Kind.WORD,kind==Kind.PORTION,"DEFAULT",
                kind==Kind.WORD?new CatalystPolicy(16,10):CatalystPolicy.MINIMAL,true,bounded,b,()->false,x->{});
        var key=kind+"/"+failure+"/next="+next+"/bounded="+bounded;
        var field=RequestPlanningWork.class.getDeclaredField("current");
        field.setAccessible(true);
        PlanningSnapshot<String> paid=null;
        var first=r.latest();
        var last=first;
        boolean injected=false, observed=false;
        try {
            require(last.revision()==0 && last.plan()==null && !last.originalInfeasible(),"new");
            for(int i=0; i<400000; i++) {
                boolean done;
                try { done=r.advance(null); }
                catch(CompletionException | CancellationException interrupted){
                    Throwable fatal=PlanRetention.cause(interrupted);
                    if(injected && fatal instanceof CancellationException && (failure==Signal.CANCEL||failure==Signal.WRAP_CANCEL) ||
                            injected && failure==Signal.FATAL && fatal instanceof AssertionError) return;
                    throw interrupted;
                } catch(AssertionError e){
                    if (injected && failure==Signal.FATAL && e.getMessage().equals("fatal control")) return;
                    throw e;
                } catch(PlanningFailure terminal) {
                    require(injected && kind==Kind.PROOF && terminal.result()==GraphPlan.Result.INFEASIBLE &&
                            r.latest().originalInfeasible() && r.attempts().primary().fullInfeasibilityProven(),key+" "+terminal);
                    return;
                }
                long work=b.nodes(), bytes=b.reservedBytes();
                var event=r.latest();
                require(r.latest()==event && work==b.nodes() && bytes==b.reservedBytes(),"destructive read");
                if(event!=last) {
                    checkPlan(event,kind,bounded);
                    require(event.revision()>last.revision() && (!last.originalInfeasible()||event.originalInfeasible()), "revision");
                    if(last.plan()!=null && last.plan().feasible())
                        require(event.plan().feasible() && event.plan().amount()>=last.plan().amount(),"regressed");
                    last=event;
                }
                if(done) break;
                if (kind==Kind.BILL && !observed && field.get(r)!=null) {
                    // A fast order can publish and retire the child in one advance.
                    // Yield just before result(), without fabricating an event.
                    var inner=(PlanningScheduler.Work<GraphPlan<String>>)field.get(r);
                    field.set(r,new PlanningScheduler.Work<GraphPlan<String>>() {
                        boolean complete;
                        public boolean advance(PlanningScheduler.Slice slice) {
                            if(complete)return true;
                            complete=inner.advance(slice);
                            return false;
                        }
                        public GraphPlan<String> result(){return inner.result();}
                        public GraphPlan<String> limited(PlanningBudget.Exhausted l){return inner.limited(l);}
                        public void close(){inner.close();}
                    });
                    observed=true;
                }
                if(paid!=null||!cut(kind,event)) continue;
                paid=event;
                if(failure==Signal.RUN) continue;
                var owner=(PlanningScheduler.Work<GraphPlan<String>>)field.get(r);
                if(owner==null) throw new AssertionError(key+" no current");
                field.set(r,new PlanningScheduler.Work<GraphPlan<String>>() {
                    public boolean advance(PlanningScheduler.Slice slice) {
                        if (failure==Signal.FAIL_RESULT || failure==Signal.LOWER) return true;
                        throw signal(failure);
                    }
                    public GraphPlan<String> result() {
                        if (failure==Signal.LOWER)
                            return new GraphPlan<>("C",event.requestedAmount(),kind==Kind.WORD,
                                    new PlanStep.Sequence(List.of()), Map.of(), Map.of(),Map.of(),Map.of(),
                                    GraphPlan.Result.UNKNOWN,b.nodes(),0);
                        throw signal(failure);
                    }
                    public GraphPlan<String> limited(PlanningBudget.Exhausted limit) { throw limit; }
                    public void close() {owner.close();}
                });
                injected=true;
            }
            require(failure == Signal.RUN || injected && paid != null, key + " checkpoint missed");
            require(r.result()!=null && r.latest().plan()==r.result(),key+" terminal status mismatch");
            require(!injected || failure!=Signal.CANCEL && failure!=Signal.WRAP_CANCEL && failure!=Signal.FATAL,key+" swallowed signal");
            if (injected) {
                require(!r.fallbackMode() && r.attempts().fallback()==null,key+" restarted");
                require(r.result().amount()==paid.plan().amount()&&r.result().feasible()==paid.plan().feasible(),key+" downgraded");
            }
        } finally {
            r.close();
            require(first.revision()==0 && first.plan()==null,"historical snapshot changed");
            require(c.cacheMetrics().activeSearches()==0 && b.reservedBytes()==0, key+" leaked "+b.reservedBytes());
            if(paid!=null) checkPlan(paid,kind,bounded);
            System.out.println(key+" edge="+(paid==null?"none":paid.revision())+" injected="+injected);
        }
    }
    public static void main(String[] args) throws Exception {
        int errors=0;
        for(Kind k:Kind.values())for(boolean next:List.of(false,true)) for(boolean bounded:List.of(false,true))
            for(Signal s:Signal.values()) {
                if (bounded && k==Kind.PROOF || k==Kind.PROOF && s==Signal.RUN) continue;
                try {run(k,s,next,bounded);}
                catch(AssertionError|RuntimeException error){
                    errors++;
                    System.err.println("BAD "+k+" "+s+" "+next+" "+bounded+" "+error);
                }
            }
        if(errors>0)throw new AssertionError("failures="+errors);
    }
}
