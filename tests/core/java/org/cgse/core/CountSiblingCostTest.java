// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Full physical receipts. The optional score can fail, yet exact material
 * requirements alone already decide the preference before any detail. */
public final class CountSiblingCostTest {
    static final class Fault extends RuntimeException {}
    static final class Fatal extends Error {}
    static final class Inject {
        final String mode;
        final AtomicBoolean fired = new AtomicBoolean();
        final AtomicInteger comparisons = new AtomicInteger();
        PlanningBudget budget;
        Inject(String mode) { this.mode=mode; }
        boolean hard() { return mode.startsWith("fatal") || mode.startsWith("cancel"); }
        void check(String key) {
            if (hard()) {
                for (var at:Thread.currentThread().getStackTrace())
                    if (at.getClassName().equals(IntegerCountSearch.class.getName()) && at.getMethodName().equals("retain")) {
                        if (comparisons.incrementAndGet()>1 && !mode.contains("repeat")) return;
                        fired.set(true);
                        if (mode.startsWith("fatal")) throw new CompletionException(new Fatal());
                        throw new CompletionException(new CancellationException("comparison"));
                    }
                return;
            }
            if (mode.startsWith("control") || fired.get()) return;
            if (!key.equals(mode.startsWith("cheap") ? "bonus" : "flux")) return;
            for (var at:Thread.currentThread().getStackTrace())
                if (at.getClassName().equals(PlanPreference.class.getName()) && at.getMethodName().equals("of")
                        && fired.compareAndSet(false,true)) {
                    if (mode.contains("memory")) budget.reserve(budget.memoryLimitBytes()+1);
                    throw new Fault();
                }
        }
    }
    record Key(String name,Inject inject) {
        @Override public int hashCode() { inject.check(name); return name.hashCode(); }
    }
    static void propose(IntegerCountBranch<Key> branch, String id) {
        var n = new BigInteger[branch.model.recipes.size()];
        if (n.length < 17) throw new AssertionError("need parallel admission");
        Arrays.fill(n,BigInteger.ZERO);
        boolean chain=id.equals("chain");
        var active=chain?Set.of("first","dear"):Set.of(id);
        for (int i=0;i<n.length;i++) if (active.contains(branch.model.recipes.get(i).id())) n[i]=BigInteger.ONE;
        if (!Arrays.asList(n).contains(BigInteger.ONE)) throw new AssertionError("recipe not found");
        branch.compiledCandidate(n,chain?
                new PlanStep.Sequence(List.of(new PlanStep.Batch("first",1),new PlanStep.Batch("dear",1))):
                new PlanStep.Batch(id,1));
    }
    static void run(String mode) throws Exception {
        boolean triple=mode.contains("triple"), trade=mode.contains("trade"), chain=mode.contains("chain");
        var probe = new Inject(mode);
        var budget=probe.budget=new PlanningBudget(0,1_000_000,1_000_000,0,64L<<20,
                () -> false,System::nanoTime,!mode.endsWith("old"));
        var t=new Key("T",probe);
        var ore=new Key("ore",probe);
        var flux=new Key("flux",probe);
        var bonus=new Key("bonus",probe);
        var nickel=new Key("nickel",probe);
        var recipes=new ArrayList<GraphRecipe<Key>>();
        var stock=new LinkedHashMap<Key,Long>();
        stock.put(ore,1L);
        if (!chain) stock.put(flux,1L);
        var dearSlots=new ArrayList<>(List.of(new GraphRecipe.Slot<>(ore,1),new GraphRecipe.Slot<>(flux,1)));
        if (chain) {
            recipes.add(new GraphRecipe<>("first","first",List.of(new GraphRecipe.Slot<>(ore,1)),Map.of(flux,1L)));
            dearSlots.remove(0);
        }
        if (triple || trade) stock.put(nickel,1L);
        if (triple) dearSlots.add(new GraphRecipe.Slot<>(nickel,1));
        recipes.add(new GraphRecipe<>("dear","dear",dearSlots,Map.of(t,1L)));
        if (triple) recipes.add(new GraphRecipe<>("middle","middle",List.of(new GraphRecipe.Slot<>(ore,1),
                new GraphRecipe.Slot<>(nickel,1)),Map.of(t,1L)));
        var cheapInput=trade?nickel:ore;
        recipes.add(new GraphRecipe<>("cheap","cheap",List.of(new GraphRecipe.Slot<>(cheapInput,1)),
                Map.of(t,1L,bonus,1L)));
        for (int i=0;i<15;i++) {
            var raw=new Key("reserve"+i,probe);
            stock.put(raw,1L);
            recipes.add(new GraphRecipe<>("other"+i,"other"+i,List.of(new GraphRecipe.Slot<>(raw,1)),Map.of(t,1L)));
        }
        var owner=new IntegerCountSearch<>(new GraphCompiler<>(recipes),t,1,stock,Map.of(),Set.of(),Set.of(),
                false,true,budget,System.nanoTime(),null,false);
        var slot=IntegerCountSearch.class.getDeclaredField("pending");
        slot.setAccessible(true);
        @SuppressWarnings("unchecked") var queue=(Deque<IntegerCountBranch<Key>>)slot.get(owner);
        var dear=queue.getFirst();
        var cheap=new IntegerCountBranch<>(dear.model,dear.execution,t,1,stock,Map.of(),Set.of(),false,true,
                budget,System.nanoTime(),List.of());
        propose(dear,chain?"chain":"dear");
        propose(cheap,"cheap");
        if (triple) {
            var middle=new IntegerCountBranch<>(dear.model,dear.execution,t,1,stock,Map.of(),Set.of(),false,true,
                    budget,System.nanoTime(),List.of());
            propose(middle,"middle");
            queue.addLast(middle);
        }
        if (mode.contains("reverse")) queue.addFirst(cheap); else queue.addLast(cheap);
        AtomicBoolean forked=new AtomicBoolean();
        var task=new PlanningScheduler.Work<GraphPlan<Key>>() {
            public boolean advance(PlanningScheduler.Slice slice) { return owner.step(slice); }
            public CompletableFuture<?> waitingFor() {
                var wait=owner.waitingFor();
                if (wait!=null) forked.set(true);
                return wait;
            }
            public GraphPlan<Key> result() { return owner.result(); }
            public void close() { owner.close(); }
        };
        GraphPlan<Key> result=null;
        Throwable stopped=null;
        try (var scheduler=new PlanningScheduler(2,1,4096,10_000_000)) {
            try { result=scheduler.submit(task,budget).get(10,TimeUnit.SECONDS); }
            catch (ExecutionException | CancellationException failure) { stopped=PlanRetention.cause(failure); }
        }
        if (budget.reservedBytes()!=0 || !forked.get() || probe.fired.get()==mode.startsWith("control"))
            throw new AssertionError("admission, fault injection or cleanup");
        if (dear.state!=IntegerCountBranch.State.FOUND || cheap.state!=IntegerCountBranch.State.FOUND ||
                dear.plan==null || cheap.plan==null) throw new AssertionError("unverified siblings");
        PlanVerifier.verify(dear.plan);
        PlanVerifier.verify(cheap.plan);
        if (probe.hard()) {
            if (result!=null || !(mode.startsWith("fatal") ? stopped instanceof Fatal : stopped instanceof CancellationException))
                throw new AssertionError("hard comparison stop masked",stopped);
            return;
        }
        var want=new HashMap<>(Map.of(ore,BigInteger.ONE,flux,BigInteger.ONE));
        if (chain) want.remove(flux);
        if (triple) want.put(nickel,BigInteger.ONE);
        if (!dear.plan.initialExact().equals(want) ||
                !cheap.plan.initialExact().equals(Map.of(cheapInput,BigInteger.ONE)) ||
                !cheap.plan.missingExact().equals(dear.plan.missingExact()) ||
                !cheap.plan.feasible() || !dear.plan.feasible()) throw new AssertionError("physical costs");
        // The existing preference compares initial inventory before peak
        // amounts, so the additional bonus cannot reverse this strict order.
        // trade switches the cheap input to nickel. Incomparable initial
        // inventories preserve the earlier incumbent, whichever it is.
        var winner=trade && !mode.contains("reverse")?dear.plan:cheap.plan;
        if (result==null || !result.feasible() || !result.patternTimesExact().equals(winner.patternTimesExact()) ||
                !result.initialExact().equals(winner.initialExact()))
            throw new AssertionError("lost preferred verified sibling");
        PlanVerifier.verify(result);
    }
    public static void main(String[] args) throws Exception {
        if (args.length==0) args=("control controlreverse dear dearold dearreverse cheap cheapold cheapreverse dearmemory cheapmemory "+
                "cancel fatal cancelrepeat fatalrepeat cancelrepeatold fatalrepeatold controltriple deartriple cheaptriple "+
                "controltrade deartrade cheaptrade deartradereverse cheaptradereverse "+
                "controlchain controlchainold dearchain cheapchain dearchainold cheapchainold dearchainreverse cheapchainreverse").split(" ");
        for (var mode:args) run(mode);
    }
}
