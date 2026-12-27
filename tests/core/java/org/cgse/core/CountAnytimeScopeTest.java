// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.*;
import java.math.BigInteger;

import static org.cgse.core.CountAnytimeTest.*;

/** A valid other-order result must not settle the destination order. */
public final class CountAnytimeScopeTest {
    static void run(String mode) throws Exception {
        var b=new PlanningBudget(0,1_000_000,1_000_000,0,64L<<20,()->false,System::nanoTime,true);
        var compiler=new GraphCompiler<>(List.of(make("press","blank","die")));
        boolean negative=mode.equals("proof");
        var empty=Map.<String,Long>of();
        var funded=Map.of("blank",1L);
        try(var s=new IntegerCountSearch<>(compiler,"die",1,negative?funded:empty,Map.of(),Set.of(),Set.of(),false,true,b,0);
            var other=new IntegerCountSearch<>(compiler,"die",1,negative?empty:funded,Map.of(),Set.of(),Set.of(),false,true,b,0)) {
            var root=queue(s,"pending").getFirst();
            var source=mode.equals("stock") ? new IntegerCountBranch<>(root.model,root.execution,"die",1,
                    funded,Map.of(),Set.of(),false,true,b,0,List.of()) : queue(other,"pending").removeFirst();
            try(source) {
                if (!negative) source.compiledCandidate(new BigInteger[]{BigInteger.ONE},new PlanStep.Batch("press",1));
                source.run(4096,List.of(),List.of(),List.of(),null,()->false);
                check(negative ? source.proofContradiction : source.state==IntegerCountBranch.State.FOUND,"foreign source missing");
                if (!negative) PlanVerifier.verify(source.plan);
                var merge=IntegerCountSearch.class.getDeclaredMethod("merge",List.class,boolean.class);
                merge.setAccessible(true);
                merge.invoke(s,List.of(source),true);
                System.out.println(mode+" imported="+(s.result()!=null)+" proof="+s.infeasible());
                check(s.result()==null && !s.infeasible() && queue(s,"pending").getFirst()==root,"foreign transfer");
            }
            while (!s.step()) {}
            check(s.infeasible()!=negative && (s.result()!=null)==negative,"wrong destination outcome");
            if (negative) PlanVerifier.verify(s.result());
        }
        check(b.reservedBytes()==0,"scope leak "+b.reservedBytes());
    }
    public static void main(String[] args) throws Exception {
        for (var mode:args.length==0 ? new String[]{"proof","foreign","stock"} : args) run(mode);
    }
}
