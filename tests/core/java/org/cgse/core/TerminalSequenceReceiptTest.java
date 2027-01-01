// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.math.BigInteger;

/** A two-recipe terminal bill is no less physical than a one-recipe bill. */
public final class TerminalSequenceReceiptTest {
    private static PlanningBudget fresh() {
        return new PlanningBudget(0,2_000_000,2_000_000,8192,64L<<20,()->false,System::nanoTime);
    }
    private static void verify(GraphPlan<String> p,List<GraphRecipe<String>> rules,
                               Map<String,Long> stock,Map<String,Long> mandatory,boolean force, boolean partial) {
        long amount = partial ? 2 : 1;
        long n = force ? amount : 1;
        if (p==null || p.status().executable() || p.amount()!=amount || p.netProductionVerified()!=(n==amount) ||
                !p.initialExact().getOrDefault("G", BigInteger.ZERO).equals(BigInteger.valueOf(amount-n)) ||
                !p.patternTimes().equals(Map.of("source",n,"finish",n)) ||
                !p.missingExact().equals(Map.of("raw",BigInteger.valueOf(n))))
            throw new AssertionError("Not the verified terminal chain: "+(p==null?null:p.status()+" "+p.missingExact()));
        PlanVerifier.verify(p.fundedForVerification());
        var check=fresh();
        var compiler=new GraphCompiler<>(rules);
        var replay=new RefillWitnessCheck<>(compiler,stock,Set.of(),mandatory,Set.of(),force,check);
        try {
            while(!replay.step(p,true)) {}
            if (!replay.accepted()) throw new AssertionError("Invalid billing or missing binding");
        } finally { replay.reset(); }
        if (p.preserveSeeds()) {
            var startup=new SeedStartupGuard<>(compiler.verificationCatalog(),
                    SequenceSummary.of(p.steps(),p.recipes()),stock,p.seeds(),Set.of(),"G",amount,check);
            try {
                while(!startup.step()) {}
                if (!startup.lost().isEmpty()) throw new AssertionError("Unprotected startup: "+startup.lost());
            } finally { startup.close(); }
        }
        if (check.reservedBytes()!=0) throw new AssertionError("Checker leak "+check.reservedBytes());
    }
    private static void run(String mode, boolean partial, boolean completed) {
        var rules=List.of(
                new GraphRecipe<>("source","source",List.of(new GraphRecipe.Slot<>("raw",1)),Map.of("middle",1L)),
                new GraphRecipe<>("finish","finish",List.of(new GraphRecipe.Slot<>("middle",1)),Map.of("G",1L)));
        boolean force=mode.equals("force");
        boolean keep=mode.equals("mandatory");
        Map<String,Long> stock=partial ? Map.of("G", 1L) : keep ? Map.of("kept",1L) : Map.of();
        Map<String,Long> mandatory=keep ? stock : Map.of();
        var b=fresh();
        var work=new GraphPlanningWork<>(new GraphCompiler<>(rules),"G",partial ? 2 : 1,stock,Set.of(),mandatory,
                !mode.equals("omit"),force,b);
        try {
            boolean done = false;
            GraphPlan<String> receipt;
            do {
                done = work.step();
                receipt = work.latest().plan();
            } while (!done && (completed || receipt == null || !receipt.missingExact().containsKey("raw")));
            verify(receipt,rules,stock,mandatory,force,partial);
            if (force && done && !work.originalProofComplete())
                throw new AssertionError("Terminal bound not retained at completion");
            GraphPlan<String> p;
            if (mode.equals("full")) {
                while (!done) done = work.step();
                p=work.result();
            } else {
                boolean memory=mode.equals("memory");
                if (!memory) b.charge(b.remainingWork());
                long before=b.nodes();
                p=work.limited(new PlanningBudget.Exhausted(memory?
                        PlanningStatus.Stop.MEMORY_LIMIT:PlanningStatus.Stop.SEARCH_LIMIT));
                if (before!=b.nodes()) throw new AssertionError("Unbudgeted resume");
            }
            verify(p,rules,stock,mandatory,force,partial);
            if (!PlanRetention.sameWitness(receipt,p)) throw new AssertionError("Lost terminal witness");
        } finally {
            work.close();
            if (b.reservedBytes()!=0) throw new AssertionError("Leak "+b.reservedBytes());
        }
    }
    public static void main(String[] args) {
        if (args.length==0) args="full omit cut force memory mandatory".split(" ");
        for (String mode : args) {
            run(mode, false, false);
            if (!mode.equals("mandatory")) run(mode, true, false);
            if (!mode.equals("full") && !mode.equals("mandatory")) {
                run(mode, false, true);
                run(mode, true, true);
            }
        }
    }
}
