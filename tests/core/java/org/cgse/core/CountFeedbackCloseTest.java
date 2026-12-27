// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;

/**
 * A real portfolio candidate in improvement mode. Only the advisory
 * observation of improvement fails; pricing and owner ranking still work.
 * Cleanup must neither reprice this observation nor erase its receipt.
 */
public final class CountFeedbackCloseTest {
    static final BigInteger O=BigInteger.ONE,Z=BigInteger.ZERO;
    static final class Fault extends RuntimeException {}
    static final class Fatal extends Error {}
    static final class Probe {
        final String mode;
        int samples, failures;
        boolean closing;
        Probe(String mode) { this.mode=mode; }
        void price() {
            boolean feedback=false,comparison=false,close=false;
            for (var at:Thread.currentThread().getStackTrace()) {
                if (at.getClassName().equals(IntegerCountBranch.class.getName())) {
                    feedback |= at.getMethodName().equals("candidateFeedback");
                    close |= at.getMethodName().equals("close") || at.getMethodName().equals("closeViews");
                }
                if (at.getClassName().equals(PlanPreference.class.getName()))
                    comparison |= at.getMethodName().equals("preferredTo");
            }
            if (!feedback || !comparison) return;
            samples++;
            closing |= close;
            if (mode.startsWith("plain") || mode.startsWith("once") && samples>1) return;
            failures++;
            if (mode.startsWith("fatal")) throw new CompletionException(new Fatal());
            if (mode.startsWith("cancel")) throw new CompletionException(new CancellationException("feedback"));
            throw new Fault();
        }
    }
    record Key(String name,Probe probe) {
        @Override public int hashCode() { probe.price(); return name.hashCode(); }
    }
    static void run(String mode) throws Exception {
        var probe = new Probe(mode);
        var b = new PlanningBudget(0,1_000_000,1_000_000,0,64L << 20,() -> false,System::nanoTime,!mode.endsWith("old"));
        var ore=new Key("ore",probe);
        var flux=new Key("flux",probe);
        var t=new Key("T",probe);
        var dear=new GraphRecipe<>("dear","dear",List.of(new GraphRecipe.Slot<>(ore,1),
                new GraphRecipe.Slot<>(flux,1)),Map.of(t,1L));
        var cheap=new GraphRecipe<>("cheap","cheap",List.of(new GraphRecipe.Slot<>(ore,1)),Map.of(t,1L));
        var compiler=new GraphCompiler<>(List.of(dear,cheap));
        var stock=Map.of(ore,1L,flux,1L);
        var owner=new IntegerCountSearch<>(compiler,t,1,stock,Map.of(),Set.of(),Set.of(),false,true,
                b,System.nanoTime(),null,false);
        var slot=IntegerCountSearch.class.getDeclaredField("pending");
        slot.setAccessible(true);
        @SuppressWarnings("unchecked") var queue=(Deque<IntegerCountBranch<Key>>)slot.get(owner);
        var base=queue.getFirst();
        int i=base.model.recipes.get(0).id().equals("dear")?0:1;
        base.compiledCandidate(i==0?new BigInteger[]{O,Z}:new BigInteger[]{Z,O},new PlanStep.Batch("dear",1));
        // A valid disjoint branch whose actual original-model solver must
        // choose cheap. Only select its portfolio phase, never set a receipt.
        var bound=new ExactLinearProgram.Constraint(Map.of(i,O),Z);
        var branch=new IntegerCountBranch<>(base.model,base.execution,t,1,stock,Map.of(),Set.of(),false,true,
                b,System.nanoTime(),List.of(bound));
        branch.initialized=branch.partitioned=true;
        branch.linearConstraints=new ArrayList<>(base.model.constraints);
        branch.linearConstraints.add(bound);
        branch.lower=new BigInteger[]{Z,Z};
        branch.upper=i==0?new BigInteger[]{Z,O}:new BigInteger[]{O,Z};
        branch.modelViews=CountModelViews.create(branch.linearConstraints,branch.lower,branch.upper,b);
        branch.viewSearch=new CountViewSearch(branch.modelViews,b);
        branch.viewSearch.mode(CountPortfolioPolicy.Mode.IMPROVEMENT);
        branch.viewSearch.resume(65536);
        branch.viewStage=IntegerCountBranch.AfterView.REDUCE;
        queue.addLast(branch);
        Throwable stopped=null, cleanup=null;
        try { while (!owner.step()) {} }
        catch (RuntimeException | Fatal ex) { stopped=PlanRetention.cause(ex); }
        finally {
            try { owner.close(); }
            catch (RuntimeException | Fatal ex) { cleanup=PlanRetention.cause(ex); }
        }
        var answer=owner.result();
        if (branch.state!=IntegerCountBranch.State.FOUND || branch.plan==null || !branch.plan.feasible() ||
                !branch.plan.patternTimesExact().equals(Map.of("cheap",O))) throw new AssertionError("no view winner");
        PlanVerifier.verify(branch.plan);
        // One preferredTo call may evaluate several key hashes.
        if (probe.samples == 0 || probe.failures != (mode.startsWith("plain") ? 0 : 1))
            throw new AssertionError(mode + " price calls " + probe.samples + " failures " + probe.failures);
        if (probe.closing || cleanup!=null || b.reservedBytes()!=0)
            throw new AssertionError("reentered failed score while closing",cleanup);
        if (probe.samples>0 && (mode.startsWith("cancel") || mode.startsWith("fatal"))) {
            if (!(mode.startsWith("fatal") ? stopped instanceof Fatal : stopped instanceof CancellationException))
                throw new AssertionError("lost stop",stopped);
            return;
        }
        if (stopped!=null || answer==null || !answer.feasible() || !answer.patternTimesExact().equals(Map.of("cheap",O)))
            throw new AssertionError("failed optional comparison dropped verified winner",stopped);
        PlanVerifier.verify(answer);
    }
    public static void main(String[] args) throws Exception {
        if (args.length==0) args="plain plainold once repeat repeatold cancel fatal".split(" ");
        for (var mode:args) run(mode);
    }
}
