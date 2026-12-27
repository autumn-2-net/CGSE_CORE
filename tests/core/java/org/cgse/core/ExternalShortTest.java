// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** A real target pattern is required even if an independent emitter can fill
 * its opening/closing catalyst. A previously emittable order supplies no such binding. */
public final class ExternalShortTest {
    static GraphPlan<String> run(GraphCompiler<String> c, boolean next, GraphMode mode, boolean preserve,
                                  long held, long r, long seed, boolean force, GraphPlan<String> prior) {
        var b = new PlanningBudget(0, 1000000, 1000000, 4096, 32L<<20, ()->false, System::nanoTime, next);
        var w = new GraphPlanningWork<>(c, "T", 2, Map.of("T",held,"R",r), Set.of("T"),
                Map.of("T",seed), preserve, force, b, mode).missingPreview(true);
        try {
            if (prior!=null) w.reuseCandidate(prior);
            while (!w.step()) {}
            var p=w.result();
            if (p.feasible()) PlanVerifier.verify(p);
            else if (!p.missingExact().isEmpty()) PlanVerifier.verify(p.fundedForVerification());
            return p;
        } finally {
            w.close();
            if (b.reservedBytes()!=0 || c.cacheMetrics().activeSearches()!=0) throw new AssertionError("leak");
        }
    }

    public static void main(String[] args) {
        var c=new GraphCompiler<>(List.of(new GraphRecipe<>("make", "make",
                List.of(new GraphRecipe.Slot<>("R",1)), Map.of("T",1L))));
        for (boolean next:new boolean[]{true,false}) for (GraphMode mode:GraphMode.values())
            for (boolean preserve:new boolean[]{false,true}) for (long seed:new long[]{0,1}) {
                var prior=run(new GraphCompiler<>(List.of()),next,mode,preserve,0,0,seed,false,null);
                if(!prior.feasible() || !prior.patternTimes().isEmpty()) throw new AssertionError("direct");
                for (long held:new long[]{0,4}) for(long r:new long[]{0,1,2})
                    for (boolean reuse:new boolean[]{false,true}) {
                        var p=run(c,next,mode,preserve,held,r,seed,true,reuse?prior:null);
                        var expected = r==2 ? Map.of() : Map.of("R", BigInteger.valueOf(2-r));
                        if (p.feasible()!=(r==2) || !p.missingExact().equals(expected) ||
                                !p.patternTimes().equals(Map.of("make",2L)) || p.initial().getOrDefault("T",0L)!=seed)
                            throw new AssertionError(next+" "+mode+" preserve="+preserve+" held="+held+
                                    " R="+r+" seed="+seed+" reuse="+reuse+" "+p.result()+" missing="+p.missingExact()+
                                    " initial="+p.initial()+" counts="+p.patternTimes());
                    }
            }
    }
}
