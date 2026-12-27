// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;

/** A completed exceptional join may not hide a verified conditional bill.
 * First try raw -> T, then a short or long route from the supplied ore.
 * No private state or candidate is written by the fixture. */
public final class SettledWaveReceiptTest {
    private static final class Probe extends IllegalStateException {}
    private static final class Fatal extends Error {}

    private static final class Clock implements LongSupplier {
        final String mode;
        final AtomicBoolean fired = new AtomicBoolean();
        final ThreadLocal<Integer> count = ThreadLocal.withInitial(() -> 0);
        PlanningBudget budget;
        GraphPlanningWork<String> owner;
        volatile boolean paid;
        Clock(String mode) { this.mode = mode; }

        @Override public long getAsLong() {
            if (budget == null || fired.get()) return 1;
            if (owner == null) return 1;
            boolean worker = mode.startsWith("early") || mode.endsWith("Wave");
            if (worker) {
                int call = count.get() + 1;
                count.set(call);
                if ((call & 7) != 0) return 1;
            }
            var retained = owner.latest().plan();
            boolean receipt = retained != null && retained.conditionalPreview();
            if (!worker && !receipt) return 1;

            // Fail a real parallel edge worker or the next coordinator
            // dispatch. A local scratch refusal need not stop the search.
            var type = worker ? GraphCompilation.class : PlanningBudget.class;
            String operation = worker ? "collectEdges" : "dispatch";
            boolean reached = false;
            for (var frame : Thread.currentThread().getStackTrace()) {
                if (frame.getClassName().equals(type.getName()) && frame.getMethodName().equals(operation)) {
                    reached = true;
                    break;
                }
            }
            if (!reached) return 1;
            if (fired.compareAndSet(false, true)) {
                paid = receipt;
                if (mode.startsWith("control")) return 1;
                if (mode.startsWith("memory")) throw new PlanningBudget.Exhausted(PlanningBudget.Limit.MEMORY_LIMIT);
                if (mode.startsWith("cancel")) throw new CompletionException(new CancellationException("wave"));
                if (mode.startsWith("fatal")) throw new CompletionException(new Fatal());
                if (mode.startsWith("wrapped")) throw new CompletionException(new Probe());
                throw new Probe();
            }
            return 1;
        }
    }

    private static GraphRecipe<String> row(String id, String input, String output) {
        return new GraphRecipe<>(id,id,List.of(new GraphRecipe.Slot<>(input,1)),Map.of(output,1L));
    }

    private static void test(String mode) throws Exception {
        var rows = new ArrayList<GraphRecipe<String>>();
        if (!mode.startsWith("early")) rows.add(row("direct","raw","T"));
        String prev = "ore";
        // Both straight chains can now finish in the supply pass. Retain
        // both controls. Add a reversible stage to exercise a real parallel
        // edge scan after the direct route has published its receipt.
        boolean wave = mode.endsWith("Wave");
        int stages = wave || mode.equals("controlLong") ? 17_000 : 520;
        for (int i = 1; i <= stages; i++) {
            String next = i == stages ? "T" : "m" + i;
            rows.add(row("p" + i,prev,next));
            if (wave && i == 2) rows.add(row("return", next, prev));
            prev = next;
        }
        var pool = new PlanningMemory(128L<<20);
        var clock = new Clock(mode);
        var b = new PlanningBudget(1,2_000_000,2_000_000,8192,128L<<20,()->false,clock).memory(pool);
        clock.budget = b;
        var compiler = new GraphCompiler<>(rows);
        var work = new GraphPlanningWork<>(compiler,"T",1,Map.of("ore",1L),false,true,b)
                .catalysts(CatalystPolicy.MINIMAL);
        clock.owner = work;
        try (var scheduler = new PlanningScheduler(2,1,128,2_000_000)) {
            GraphPlan<String> plan = scheduler.submit(work,b).get(15,TimeUnit.SECONDS);
            if (!clock.fired.get() || !clock.paid)
                throw new AssertionError("No paid wave boundary " + b.diagnostics());
            if (mode.startsWith("control")) {
                PlanVerifier.verify(plan);
                if (!plan.feasible() || !plan.initialExact().equals(Map.of("ore",BigInteger.ONE)))
                    throw new AssertionError("Normal route not recovered: " + plan.result());
            } else {
                if (mode.startsWith("cancel") || mode.startsWith("fatal") || mode.startsWith("early"))
                    throw new AssertionError("Mandatory failure hidden");
                if (!plan.conditionalPreview() || !plan.missingExact().equals(Map.of("raw",BigInteger.ONE))
                    || !plan.patternTimesExact().equals(Map.of("direct",BigInteger.ONE)) || work.originalProofComplete())
                    throw new AssertionError("Lost or overstated preview " + plan.result() + " " + plan.missingExact());
                PlanVerifier.verify(plan.fundedForVerification());
                if (work.result() != plan) throw new AssertionError("Receipt not stable");
            }
        } catch (ExecutionException | CancellationException e) {
            Throwable t = e;
            while ((t instanceof ExecutionException || t instanceof CompletionException) && t.getCause() != null) t = t.getCause();
            if (clock.fired.get() && !clock.paid && mode.startsWith("early") && t instanceof Probe) return;
            if (clock.paid && mode.startsWith("cancel") && t instanceof CancellationException) return;
            if (clock.paid && mode.startsWith("fatal") && t instanceof Fatal) return;
            throw e;
        } finally {
            if (b.reservedBytes()!=0 || pool.used()!=0 || compiler.cacheMetrics().activeSearches()!=0)
                throw new AssertionError("Ownership leak");
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 0) args = "control fault wrapped memory early cancel fatal controlLong controlWave faultWave wrappedWave memoryWave cancelWave fatalWave".split(" ");
        for (String mode : args) test(mode);
    }
}
