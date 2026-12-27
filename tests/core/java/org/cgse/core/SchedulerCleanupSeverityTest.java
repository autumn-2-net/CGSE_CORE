// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.Supplier;

/** A secondary failure may not obscure either a fatal close or the initiating cause. */
public final class SchedulerCleanupSeverityTest {
    static Throwable root(Throwable ex) {
        while ((ex instanceof CompletionException || ex instanceof ExecutionException) && ex.getCause()!=null)
            ex=ex.getCause();
        return ex;
    }

    static void run(String mode) throws Exception {
        boolean queue=mode.startsWith("queue"), success=mode.startsWith("control");
        boolean self=mode.equals("self") || mode.equals("nestedSelf");
        boolean fork=mode.startsWith("fork"), steal=mode.startsWith("steal");
        boolean fromResult=mode.startsWith("result"), fromLimit=mode.startsWith("limited");
        var exhausted=new PlanningBudget.Exhausted();
        var originalCancel=new CancellationException("cancelled owner");
        var originalFatal=new AssertionError("owner failure");
        var original=new IllegalStateException("owner failure");
        var closeFatal=new AssertionError("close failure");
        var closeCancel=new CancellationException("close cancellation");
        var closeFault=new IllegalStateException("close failure");
        var closes=new AtomicInteger();
        var pool=new PlanningMemory(512);
        var b=new PlanningBudget(0,100_000,() -> false).memory(pool);
        b.reserve(64);
        Throwable primary=success || queue ? null : mode.startsWith("fatal") ? originalFatal :
                mode.startsWith("cancel") || steal ? originalCancel :
                mode.startsWith("limit") && !fromLimit || fork ? exhausted : original;
        Throwable secondary=self ? original : mode.endsWith("Fatal") || mode.endsWith("Wrapped") ? closeFatal :
                mode.endsWith("Cancel") ? closeCancel : closeFault;
        var work=new PlanningScheduler.Work<Integer>() {
            CompletableFuture<List<Integer>> join;
            public boolean advance(PlanningScheduler.Slice slice) {
                if (queue) throw new AssertionError("rejected work ran");
                if (fork || steal) {
                    if (join==null) {
                        Supplier<Integer> first=() -> { throw exhausted; };
                        Supplier<Integer> second=() -> { throw originalCancel; };
                        join=steal ? slice.forkStealing(PlanningBudget.Phase.SOLVE,List.of(first,second)) :
                                slice.fork(List.of(first));
                        return false;
                    }
                    join.join();
                    throw new AssertionError("unexpected successful worker result");
                }
                if (success || fromResult) return true;
                if (fromLimit || primary==exhausted) throw exhausted;
                if (primary==originalCancel) throw originalCancel;
                if (primary==originalFatal) throw originalFatal;
                if (mode.equals("wrappedFatal") || mode.equals("nestedSelf")) throw new CompletionException(original);
                throw original;
            }
            public CompletableFuture<?> waitingFor() { return join; }
            public Integer result() {
                if (fromResult) throw original;
                return 42;
            }
            public Integer limited(PlanningBudget.Exhausted limit) {
                if (fromLimit) throw original;
                throw limit;
            }
            public void close() {
                closes.incrementAndGet();
                if (mode.equals("wrappedFatal") || mode.equals("queueWrapped"))
                    throw new CompletionException(new CompletionException(closeFatal));
                if (self) throw original;
                if (secondary==closeFatal) throw closeFatal;
                if (secondary==closeCancel) throw closeCancel;
                throw closeFault;
            }
        };
        try (var scheduler=new PlanningScheduler(1,1,64,10_000_000L)) {
            CompletableFuture<Integer> held=null;
            if (queue) {
                var gate=new CompletableFuture<Integer>();
                var parked=new PlanningScheduler.Work<Integer>() {
                    public boolean advance(PlanningScheduler.Slice s) { return false; }
                    public CompletableFuture<?> waitingFor() { return gate; }
                    public Integer result() { throw new AssertionError("parked"); }
                };
                held=scheduler.submit(parked,new PlanningBudget(0,100_000,() -> false));
            }
            Throwable actual=null;
            try { scheduler.submit(work,b).get(5,TimeUnit.SECONDS); }
            catch (CancellationException | ExecutionException failure) { actual=root(failure); }
            finally { if (held!=null) held.cancel(false); }
            System.out.println(mode+" primary="+actual+" suppressed="+(actual==null ? List.of() :
                    Arrays.toString(actual.getSuppressed()))+" closes="+closes.get()+" memory="+pool.used());
            if (actual==null || closes.get()!=1 || pool.used()!=0) throw new AssertionError("Incomplete cleanup");
            if (queue) {
                var options=new ArrayList<Throwable>(Arrays.asList(actual.getSuppressed()));
                options.add(actual);
                if (secondary==closeFatal && actual!=closeFatal || secondary==closeCancel && actual!=closeCancel)
                    throw new AssertionError("A refusal masked a hard stop",actual);
                Throwable refused=options.stream().filter(x -> x instanceof PlanningBudget.Exhausted e &&
                        e.limit()==PlanningBudget.Limit.QUEUE_LIMIT).findFirst().orElseThrow(AssertionError::new);
                if (secondary==closeFault && actual!=refused || !options.contains(secondary))
                    throw new AssertionError("Lost original refusal or close cause",actual);
            } else {
                Throwable expected=success || secondary==closeFatal && primary!=originalFatal ||
                        secondary==closeCancel && primary==exhausted ? secondary : primary;
                if (actual!=expected) throw new AssertionError("Primary cause changed",actual);
                List<Throwable> suppressed=Arrays.asList(actual.getSuppressed());
                if (self || success) {
                    if (!suppressed.isEmpty()) throw new AssertionError("Duplicated failure");
                } else if (!suppressed.contains(expected==secondary?primary:secondary))
                    throw new AssertionError("Lost secondary cause",actual);
            }
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length==0) args=("limitFatal cancelFatal runtimeFatal wrappedFatal resultFatal limitedFatal forkFatal stealFatal " +
                "queueFatal queueWrapped queueRuntime queueCancel limitCancel limitRuntime cancelRuntime " +
                "faultCancel fatalRuntime fatalFatal controlFatal controlCancel controlRuntime self nestedSelf").split(" ");
        for (String mode : args) run(mode);
    }
}
