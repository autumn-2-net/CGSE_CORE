// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/**
 * Both count suppliers have drained before the next coordinator slice.
 * One returned a complete, physically verified plan, one failed verification.
 * If the order deadline expires between these events, result discovery now
 * starts at graph.limited, not at integer.step. Neither should lose the plan.
 */
public final class CountWorkerReceiptTest {
    static final class Failure extends RuntimeException {}
    static final class Fatal extends Error {}
    static final class Probe {
        final String mode;
        final AtomicBoolean fired = new AtomicBoolean();
        volatile boolean expired;
        Probe(String mode) { this.mode = mode; }
        void fire() {
            if (fired.get() || mode.startsWith("plain") || mode.startsWith("deadline")) return;
            for (var at : Thread.currentThread().getStackTrace()) {
                if (at.getClassName().equals(PlanVerification.class.getName()) &&
                        at.getMethodName().equals("verifyKeys") && fired.compareAndSet(false, true)) {
                    if (mode.startsWith("cancel")) throw new CompletionException(new CancellationException("sibling"));
                    if (mode.startsWith("fatal")) throw new CompletionException(new Fatal());
                    throw new Failure();
                }
            }
        }
    }
    record Key(int id, Probe probe) {
        @Override public int hashCode() { if (id == 1) probe.fire(); return id; }
    }
    static <T> T read(Object o, String name) throws ReflectiveOperationException {
        var f = o.getClass().getDeclaredField(name);
        f.setAccessible(true);
        @SuppressWarnings("unchecked") T t = (T) f.get(o);
        return t;
    }
    static void set(Object o, String name, Object value) throws ReflectiveOperationException {
        var f = o.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(o,value);
    }
    static void propose(IntegerCountBranch<Key> branch, String id) {
        var n = new BigInteger[branch.model.recipes.size()];
        if (n.length < 17) throw new AssertionError("need parallel admission");
        Arrays.fill(n, BigInteger.ZERO);
        for (int i = 0; i < n.length; i++) if (branch.model.recipes.get(i).id().equals(id)) n[i] = BigInteger.ONE;
        if (!Arrays.asList(n).contains(BigInteger.ONE)) throw new AssertionError("unbound proposal");
        branch.compiledCandidate(n, new PlanStep.Batch(id,1));
    }
    static void run(String mode) throws Exception {
        boolean late = !mode.startsWith("plain") && !mode.startsWith("fault");
        var probe = new Probe(mode);
        var budget = new PlanningBudget(1, 1_000_000, 1_000_000, 0, 64L << 20,
                () -> false, () -> probe.expired ? 1_000_001L : 1L, !mode.endsWith("old"));
        var t = new Key(0,probe);
        var recipes = new ArrayList<GraphRecipe<Key>>();
        var stock = new LinkedHashMap<Key,Long>();
        for (int i = 1; i <= 17; i++) {
            var raw = new Key(i,probe);
            recipes.add(new GraphRecipe<>("r"+i,"r"+i, List.of(new GraphRecipe.Slot<>(raw,1)),Map.of(t,1L)));
            if (!mode.startsWith("empty") || i != 2) stock.put(raw,1L);
        }
        var compiler = new GraphCompiler<>(recipes);
        var graph = new GraphPlanningWork<>(compiler,t,1,stock,false,true,budget);
        var owner = new IntegerCountSearch<>(compiler,t,1,stock,Map.of(),Set.of(),Set.of(),false,true,
                budget,System.nanoTime(),null,false);
        Deque<IntegerCountBranch<Key>> queue = read(owner,"pending");
        var bad = queue.getFirst();
        var good = new IntegerCountBranch<>(bad.model,bad.execution,t,1,stock,Map.of(),Set.of(),false,true,
                budget,System.nanoTime(),List.of());
        propose(bad,"r1");
        propose(good,"r2");
        if (mode.startsWith("reverse")) queue.addFirst(good); else queue.addLast(good);
        set(graph,"countSearch",owner);
        set(graph,"phase",14);
        var waiting = new AtomicBoolean();
        var limited = new AtomicBoolean();
        var job = new PlanningScheduler.Work<GraphPlan<Key>>() {
            public boolean advance(PlanningScheduler.Slice slice) {
                if (waiting.get() && late) probe.expired = true;
                return graph.advance(slice);
            }
            public CompletableFuture<?> waitingFor() {
                var next = graph.waitingFor();
                if (next != null) waiting.set(true);
                return next;
            }
            public GraphPlan<Key> result() { return graph.result(); }
            public GraphPlan<Key> limited(PlanningBudget.Exhausted stop) {
                limited.set(true);
                return graph.limited(stop);
            }
            public void close() { graph.close(); }
        };
        GraphPlan<Key> result = null;
        Throwable stopped = null;
        try (var scheduler = new PlanningScheduler(2,1,4096,10_000_000)) {
            try { result = scheduler.submit(job,budget).get(10,TimeUnit.SECONDS); }
            catch (ExecutionException | CancellationException stop) { stopped = PlanRetention.cause(stop); }
        }
        if (!waiting.get() || (!mode.startsWith("plain") && !mode.startsWith("deadline") && !probe.fired.get()))
            throw new AssertionError("did not reach worker check",stopped);
        if (budget.reservedBytes()!=0) throw new AssertionError("leak");
        if (mode.startsWith("cancel") || mode.startsWith("fatal") || mode.startsWith("empty")) {
            if (mode.startsWith("cancel") && stopped instanceof CancellationException ||
                    mode.startsWith("fatal") && stopped instanceof Fatal ||
                    mode.startsWith("empty") && stopped instanceof Failure && owner.result()==null) return;
            throw new AssertionError("hard stop or mandatory failure lost",stopped);
        }
        if (late != limited.get() || good.state!=IntegerCountBranch.State.FOUND ||
                result==null || !result.feasible() || !result.missingExact().isEmpty() || stopped!=null ||
                probe.fired.get() && !result.patternTimesExact().equals(Map.of("r2",BigInteger.ONE)))
            throw new AssertionError("verified sibling not published",stopped);
        PlanVerifier.verify(result);
    }
    public static void main(String[] args) throws Exception {
        if (args.length==0) args="plain deadline fault late lateold reverse cancel fatal empty".split(" ");
        for (var mode:args) run(mode);
    }
}
