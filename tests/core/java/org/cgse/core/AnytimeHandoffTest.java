// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.*;

/** Stop between the producer's last publication and its synchronous adapter. */
public final class AnytimeHandoffTest {
    enum Signal { LIMIT, MEMORY, REPORT, CANCEL, WRAP_CANCEL, FATAL, RUN }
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
        if (s.status().originalInfeasible()) require(!ok && !bounded,"proof leaked");
        var p=s.plan();
        if (p == null) return;
        require(p.target().equals("C") && p.preserveSeeds()==ok, "identity");
        require(!bounded || p.seedOptimality()==null && !p.status().originalInfeasible() && p.refillOptimality() == null,"restricted optimum");
        var paid = p.status().executable() ? p : p.fundedForVerification();
        PlanVerifier.verify(paid);
        PlanVerifier.verifyRuntimeInventory(paid);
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
            require(p.status().executable()==(debt==0), "status");
            if(debt!=0) require(p.amount()==s.requestedAmount(),"partial debt");
        }
    }
    private static RuntimeException signal(Signal s) {
        return switch(s) {
            case LIMIT -> new PlanningBudget.Exhausted(PlanningStatus.Stop.SEARCH_LIMIT);
            case MEMORY -> new PlanningBudget.Exhausted(PlanningStatus.Stop.MEMORY_LIMIT);
            case REPORT -> new IllegalStateException("report");
            case CANCEL -> new CancellationException("control");
            case WRAP_CANCEL -> new CompletionException(new IllegalStateException("stage", new CancellationException("nested")));
            case FATAL -> new CompletionException(new IllegalStateException("stage", new AssertionError("fatal control")));
            default -> throw new AssertionError(s);
        };
    }
    private static boolean cut(Kind k, PlanningSnapshot<String> s) {
        return switch(k) {
            case WORD -> s.plan()!=null && s.plan().status().executable();
            case PROOF -> s.status().originalInfeasible() && s.plan()==null;
            case BILL -> s.plan()!=null && !s.plan().status().executable();
            case PORTION -> s.plan()!=null && s.plan().status().executable() && s.plan().amount()<s.requestedAmount();
        };
    }
    private static void run(Kind kind, Signal failure, boolean bounded) {
        // The request signal is polled at entry, then the production search owns
        // budget checkpoints. Never replace the search or construct its result.
        class Fault implements java.util.function.BooleanSupplier {
            RequestPlanningWork<String> owner;
            PlanningSnapshot<String> paid;
            boolean entered, injected;

            @Override public boolean getAsBoolean() {
                if (!entered || paid != null || owner.attempts().primary() != null) return false;
                var event = owner.latest();
                if (!cut(kind, event)) return false;
                paid = event;
                if (failure == Signal.RUN) return false;
                injected = true;
                throw signal(failure);
            }
        }
        var gate = new Fault();
        var b = new PlanningBudget(0, 1_500_000, 4_000_000, 8192, 64L << 20, gate, System::nanoTime);
        var c=graph(kind);
        var r=new RequestPlanningWork<>(c,"C",kind==Kind.WORD?100L:kind==Kind.PORTION?8L:1L,
                supply(kind),Set.of(),null,kind==Kind.WORD,kind==Kind.PORTION,"DEFAULT",
                kind==Kind.WORD?new CatalystPolicy(16,10):CatalystPolicy.MINIMAL,true,bounded,b,()->{gate.entered=true;return false;},x->{});
        gate.owner = r;
        var key = kind + "/" + failure + "/bounded=" + bounded;
        var first=r.latest();
        var last=first;
        try {
            require(last.revision()==0 && last.plan()==null && !last.status().originalInfeasible(),"new");
            while (true) {
                boolean done;
                try { gate.entered=false; done=r.advance(null); }
                catch(CompletionException | CancellationException interrupted){
                    Throwable fatal=PlanRetention.cause(interrupted);
                    if(gate.injected && fatal instanceof CancellationException && (failure==Signal.CANCEL||failure==Signal.WRAP_CANCEL) ||
                            gate.injected && failure==Signal.FATAL && fatal instanceof AssertionError) return;
                    throw interrupted;
                } catch(AssertionError e){
                    if (gate.injected && failure==Signal.FATAL && e.getMessage().equals("fatal control")) return;
                    throw e;
                } catch(PlanningFailure terminal) {
                    require(gate.injected && kind==Kind.PROOF && terminal.status().proof() == PlanningStatus.Proof.INFEASIBLE &&
                            r.latest().status().originalInfeasible() && r.attempts().primary().status().originalInfeasible(),key+" "+terminal);
                    return;
                }
                long work=b.nodes(), bytes=b.reservedBytes();
                var event=r.latest();
                require(r.latest()==event && work==b.nodes() && bytes==b.reservedBytes(),"destructive read");
                if(event!=last) {
                    checkPlan(event,kind,bounded);
                    require(event.revision()>last.revision() && (!last.status().originalInfeasible()||event.status().originalInfeasible()), "revision");
                    if(last.plan()!=null && last.plan().status().executable())
                        require(event.plan().status().executable() && event.plan().amount()>=last.plan().amount(),"regressed");
                    last=event;
                }
                if(done) break;
            }
            require(failure == Signal.RUN || gate.injected && gate.paid != null, key + " checkpoint missed");
            require(r.result()!=null && r.latest().plan()==r.result(),key+" terminal status mismatch");
            require(!gate.injected || failure!=Signal.CANCEL && failure!=Signal.WRAP_CANCEL && failure!=Signal.FATAL,key+" swallowed signal");
            if (gate.injected) {
                require(!r.fallbackMode() && r.attempts().fallback()==null,key+" restarted");
                require(r.result().amount()==gate.paid.plan().amount()&&r.result().status().executable()==gate.paid.plan().status().executable(),key+" downgraded");
            }
        } finally {
            r.close();
            require(first.revision()==0 && first.plan()==null,"historical snapshot changed");
            require(c.cacheMetrics().activeSearches()==0 && b.reservedBytes()==0, key+" leaked "+b.reservedBytes());
            if(gate.paid!=null) checkPlan(gate.paid,kind,bounded);
        }
    }
    private static void adapterResultFault(Signal failure) throws Exception {
        var budget = new PlanningBudget(0, 1_500_000, 4_000_000, 8192, 64L << 20, () -> false, System::nanoTime);
        var owner = new RequestPlanningWork<>(graph(Kind.BILL), "C", 1, Map.of(), Set.of(), null,
                false, false, "DEFAULT", CatalystPolicy.MINIMAL, true, false, budget, () -> false, report -> {});
        var fault = signal(failure);
        try (var scheduler = new PlanningScheduler(1, 4, 32, 1_000_000)) {
            var job = scheduler.submit(new PlanningScheduler.Work<GraphPlan<String>>() {
                public boolean advance(PlanningScheduler.Slice slice) { return owner.advance(slice); }
                public CompletableFuture<?> waitingFor() { return owner.waitingFor(); }
                public GraphPlan<String> result() {
                    require(owner.result() == owner.latest().plan() && owner.result() != null, "missing paid answer");
                    throw fault;
                }
                public GraphPlan<String> limited(PlanningBudget.Exhausted cap) { return owner.limited(cap); }
                public void close() { owner.close(); }
            }, budget);
            try {
                var delivered = job.get(10, TimeUnit.SECONDS);
                require(fault instanceof PlanningBudget.Exhausted && delivered == owner.result(), "wrong scheduler delivery");
            } catch (ExecutionException rejected) {
                require(rejected.getCause() == fault && failure == Signal.REPORT, "lost adapter failure");
            }
            checkPlan(owner.latest(), Kind.BILL, false);
            require(owner.result() == owner.latest().plan() && owner.result() != null && owner.attempts().fallback() == null,
                    "adapter failure revoked receipt");
            require(budget.reservedBytes() == 0, "adapter leaked memory");
        }
    }

    public static void main(String[] args) throws Exception {
        for (var failure : List.of(Signal.LIMIT, Signal.MEMORY, Signal.REPORT)) adapterResultFault(failure);
        int errors=0;
        for(Kind k:Kind.values())for(boolean bounded:List.of(false,true))
            for(Signal s:Signal.values()) {
                if (k == Kind.PROOF && (bounded || s == Signal.RUN)) continue;
                try {run(k,s,bounded);}
                catch(AssertionError|RuntimeException error){
                    errors++;
                    System.err.println("BAD "+k+" "+s+" "+bounded+" "+error);
                }
            }
        if(errors>0)throw new AssertionError("failures="+errors);
    }
}
