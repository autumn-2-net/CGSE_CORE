// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.function.LongSupplier;

/** Faults at optional feedback and session snapshots cannot invalidate a decided model. */
public final class CountMergeCacheFaultTest {
    private enum Path { PRIVATE, EXCHANGE, SESSION }
    private static final class Marker extends RuntimeException {}
    private static final class Fatal extends Error {}
    private static final class Clock implements LongSupplier {
        final String mode;
        IntegerCountSearch<String> search;
        boolean fired;
        final int trigger;
        int polls, lastWrite;
        CountSessions sessions;
        PlanningBudget budget;

        Clock(String mode, int trigger) {
            this.mode = mode;
            this.trigger = trigger;
        }
        @Override public long getAsLong() {
            if (fired || mode.equals("control")) return 1L;
            if (search == null) return 1L;
            if (!mode.equals("before") && search.result() == null && !search.infeasible()) return 1L;
            polls++;
            if (sessions != null && budget.cachePreparationWork() > 0) {
                var writes = sessions.cacheMetrics();
                // This compiler is cold. Only the private preparation can
                // hold session memory before its first receipt is visible.
                if (writes.entries() == 0 && writes.estimatedBytes() > 0) lastWrite = polls;
            }
            if (polls != trigger) return 1L;
            fired=true;
            if (mode.startsWith("timeout")) return 2_000_000L;
            if (mode.startsWith("cancel")) throw new CompletionException(new CancellationException());
            if (mode.startsWith("fatal")) throw new CompletionException(new Fatal());
            throw new Marker();
        }
    }

    public static void main(String[] args) {
        String[] modes = args.length == 0 ? new String[]{"mergeSat", "mergeUnsat", "timeoutSat", "timeoutUnsat",
                "finishSat", "finishUnsat", "before", "cancel", "fatal", "control"} : args;
        for (String mode : modes)
            for (boolean recovery : new boolean[] {false, true}) {
                // A recovered plan can finish immediately. Connect a real
                // same-order exchange to test the final publication as well.
                int end = mode.startsWith("finish") ? run(mode, recovery, 0, Path.EXCHANGE) : 1;
                if (end == 0) throw new AssertionError("missing exchange checkpoint");
                run(mode, recovery, end, Path.EXCHANGE);
            }
        if (args.length != 0) return;
        for (boolean recovery : new boolean[]{false, true}) {
            // Keep the original private search. Exercise every remaining
            // optional checkpoint, including the direct return with none.
            run("before", recovery, 1, Path.PRIVATE);
            for (String result : List.of("Sat", "Unsat")) {
                int end = run("merge" + result, recovery, 0, Path.PRIVATE);
                for (int i = 1; i <= end; i++)
                    for (String fault : List.of("merge", "timeout", "cancel", "fatal"))
                        run(fault + result, recovery, i, Path.PRIVATE);
            }
            // With retention enabled, inject after a paid, unpublished copy.
            int write = run("mergeUnsat", recovery, 0, Path.SESSION);
            if (write == 0) throw new AssertionError("missing session preparation");
            for (String mode : List.of("mergeUnsat", "timeoutUnsat", "cancelUnsat", "fatalUnsat"))
                run(mode, recovery, write, Path.SESSION);
        }
    }

    private static int run(String mode, boolean recovery, int trigger, Path path) {
        boolean funded=!mode.endsWith("Unsat");
        var compiler=new GraphCompiler<>(List.of(new GraphRecipe<>("make","make",
                List.of(new GraphRecipe.Slot<>("raw",1)), Map.of("part",1L))));
        var clock = new Clock(mode, trigger);
        long writes = path == Path.SESSION ? 16_384 : 0;
        var b = new PlanningBudget(1, 1_000_000, 1_000_000, writes, 64L << 20, () -> false, clock);
        if (path == Path.SESSION) {
            clock.budget = b;
            clock.sessions = compiler.countSessions;
        }
        b.start();
        Throwable hard=null;
        var stock=funded?Map.of("raw",1L):Map.<String,Long>of();
        try (var proofs = path == Path.EXCHANGE ? new OrderProofs<String>(null, b) : null;
             var search = new IntegerCountSearch<>(compiler,"part",1,stock,Map.of(),Set.of(),Set.of(),
                false,true,b,1L,proofs,recovery)) {
            clock.search=search;
            try {
                while (!search.step()) {}
            }
            catch (CompletionException wrapped) { hard=wrapped.getCause(); }
            catch (Marker | CancellationException | Fatal failure) { hard=failure; }
            System.out.println(mode + " path=" + path + " recovery=" + recovery + " polls=" + clock.polls +
                    " fired=" + clock.fired + " state=" + search.result() + " hard=" + hard +
                    " work=" + b.nodes() + " " + b.diagnostics());
            if (clock.fired != (trigger > 0 && !mode.equals("control"))) throw new AssertionError("Wrong callback location");
            boolean expected = mode.equals("before") ? hard instanceof Marker :
                    mode.startsWith("cancel") ? hard instanceof CancellationException :
                    mode.startsWith("fatal") ? hard instanceof Fatal : hard == null;
            if (!expected) throw new AssertionError("Wrong fault handling at " + mode, hard);
            if (hard==null) {
                var plan=search.result();
                if ((plan!=null && plan.status().executable())!=funded || search.infeasible()==funded)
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
        if (path == Path.SESSION) {
            var retained = compiler.countSessions.cacheMetrics();
            if (trigger == 0) {
                if (retained.entries() != 1) throw new AssertionError("control did not publish a receipt");
            } else if (clock.lastWrite != trigger || retained.entries() != 0 || retained.estimatedBytes() != 0) {
                throw new AssertionError("interrupted preparation leaked or published an incomplete proof");
            }
            return clock.lastWrite;
        }
        return clock.polls;
    }
}
