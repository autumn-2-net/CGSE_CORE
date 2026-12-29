// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.function.LongSupplier;

/** Faults at optional feedback and session snapshots cannot invalidate a decided model. */
public final class CountMergeCacheFaultTest {
    private static final class Marker extends RuntimeException {}
    private static final class Fatal extends Error {}
    private static final class Clock implements LongSupplier {
        final String mode;
        IntegerCountSearch<String> search;
        boolean fired;
        Clock(String mode) { this.mode=mode; }
        @Override public long getAsLong() {
            if (fired || mode.equals("control")) return 1L;
            if (!mode.equals("before") && (search==null || search.result()==null && !search.infeasible())) return 1L;
            // Inject only at a real cache checkpoint. Earlier rounds can
            // touch the cache while the model is still open.
            String call=mode.startsWith("finish") || mode.equals("before") ? "snapshot" : "used";
            if (!StackWalker.getInstance().walk(frames -> frames.anyMatch(f ->
                    f.getClassName().equals(CountConflictPool.class.getName()) && f.getMethodName().equals(call))))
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

    private static void run(String mode) throws Exception {
        boolean funded=!mode.endsWith("Unsat");
        var compiler=new GraphCompiler<>(List.of(new GraphRecipe<>("make","make",
                List.of(new GraphRecipe.Slot<>("raw",1)), Map.of("part",1L))));
        var clock=new Clock(mode);
        var b=new PlanningBudget(1,1_000_000,1_000_000,0,64L<<20,()->false,clock);
        b.start();
        Throwable hard=null;
        var stock=funded?Map.of("raw",1L):Map.<String,Long>of();
        try (var search=new IntegerCountSearch<>(compiler,"part",1,stock,Map.of(),Set.of(),Set.of(),
                false,true,b,1L)) {
            clock.search=search;
            try { while (!search.step()) {} }
            catch (CompletionException wrapped) { hard=wrapped.getCause(); }
            catch (Marker | CancellationException | Fatal failure) { hard=failure; }
            System.out.println(mode+" fired="+clock.fired+" state="+search.result()+" hard="+hard+" work="+b.nodes()+" "+b.diagnostics());
            if (clock.fired==mode.equals("control")) throw new AssertionError("Wrong callback location");
            if (hard instanceof Marker != mode.equals("before") ||
                    hard instanceof CancellationException != mode.equals("cancel") ||
                    hard instanceof Fatal != mode.equals("fatal"))
                throw new AssertionError("Wrong fault handling at "+mode, hard);
            if (hard==null) {
                var plan=search.result();
                if ((plan!=null && plan.feasible())!=funded || search.infeasible()==funded)
                    throw new AssertionError("Lost original-domain conclusion");
                if (funded) {
                    PlanVerifier.verify(plan);
                    PlanVerifier.verifyRuntimeInventory(plan);
                    if (!plan.initialExact().equals(Map.of("raw", java.math.BigInteger.ONE)))
                        throw new AssertionError("Changed original inventory");
                }
            }
        }
        if (b.reservedBytes()!=0) throw new AssertionError("Leak "+b.reservedBytes());
    }
}
