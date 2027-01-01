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
        IntegerCountBranch<Key> scored;
        final ThreadLocal<Boolean> collecting = new ThreadLocal<>();
        Inject(String mode) { this.mode=mode; }
        boolean hard() { return mode.startsWith("fatal") || mode.startsWith("cancel"); }
        void check(String key) {
            if (hard()) {
                if (collecting.get()==null || comparisons.incrementAndGet()>1 && !mode.contains("repeat")) return;
                fired.set(true);
                if (mode.startsWith("fatal")) throw new CompletionException(new Fatal());
                throw new CompletionException(new CancellationException("comparison"));
            }
            if (mode.startsWith("control") || fired.get()) return;
            if (!key.equals(mode.startsWith("cheap") ? "bonus" : "flux")) return;
            if (scored == null || scored.witnessExecutions == null || scored.preference != null ||
                    !fired.compareAndSet(false,true)) return;
            if (mode.contains("memory")) budget.reserve(budget.memoryLimitBytes()+1);
            throw new Fault();
        }
    }
    record Key(String name,Inject inject) {
        @Override public int hashCode() { inject.check(name); return name.hashCode(); }
    }
    static void run(String mode) throws Exception {
        boolean triple=mode.contains("triple"), trade=mode.contains("trade"), chain=mode.contains("chain");
        var probe = new Inject(mode);
        var budget=probe.budget=new PlanningBudget(0,1_000_000,1_000_000,0,64L<<20,
                () -> false,System::nanoTime);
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
        var compiler=new GraphCompiler<>(recipes);
        var owner=new IntegerCountSearch<>(compiler,t,1,stock,Map.of(),Set.of(),Set.of(),
                false,true,budget,System.nanoTime(),null,false);
        var wave=new CountAnytimeParallelTest.Wave<>(owner);
        var dear=CountAnytimeTest.proposal(owner,compiler,t,budget,
                chain?new String[]{"first","dear"}:new String[]{"dear"});
        var cheap=CountAnytimeTest.proposal(owner,compiler,t,budget,"cheap");
        probe.scored=mode.startsWith("cheap")?cheap:dear;
        wave.proposals.add(dear);
        if (triple) wave.proposals.add(CountAnytimeTest.proposal(owner,compiler,t,budget,"middle"));
        if (mode.contains("reverse")) wave.proposals.add(0,cheap); else wave.proposals.add(cheap);
        AtomicBoolean forked=new AtomicBoolean();
        var task=new PlanningScheduler.Work<GraphPlan<Key>>() {
            public boolean advance(PlanningScheduler.Slice slice) {
                if (!wave.submitted) return wave.advance(slice);
                probe.collecting.set(Boolean.TRUE);
                try { return wave.advance(slice); }
                finally { probe.collecting.remove(); }
            }
            public CompletableFuture<?> waitingFor() {
                var wait=owner.waitingFor();
                if (wait!=null) forked.set(true);
                return wait;
            }
            public GraphPlan<Key> result() { return owner.result(); }
            public void close() { wave.close(); }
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
                !cheap.plan.status().executable() || !dear.plan.status().executable()) throw new AssertionError("physical costs");
        // The existing preference compares initial inventory before peak
        // amounts, so the additional bonus cannot reverse this strict order.
        // trade switches the cheap input to nickel. Incomparable initial
        // inventories preserve the earlier incumbent, whichever it is.
        var winner=trade && !mode.contains("reverse")?dear.plan:cheap.plan;
        if (result==null || !result.status().executable() || !result.patternTimesExact().equals(winner.patternTimesExact()) ||
                !result.initialExact().equals(winner.initialExact()))
            throw new AssertionError("lost preferred verified sibling");
        PlanVerifier.verify(result);
    }
    public static void main(String[] args) throws Exception {
        if (args.length==0) args=("control controlreverse dear dearreverse cheap cheapreverse dearmemory cheapmemory "+
                "cancel fatal cancelrepeat fatalrepeat controltriple deartriple cheaptriple "+
                "controltrade deartrade cheaptrade deartradereverse cheaptradereverse "+
                "controlchain dearchain cheapchain dearchainreverse cheapchainreverse").split(" ");
        for (var mode:args) run(mode);
    }
}
