// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.List;
import java.util.ArrayList;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.Supplier;

/** A sibling at its limit must not turn an Error or cancellation into a retained plan. */
public final class SchedulerWaveFaultTest {
    private static Throwable root(Throwable t) {
        while ((t instanceof CompletionException || t instanceof ExecutionException) && t.getCause() != null)
            t = t.getCause();
        return t;
    }

    private static void run(String mode) throws Exception {
        boolean steal = mode.startsWith("steal"), outer = mode.startsWith("outer");
        boolean retire = mode.startsWith("retire"), early = mode.startsWith("early");
        var limit = new PlanningBudget.Exhausted(PlanningBudget.Limit.SEARCH_LIMIT);
        var fatal = new AssertionError("sibling invariant");
        var cancel = new CancellationException("sibling cancelled");
        var fault = new IllegalStateException("sibling failed");
        Throwable expected = mode.endsWith("Cancel") ? cancel : mode.endsWith("Runtime") ? fault :
                mode.endsWith("Limit") || mode.endsWith("Control") ? null : fatal;
        var calls = new AtomicInteger();
        var closes = new AtomicInteger();
        var limited = new AtomicInteger();
        var exposed = new AtomicReference<Throwable>();
        var checkpoint = new AtomicBoolean();
        // The first outer runner stops before entering its task loop. Another
        // runner still claims every advertised task, including the hard failure.
        var b = new PlanningBudget(1, 1_000_000, 1_000_000, 0, 8L << 20, () -> false, () -> {
            if (outer && !checkpoint.get() && StackWalker.getInstance().walk(frames -> frames.anyMatch(
                    f -> f.getClassName().equals(PlanningBudget.class.getName()) && f.getMethodName().equals("checkpoint"))) &&
                    checkpoint.compareAndSet(false,true)) throw limit;
            return 1L;
        },true);
        List<Supplier<Integer>> parts = new ArrayList<>();
        if (!early && !retire && !outer) {
            parts.add(() -> {
                calls.incrementAndGet();
                if (mode.endsWith("Control")) return 1;
                if (mode.endsWith("Mixed")) throw cancel;
                throw limit;
            });
        }
        parts.add(() -> {
            calls.incrementAndGet();
            if (mode.endsWith("Control")) return 2;
            if (mode.endsWith("Wrapped")) throw new CompletionException(new CompletionException(fatal));
            if (expected == cancel) throw cancel;
            if (expected == fatal) throw fatal;
            if (expected == fault) throw fault;
            throw limit;
        });
        if (outer) for (int i=0; i<2; i++) parts.add(() -> { calls.incrementAndGet(); return 3; });
        var work = new PlanningScheduler.Work<Integer>() {
            private CompletableFuture<List<Integer>> waiting;
            @Override public boolean advance(PlanningScheduler.Slice slice) {
                if (waiting == null) {
                    waiting = steal || outer ? slice.forkStealing(PlanningBudget.Phase.SOLVE,parts) : slice.fork(parts);
                    if (early) return true;
                    if (retire) throw limit;
                    return false;
                }
                // Observe both the internal projection and the final job.
                try { waiting.join(); }
                catch (RuntimeException failed) { exposed.set(root(failed)); throw failed; }
                return true;
            }
            @Override public CompletableFuture<?> waitingFor() { return waiting; }
            @Override public Integer result() { return early ? 77 : waiting.join().stream().mapToInt(i -> i).sum(); }
            @Override public Integer limited(PlanningBudget.Exhausted stopped) {
                limited.incrementAndGet();
                return 77;
            }
            @Override public void close() { closes.incrementAndGet(); }
        };
        // One worker deliberately drives both stolen tasks in submission order.
        int workers = (steal || retire || early) ? 1 : 2;
        try (var scheduler = new PlanningScheduler(workers,1,64,10_000_000)) {
            Throwable actual = null;
            Integer value = null;
            try { value = scheduler.submit(work,b).get(5,TimeUnit.SECONDS); }
            catch (ExecutionException | CancellationException failure) { actual = root(failure); }
            System.out.println(mode+" cause="+actual+" value="+value+" joined="+exposed.get()+
                    " calls="+calls.get()+" limited="+limited.get()+" closes="+closes.get());
            if (calls.get()!=parts.size() || closes.get()!=1 || scheduler.pendingRequests()!=0 || outer && !checkpoint.get())
                throw new AssertionError("Incomplete barrier or invalid fixture");
            if (expected != actual) throw new AssertionError("Wrong job outcome: "+mode,actual);
            if (expected != null && (limited.get()!=0 || !retire && !early && exposed.get()!=expected))
                throw new AssertionError("Lost primary worker fault: "+mode);
            if (expected == null && (value == null || value!=(mode.endsWith("Control")?3:77) ||
                    limited.get()!=(mode.endsWith("Control")?0:1)))
                throw new AssertionError("Control result changed: "+mode);
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 0) args = ("forkFatal forkCancel forkMixed forkRuntime forkWrapped forkLimit forkControl " +
                "stealFatal stealCancel stealMixed stealRuntime stealWrapped stealLimit stealControl " +
                "outerFatal outerCancel retireFatal retireCancel retireLimit earlyFatal earlyCancel").split(" ");
        for (String mode : args) run(mode);
    }
}
