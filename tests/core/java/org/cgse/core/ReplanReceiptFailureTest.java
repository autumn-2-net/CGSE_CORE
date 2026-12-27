// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.*;

/** An ordinary incident while preparing diagnostics or dependencies must not park a paid prefix forever. */
public final class ReplanReceiptFailureTest
        implements ReplanCoordinator.Host<ReplanReceiptFailureTest.Key,String>, GraphJobRuntime.Adapter<ReplanReceiptFailureTest.Key> {
    static final class Key {
        final String id;
        boolean fail;
        Key(String id) {this.id=id;}
        @Override public int hashCode() {
            if(fail){fail=false;throw new IllegalStateException("watch-key");}
            return id.hashCode();
        }
        @Override public String toString() {return id;}
    }
    private final Key raw=new Key("R"), intermediate=new Key("A"), goal=new Key("G");
    private final ReplanCoordinator<Key,String> coordinator=new ReplanCoordinator<>();
    private final Map<String,Long> pushes=new LinkedHashMap<>();
    private final String mode;
    private final LinkageError error=new LinkageError("wrapped host failure");
    private GraphJobRuntime<Key> job;
    private int installs,watches,failures;
    private long delivered;
    private static void check(boolean ok,String why) {if (!ok) throw new AssertionError(why);}
    private GraphRecipe<Key> recipe(String id,Key in,Key out) {
        return new GraphRecipe<>(id,id,List.of(new GraphRecipe.Slot<>(in,1)),Map.of(out,1L));
    }
    private ReplanReceiptFailureTest(String name) {
        boolean jit=name.endsWith("Jit");
        mode=jit?name.substring(0,name.length()-3):name;
        var source=recipe("prefix",raw,intermediate);
        var finish=recipe("old",intermediate,goal);
        var plan=new GraphPlan<>(goal,1,false,new PlanStep.Sequence(List.of(new PlanStep.Batch("prefix",1),
                new PlanStep.Batch("old",1))),Map.of("prefix",source,"old",finish),Map.of(raw,1L),
                Map.of(),Map.of(),GraphPlan.Result.FEASIBLE,0,0);
        PlanVerifier.verify(plan);
        job=new GraphJobRuntime<>(plan,plan.initial(),Map.of(),Map.of(),
                jit?GraphJobRuntime.Backend.JIT_GRAPH:GraphJobRuntime.Backend.GRAPH);
    }
    private CompletionException wrapped() {
        return new CompletionException(new ExecutionException(error));
    }
    public String install(String value) {
        installs++;
        if(!value.equals("ready")) {
            if(mode.equals("key")) goal.fail=true;
            if(mode.equals("wrappedInstall")) throw wrapped();
            return "REPLAN_MISSING_INPUT";
        }
        var next=new GraphPlan<>(goal,1,false,new PlanStep.Batch("new",1),Map.of("new",recipe("new",intermediate,goal)),
                Map.of(intermediate,1L),Map.of(),Map.of(),GraphPlan.Result.FEASIBLE,0,0);
        if (!job.replaceSuffix(coordinator.checkpoint().epoch(),next,Map.of(),Map.of())) return "STALE";
        if (mode.equals("installed")) throw new IllegalStateException("diagnostic after installation");
        if (mode.equals("late")) return "failure after installation";
        return null;
    }
    public void watch(Set<Key> keys,Runnable signal) {
        watches++;
        if(mode.equals("wrappedWatch")) throw wrapped();
        if(mode.equals("watchFault")) throw new IllegalStateException("no watcher");
    }
    public void failed(String detail,ReplanCoordinator.Failure f) {
        failures++;
        if (mode.equals("logger")) throw new IllegalArgumentException("logger");
    }
    public long capacity(GraphRecipe<Key> recipe,long runs){return runs;}
    public GraphJobRuntime.Outcome push(GraphRecipe<Key> recipe,long runs,Map<Key,Long> inputs) {
        pushes.merge(recipe.id(),runs,Math::addExact);
        return GraphJobRuntime.Outcome.ACCEPTED;
    }
    public long deliver(Key k,long n){check(k==goal,"target");delivered+=n;return n;}
    public long refund(Key k,long n){throw new AssertionError("surplus "+k);}
    private void run(String label) {
        check(job.tick(this,0,4)==1 && job.expected().equals(Map.of(intermediate,1L)),"paid prefix");
        var request=new PlanningRequest<Key,String>(new PlanningBudget(0,100_000,()->false)) {
            boolean thrown;
            @Override public Set<Key> dependencies() {
                if(mode.equals("dependencies")&&!thrown) {
                    thrown=true;
                    throw new IllegalStateException("watch source");
                }
                return super.dependencies();
            }
        };
        check(coordinator.begin(job,checkpoint->request),"capture");
        long epoch=coordinator.checkpoint().epoch();
        if(mode.equals("text")) request.completeExceptionally(new CompletionException("planning failed",
                new IllegalStateException() {
                    @Override public String getMessage(){throw new IllegalArgumentException("formatter");}
                }));
        else if (mode.equals("cancelled")) request.cancel(false);
        else if(mode.equals("wrappedFuture")) request.completeExceptionally(wrapped());
        else request.complete("missing");
        Throwable fault=null;
        ReplanCoordinator.Update first=null;
        try {first=coordinator.update(job,5,this);}
        catch(RuntimeException|Error e){fault=e;}
        System.out.println(label+" first="+first+" request="+coordinator.hasRequest()+" watching="+
                coordinator.waitingForDependency()+" epoch="+job.replanCurrent(epoch)+" installs="+installs+
                " watches="+watches+" failures="+failures+" threw="+(fault==null?"-":fault.getClass().getSimpleName()));
        if(mode.startsWith("wrapped")) {
            check(fault!=null && PlanRetention.cause(fault)==error,"fatal converted into retry");
            check(!job.replanCurrent(epoch) && coordinator.checkpoint()==null,"orphaned freeze");
            return;
        }
        check(job.accept(intermediate,1,false)==1 && job.accept(intermediate,1,false)==0,"retire once");
        check(job.tick(this,44,4)==0 && pushes.equals(Map.of("prefix",1L)),"old order escaped");
        var at44=coordinator.update(job,44,this);
        var at605=coordinator.update(job,605,this);
        var late=at605==ReplanCoordinator.Update.RETRY?at605:coordinator.update(job,1_000_000,this);
        System.out.println(label+" tick44="+at44+" tick605="+at605+" late="+late+" held="+job.owned()+" epoch="+job.replanCurrent(epoch));
        if(at44!=ReplanCoordinator.Update.WAITING || at605!=ReplanCoordinator.Update.RETRY || job.replanCurrent(epoch))
            throw new AssertionError("failed order stranded; watchdog never released old owner",fault);
        check(fault==null && first==ReplanCoordinator.Update.FAILED && failures==1,"diagnostic escaped");
        var next=new PlanningRequest<Key,String>(new PlanningBudget(0,100_000,()->false));
        check(coordinator.begin(job,checkpoint->next),"retry");
        next.complete("ready");
        check(coordinator.update(job,606,this)==ReplanCoordinator.Update.INSTALLED,"install");
        coordinator.clear(true);
        job=new GraphJobRuntime<>(job.snapshot());
        for(long t=607;t<620 && !job.finished();t++) {
            job.tick(this,t,4);
            job.expected().forEach((k,n)->check(job.accept(k,n,false)==n && job.accept(k,n,false)==0,"exact return"));
        }
        check(job.finished() && delivered==1 && pushes.equals(Map.of("prefix",1L,"new",1L)) &&
                job.expected().isEmpty() && job.owned().isEmpty(),"wrong post-retry stock "+pushes);
    }
    public static void main(String[] args) {
        if(args.length==0) {
            for(String mode:List.of("control","watchFault","installed","late","cancelled","logger","text","dependencies","key","wrappedFuture","wrappedInstall","wrappedWatch"))
                for(String suffix:List.of("","Jit")) new ReplanReceiptFailureTest(mode+suffix).run(mode+suffix);
        } else for(String mode:args) new ReplanReceiptFailureTest(mode).run(mode);
    }
}
