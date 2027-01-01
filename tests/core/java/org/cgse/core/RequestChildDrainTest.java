// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/** A single worker makes owner termination precede execution of every queued partition.
 * Use the actual public request-created recovery account as a host would. */
public final class RequestChildDrainTest {
    static final class Host implements PlanningScheduler.Work<Boolean> {
        final String mode;
        final PlanningBudget b=new PlanningBudget(0,1_000_000,1_000_000,8192,64L<<20,()->false,System::nanoTime);
        final AtomicInteger calls=new AtomicInteger();
        final RequestPlanningWork<String> request;
        final RuntimeException failure;
        CompletableFuture<List<Boolean>> child;
        boolean switched,closed;
        Host(String mode) {
            this.mode=mode;
            var row=new GraphRecipe<>("a","a",List.of(new GraphRecipe.Slot<>("raw",1)),Map.of("part",1L));
            request=new RequestPlanningWork<>(new GraphCompiler<>(List.of(row)),"part",1,Map.of("raw",1L),Set.of(),null,
                    false,false,"DEFAULT",CatalystPolicy.MINIMAL,true,false,b,()->false,report->{});
            failure=mode.startsWith("ordinary")?new IllegalStateException("host"):
                    new PlanningFailure(PlanningStatus.unresolved(PlanningStatus.Model.COMPLETE),"owner stopped");
        }
        public PlanningBudget activeBudget(){return request.activeBudget();}
        public boolean advance(PlanningScheduler.Slice slice) {
            if(mode.contains("Recovery") && !switched) {
                var plan=request.limited(new PlanningBudget.Exhausted(PlanningStatus.Stop.SEARCH_LIMIT));
                if(!plan.status().executable() || !request.fallbackMode() || request.activeBudget()==b) throw new AssertionError("no recovery");
                PlanVerifier.verify(plan);
                switched=true;
                return false;
            }
            if((slice.budget()!=b)!=switched)throw new AssertionError("wrong account");
            child=slice.fork(List.of(()->{calls.incrementAndGet();return Boolean.TRUE;}));
            if(mode.startsWith("success"))return true;
            if(mode.startsWith("wrapped"))throw new CompletionException(failure);
            throw failure;
        }
        public Boolean result(){return true;}
        public void close(){
            closed=true;
            if(child==null || !child.isDone())throw new AssertionError("closed before draining");
            request.close();
        }
    }
    static void test(String mode)throws Exception {
        var host=new Host(mode);
        boolean success=mode.startsWith("success");
        try(var scheduler=new PlanningScheduler(1,2,16,1_000_000L)) {
            try {
                scheduler.submit(host,host.b).get(5,TimeUnit.SECONDS);
                if(!success)throw new AssertionError("owner failure erased");
            } catch(ExecutionException failed) {
                Throwable cause=failed.getCause();
                while(cause instanceof CompletionException && cause.getCause()!=null)cause=cause.getCause();
                if(success || cause!=host.failure)throw failed;
            }
        }
        if(!host.closed || host.b.reservedBytes()!=0 || host.activeBudget().reservedBytes()!=0)throw new AssertionError("leak");
        if(host.calls.get()!=(success?1:0) || host.child.isCompletedExceptionally()==success)
            throw new AssertionError("post-stop worker was not fenced");
    }
    public static void main(String[] args)throws Exception {
        for(String mode:args.length==0?"success successRecovery ordinaryRecovery proof proofRecovery wrappedRecovery".split(" "):args)test(mode);
    }
}
