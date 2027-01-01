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

    private static final class Clock implements LongSupplier, PlanningScheduler.Work<GraphPlan<String>> {
        final String mode;
        final AtomicBoolean fired = new AtomicBoolean();
        final ThreadLocal<Boolean> coordinator = ThreadLocal.withInitial(() -> false);
        volatile boolean active;
        GraphPlanningWork<String> owner;
        volatile boolean paid;
        Clock(String mode) { this.mode = mode; }

        @Override public boolean advance(PlanningScheduler.Slice slice) {
            coordinator.set(true);
            active = true;
            try { return owner.advance(slice); }
            finally { coordinator.remove(); }
        }
        @Override public CompletableFuture<?> waitingFor() { return owner.waitingFor(); }
        @Override public GraphPlan<String> result() { return owner.result(); }
        @Override public GraphPlan<String> limited(PlanningBudget.Exhausted stop) { return owner.limited(stop); }
        @Override public void close() { owner.close(); }

        @Override public long getAsLong() {
            if (!active || fired.get()) return 1;
            boolean worker = mode.startsWith("early") || mode.endsWith("Wave");
            // Worker partitions use the joined order's account outside the
            // coordinator visit. Check service ownership across thread changes.
            if (worker == coordinator.get()) return 1;
            var retained = owner.latest().plan();
            boolean receipt = retained != null && retained.status().conditionalPreview();
            if (!receipt && !mode.startsWith("early")) return 1;
            if (fired.compareAndSet(false, true)) {
                paid = receipt;
                if (mode.startsWith("control")) return 1;
                if (mode.startsWith("memory")) throw new PlanningBudget.Exhausted(PlanningStatus.Stop.MEMORY_LIMIT);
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
        // The unpinned control can settle by ordinary stock allocation.
        // Keep it alongside the reversible route with an explicit reserve.
        boolean wave = mode.endsWith("Wave") || mode.equals("controlCycle");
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
        var compiler = new GraphCompiler<>(rows);
        // An explicit reserve forces the complete domain to validate
        // inventory even if a cheaper solver can settle the unpinned route.
        boolean pinned = mode.endsWith("Wave");
        var stock = pinned ? Map.of("ore",1L, "kept",1L) : Map.of("ore",1L);
        var required = pinned ? Map.of("kept",1L) : Map.<String, Long>of();
        var work = new GraphPlanningWork<>(compiler,"T",1,stock,Set.of(),required,false,true,b)
                .catalysts(CatalystPolicy.MINIMAL);
        clock.owner = work;
        boolean timedOut = false;
        try (var scheduler = new PlanningScheduler(2,1,128,2_000_000)) {
            GraphPlan<String> plan = scheduler.submit(clock,b).get(15,TimeUnit.SECONDS);
            if (!clock.fired.get() || !clock.paid)
                throw new AssertionError("No paid wave boundary " + b.diagnostics());
            if (mode.startsWith("control")) {
                if (plan.status().conditionalPreview()) {
                    PlanVerifier.verify(plan.fundedForVerification());
                    throw new AssertionError("Expected funded route for " + mode + ", got " + plan.status() +
                            " with " + plan.missingExact());
                }
                PlanVerifier.verifyRuntimeInventory(plan);
                var expected = pinned ? Map.of("ore", BigInteger.ONE, "kept", BigInteger.ONE) : Map.of("ore", BigInteger.ONE);
                if (!plan.status().executable() || !plan.initialExact().equals(expected))
                    throw new AssertionError("Normal route not recovered: " + plan.status());
            } else {
                if (mode.startsWith("cancel") || mode.startsWith("fatal") || mode.startsWith("early"))
                    throw new AssertionError("Mandatory failure hidden");
                if (!plan.status().conditionalPreview() || !plan.missingExact().equals(Map.of("raw",BigInteger.ONE))
                    || !plan.patternTimesExact().equals(Map.of("direct",BigInteger.ONE)) || work.originalProofComplete())
                    throw new AssertionError("Lost or overstated preview " + plan.status() + " " + plan.missingExact());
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
        } catch (TimeoutException slow) {
            timedOut = true;
            throw new AssertionError("Timeout " + mode + " " + b.diagnostics(), slow);
        } finally {
            if (!timedOut && (b.reservedBytes() != 0 || pool.used() != 0 || compiler.cacheMetrics().activeSearches() != 0))
                throw new AssertionError("Ownership leak " + mode + " " + b.diagnostics());
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 0) args = "control fault wrapped memory early cancel fatal controlLong controlCycle controlWave faultWave wrappedWave memoryWave cancelWave fatalWave".split(" ");
        // A missed long route must not skip the cancellation and
        // fault-injection checks that follow it.
        AssertionError failures = null;
        for (String mode : args) {
            try { test(mode); }
            catch (AssertionError failure) {
                if (failures == null) failures = failure;
                else failures.addSuppressed(failure);
            }
        }
        if (failures != null) throw failures;
    }
}
