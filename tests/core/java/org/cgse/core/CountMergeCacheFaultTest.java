// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.function.LongSupplier;
import static java.math.BigInteger.ONE;

/** Faults at optional feedback and session snapshots cannot invalidate a decided model. */
public final class CountMergeCacheFaultTest {
    private static final class Marker extends RuntimeException {}
    private static final class Fatal extends Error {}
    private static final class Clock implements LongSupplier {
        final String mode;
        boolean fired;
        Clock(String mode) { this.mode=mode; }
        @Override public long getAsLong() {
            if (fired || mode.equals("control")) return 1L;
            boolean pool=false, merged=false, finish=false;
            for (var e:Thread.currentThread().getStackTrace()) {
                if (e.getClassName().equals(CountConflictPool.class.getName())) {
                    if (mode.startsWith("finish") || mode.equals("before"))
                        pool|=e.getMethodName().equals("snapshot");
                    else pool|=e.getMethodName().equals("used");
                }
                if (e.getClassName().equals(IntegerCountSearch.class.getName())) {
                    merged |= e.getMethodName().equals("merge");
                    finish |= e.getMethodName().equals("finish");
                }
            }
            if (!pool || !(mode.startsWith("finish")?finish:mode.equals("before")?!finish&&!merged:merged))
                return 1L;
            fired=true;
            if (mode.startsWith("timeout")) return 2_000_000L;
            if (mode.equals("cancel")) throw new CompletionException(new CancellationException());
            if (mode.equals("fatal")) throw new CompletionException(new Fatal());
            throw new Marker();
        }
    }

    public static void main(String[] args) throws Exception {
        for (String mode : args.length==0 ? new String[]{"mergeSat","mergeUnsat","timeoutSat","timeoutUnsat","finishSat","finishUnsat","before","cancel","fatal","control"} : args)
            run(mode);
    }

    @SuppressWarnings("unchecked")
    private static void run(String mode) throws Exception {
        boolean funded=!mode.endsWith("Unsat");
        var compiler=new GraphCompiler<>(List.of(new GraphRecipe<>("make","make",
                List.of(new GraphRecipe.Slot<>("raw",1)), Map.of("part",1L))));
        var clock=new Clock(mode);
        var b=new PlanningBudget(1,1_000_000,1_000_000,0,64L<<20,()->false,clock,true);
        b.start();
        Throwable hard=null;
        var stock=funded?Map.of("raw",1L):Map.<String,Long>of();
        try (var search=new IntegerCountSearch<>(compiler,"part",1,stock,Map.of(),Set.of(),Set.of(),
                false,true,b,1L)) {
            var slot=IntegerCountSearch.class.getDeclaredField("pending");
            slot.setAccessible(true);
            var br=((Deque<IntegerCountBranch<String>>)slot.get(search)).getFirst();
            if (funded) br.compiledCandidate(new java.math.BigInteger[]{ONE},new PlanStep.Batch("make",1));
            try { while (!search.step()) {} }
            catch (CompletionException wrapped) { hard=wrapped.getCause(); }
            catch (Marker | CancellationException | Fatal failure) { hard=failure; }
            System.out.println(mode+" fired="+clock.fired+" state="+br.state+" hard="+hard+" work="+b.nodes()+" "+b.diagnostics());
            if (clock.fired==mode.equals("control")) throw new AssertionError("Wrong callback location");
            if (hard instanceof Marker != mode.equals("before") ||
                    hard instanceof CancellationException != mode.equals("cancel") ||
                    hard instanceof Fatal != mode.equals("fatal"))
                throw new AssertionError("Wrong fault handling at "+mode, hard);
            if (hard==null) {
                var plan=search.result();
                if ((plan!=null && plan.feasible())!=funded || search.infeasible()==funded)
                    throw new AssertionError("Lost original-domain conclusion");
                if (funded) PlanVerifier.verify(plan);
            }
        }
        if (b.reservedBytes()!=0) throw new AssertionError("Leak "+b.reservedBytes());
    }
}
