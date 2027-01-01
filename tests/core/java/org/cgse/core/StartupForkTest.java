// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Independent restart-capability probes. A + B (+ C) is invariant
 * until a join consumes >=2 such units; no initial sum of one can grow. */
public final class StartupForkTest {
    static final int T=0, A=1, B=2, C=3, R=4;
    final List<CapturedProof.Pattern> patterns = new ArrayList<>();
    final List<GraphRecipe<Integer>> recipes = new ArrayList<>();
    void row(String id, int[] keys, Map<Integer,Long> physical, boolean sealedC) {
        var candidates = new ArrayList<CapturedRecipe.Input<Integer>>();
        var slots = new ArrayList<GraphRecipe.Slot<Integer>>();
        var logical = new LinkedHashMap<>(physical);
        for (int k : keys) {
            boolean token = k==C && sealedC;
            var item = new CapturedRecipe.Candidate<>(new CapturedRecipe.Amount<>(k,1L),null,token,token);
            candidates.add(new CapturedRecipe.Input<>(1,List.of(item)));
            slots.add(new GraphRecipe.Slot<>(k,1L,slots.size(),token,token));
            if (token) logical.merge(k,1L,Long::sum);
        }
        patterns.add(new CapturedProof.Pattern(id,id,candidates,physical.entrySet().stream()
                .map(e->new CapturedRecipe.Amount<>(e.getKey(),e.getValue())).toList(),true,true));
        recipes.add(new GraphRecipe<>(id+"#0",id,slots,logical));
    }
    void run(String mode) {
        var stock = new LinkedHashMap<Integer,Long>();
        row("make",new int[]{A},Map.of(T,1L),false);
        boolean split = mode.startsWith("fork");
        if (split) {
            stock.put(A,mode.equals("forkHeld") ? 3L : 2L);
            row("split",new int[]{A},Map.of(B,1L),false);
            row("join",new int[]{A,B},Map.of(A,3L),false);
            if (mode.equals("forkMulti")) {
                row("split2",new int[]{A},Map.of(C,1L),false);
                row("join2",new int[]{A,C},Map.of(A,3L),false);
            }
        } else {
            stock.put(A,1L);stock.put(R,1L);
            row("grow",new int[]{A},Map.of(A,2L),false);
            if (mode.equals("raw")) row("renew",new int[]{R},Map.of(A,1L),false);
            else {
                if (!mode.equals("empty")) stock.put(C,1L);
                boolean sealed = mode.equals("sealed");
                row("renew",new int[]{R,C},sealed ? Map.of(A,1L):Map.of(A,1L,C,1L),sealed);
                if (sealed) row("bonus",new int[]{C},Map.of(C,2L),false);
            }
        }
        var snapshot = new CapturedProof.Snapshot(5,patterns,true);
        var coverage = new CapturedCatalog.Coverage(1,patterns.stream().map(row->
                new CapturedCatalog.DomainCoverage(row.id(),BigInteger.ONE,BigInteger.ONE,List.of(),true)).toList(),true);
        boolean preserve = !mode.equals("forkOff");
        var request = new CapturedProof.Request(T,1L,stock,Set.of(),Map.of(),preserve,true);
        var make = recipes.get(0);
        var action = new CapturedProof.Instruction(CapturedProof.Kind.BATCH,make.id(),List.of(),1L);
        var witness = new CapturedProof.Witness(Map.of(make.id(),make),List.of(action),Map.of(A,BigInteger.ONE),Map.of());
        var answer = CapturedProof.verify(new CapturedProof.Certificate(snapshot,request,coverage,witness),1_000_000,8L<<20);
        var b = new PlanningBudget(0,1_000_000,1_000_000,8192,32L<<20,()->false,System::nanoTime);
        var fold = SequenceSummary.recipe(make);
        var compiler = new GraphCompiler<>(recipes);
        try (var guard = new SeedStartupGuard<>(compiler.verificationCatalog(),fold,stock,Map.of(),Set.of(),T,1L,b)) {
            while (!guard.step()) {}
            if (split && stock.get(A)==2L && !Map.of(A,2L).equals(guard.lost()))
                throw new AssertionError("Missing joint token floor: "+guard.lost());
            if (split && stock.get(A)>2L && !guard.lost().isEmpty()) throw new AssertionError("extra");
        }
        if (split) {
            var work = new GraphPlanningWork<>(compiler,T,1L,stock,preserve,true,b);
            try {
                while (!work.step()) {}
                var plan = work.result();
                if (!plan.status().executable()) throw new AssertionError("Split, Join, Make fits: "+mode);
                PlanVerifier.verify(plan);
                var sum = BigInteger.valueOf(stock.get(A)).subtract(BigInteger.ONE);
                for (var e : plan.patternTimesExact().entrySet())
                    if (e.getKey().startsWith("join")) sum=sum.add(e.getValue());
                if (preserve && sum.intValueExact()<2) throw new AssertionError("unfunded restart");
            } finally { work.close(); }
        }
        if (b.reservedBytes()!=0) throw new AssertionError("leak "+b.reservedBytes());
        if (answer.coverage()!=CountProof.Verdict.VERIFIED || !answer.witnessPresent()) throw new AssertionError(mode+" invalid setup");
        boolean mustRefuse = preserve && (split ? stock.get(A)==2L : mode.equals("empty"));
        if (mustRefuse && answer.execution()==CountProof.Verdict.VERIFIED)
            throw new AssertionError(mode+" spent the last usable startup");
        if (!mustRefuse && answer.execution()!=CountProof.Verdict.VERIFIED)
            throw new AssertionError("coverage miss, constructive restart exists: "+mode);
    }
    public static void main(String[] args) {
        for (var mode : args.length==0 ? "fork forkMulti forkHeld forkOff catalyst sealed empty raw".split(" "):args) {
            new StartupForkTest().run(mode);
        }
    }
}
