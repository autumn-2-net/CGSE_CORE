// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Wide refill witnesses, real scheduler handoffs, and interrupted private builders. */
public final class RefillContinuationTest {
    private static int checks;
    private static GraphRecipe<String> r(String id, Map<String, Long> in, Map<String, Long> out) {
        return MissingMaterialExpansionTest.recipe(id, in, out);
    }
    static List<GraphRecipe<String>> alternatives(int count) {
        var recipes = new ArrayList<GraphRecipe<String>>();
        for (int i = 0; i < count; i++) recipes.add(r("r" + i, Map.of("raw", i == count - 1 ? 1L : 2L), Map.of("A", 1L)));
        recipes.add(r("finish", Map.of("A", 1L), Map.of("G", 1L))); return recipes;
    }
    static List<GraphRecipe<String>> wide(int size) {
        var costly = new LinkedHashMap<String, Long>(); var cheap = new LinkedHashMap<String, Long>();
        for (int i = 0; i < size; i++) { costly.put("raw" + i, 2L); cheap.put("raw" + i, 1L); }
        // A returned tool occurs in both halves of the support union.
        costly.put("tool", 1L); cheap.put("tool", 1L);
        var outputs = new LinkedHashMap<String, Long>(); outputs.put("A", 1L); outputs.put("tool", 1L);
        return List.of(r("costly", costly, outputs), r("cheap", cheap, outputs), r("finish", Map.of("A", 1L), Map.of("G", 1L)));
    }
    static List<GraphRecipe<String>> chain(int size) {
        var recipes = new ArrayList<GraphRecipe<String>>();
        for (int i = 0; i < size; i++) recipes.add(r("r" + i, Map.of("k" + (i + 1), 1L), Map.of("k" + i, 1L)));
        recipes.add(r("finish", Map.of("k0", 1L), Map.of("G", 1L))); return recipes;
    }
    static GraphPlan<String> suffix(List<GraphRecipe<String>> recipes) {
        return MissingMaterialExpansionTest.partial(recipes.get(recipes.size() - 1), Map.of());
    }
    private static PlanningBudget budget(long work, long bytes, AtomicBoolean cancelled) {
        return new PlanningBudget(0, work, bytes, cancelled::get, System::nanoTime);
    }
    private static CountPayments<String> expansion(GraphCompiler<String> compiler, GraphPlan<String> suffix, PlanningBudget budget) {
        return new CountPayments<>(compiler, suffix, Map.of(), Set.of(), Set.of(), true, false, budget);
    }
    private static boolean step(CountPayments<String> expansion, PlanningBudget budget) {
        var previous = expansion.result();
        boolean done = expansion.step();
        var current = expansion.result();
        if (previous != null) check(current != null, "Lost a paid bill");
        if (current != null && previous != current) {
            MissingMaterialExpansionTest.verify(current, Map.of());
            for (var option : current.alternatives()) MissingMaterialExpansionTest.verify(option, Map.of());
        }
        return done;
    }
    private static GraphPlan<String> solve(List<GraphRecipe<String>> recipes) {
        var b = budget(4_000_000, 64L << 20, new AtomicBoolean()); GraphPlan<String> plan;
        try (var e = expansion(new GraphCompiler<>(recipes), suffix(recipes), b)) {
            while (!step(e, b)) {} plan = e.result();
            var initial = new LinkedHashMap<>(plan.initialExact()); var missing = new LinkedHashMap<>(plan.missingExact());
            var counts = new LinkedHashMap<>(plan.patternTimesExact());
            check(e.step() && e.result() == plan, "Completed publication restarted"); e.close(); e.close();
            check(plan.initialExact().equals(initial) && plan.missingExact().equals(missing) && plan.patternTimesExact().equals(counts), "Close mutated transferred builders");
        }
        check(b.reservedBytes() == 0, "Completed refill retained workspace");
        MissingMaterialExpansionTest.verify(plan, Map.of()); return plan;
    }
    public static void main(String[] args) throws Exception {
        semantics(); isolation(); lifecycle();
        for (var graph : List.of(alternatives(3000), chain(2048), wide(2048))) {
            scheduler(graph, false);
            scheduler(graph, true);
        }
        System.out.println("RefillContinuationTest: assertions=" + checks);
    }
    private static void semantics() {
        var plan = solve(alternatives(12000));
        check(plan.missing().equals(Map.of("raw", 1L)), "Stopped before the best late source");
        check(plan.patternTimesExact().keySet().equals(Set.of("r11999", "finish")), "Changed stable source comparison");
        plan = solve(wide(4096));
        check(plan.missing().size() == 4097 && plan.missing().values().stream().allMatch(n -> n == 1), "Wide support comparison truncated");
        check(plan.patternTimesExact().keySet().equals(Set.of("cheap", "finish")), "Did not compare the full requirement vector");
        plan = solve(chain(4096));
        check(plan.missing().equals(Map.of("k4096", 1L)) && plan.patternTimesExact().size() == 4097, "Prefix publication lost execution steps");
        var finish = r("finish", Map.of("A", 1L), Map.of("G", 1L));
        var original = MissingMaterialExpansionTest.partial(finish, Map.of());
        var b = budget(100_000, 1L << 20, new AtomicBoolean());
        try (var e = expansion(new GraphCompiler<>(List.of(finish)), original, b)) {
            while (!step(e, b)) {}
            check(e.result().steps() == original.steps() && e.result().initialExact() == original.initialExact() &&
                    e.result().missingExact() == original.missingExact(), "Annotation rebuilt a no-prefix witness");
            check(e.result().missingBoundary("A").source() == GraphPlan.MissingSource.TERMINAL_UNDER_CURRENT_COVERAGE,
                    "No-prefix terminal boundary was not explained");
        }
        check(b.reservedBytes() == 0, "No-prefix exit leaked");
    }
    private static void immutable(Runnable change) {
        try { change.run(); throw new AssertionError("Published collection is mutable"); }
        catch (UnsupportedOperationException expected) { checks++; }
    }
    private static void isolation() {
        var plan = solve(wide(129));
        immutable(() -> plan.initialExact().put("raw0", BigInteger.TEN));
        immutable(() -> plan.missingExact().entrySet().iterator().next().setValue(BigInteger.TEN));
        immutable(() -> plan.recipes().clear());
        var sequence = (PlanStep.Sequence) plan.steps();
        immutable(() -> sequence.children().clear());
        immutable(() -> sequence.children().set(0, new PlanStep.Batch("bad", 1)));
        immutable(() -> { var it = sequence.children().iterator(); it.next(); it.remove(); });
        var children = new ArrayList<PlanStep>(sequence.children());
        var publicSequence = new PlanStep.Sequence(children); children.clear();
        check(publicSequence.equals(sequence), "Public sequence constructor stopped copying caller lists");
        try { new PlanStep.Sequence(Arrays.asList((PlanStep) null)); throw new AssertionError("Public sequence accepted null"); }
        catch (NullPointerException expected) { checks++; }
        var initial = new LinkedHashMap<>(plan.initialExact()); var missing = new LinkedHashMap<>(plan.missingExact());
        var recipes = new LinkedHashMap<>(plan.recipes()); var seeds = new LinkedHashMap<String, Long>(); seeds.put("seed", 1L);
        var copied = new GraphPlan<>("G", 1, true, plan.steps(), recipes, initial, seeds, missing, plan.result(), 0, 0);
        initial.clear(); missing.clear(); recipes.clear(); seeds.clear();
        check(copied.initialExact().equals(plan.initialExact()) && copied.missingExact().equals(plan.missingExact()) &&
                copied.recipes().equals(plan.recipes()) && copied.seeds().equals(Map.of("seed", 1L)), "Public plan retained caller maps");
    }
    private static void interrupt(CountPayments<String> search, PlanningBudget budget, AtomicBoolean signal) {
        var retained = search.result();
        long memory = budget.reservedBytes(), work = budget.nodes();
        signal.set(true);
        try { search.step(); throw new AssertionError("Ignored cancellation"); }
        catch (CancellationException expected) {
            check(search.result() == retained, "Cancellation published a partial bill");
            check(work == budget.nodes() && memory == budget.reservedBytes(), "Cancellation changed ownership");
        } finally { signal.set(false); }
    }
    private static void lifecycle() {
        var recipes = wide(193); var compiler = new GraphCompiler<>(recipes); var suffix = suffix(recipes);
        for (var warm : new boolean[] { false, true }) {
            int boundaries = 0;
            var stops = new TreeSet<Integer>();
            var signal = new AtomicBoolean();
            var b = budget(1_000_000, 4L << 20, signal);
            if (warm) {
                var prime = budget(1_000_000, 4L << 20, new AtomicBoolean());
                try (var e = expansion(compiler, suffix, prime)) { while (!step(e, prime)) {} }
                check(prime.reservedBytes() == 0, "Cache priming held search state");
            }
            // Probe every cancellation boundary in one pass. Exercise actual
            // disposal on both sides of every handoff and across memory scales.
            try (var e = expansion(compiler, suffix, b)) {
                stops.add(0);
                while (true) {
                    interrupt(e, b, signal);
                    var retained = e.result();
                    long bytes = b.reservedBytes();
                    if (step(e, b)) break;
                    if (retained != e.result() || Long.highestOneBit(bytes) != Long.highestOneBit(b.reservedBytes())) {
                        stops.add(boundaries);
                        stops.add(boundaries + 1);
                    }
                    boundaries++;
                }
                stops.add(boundaries);
            }
            check(b.reservedBytes() == 0 && boundaries > 1, "No suspension or leaked continuation");
            for (int stop : stops) {
                b = budget(1_000_000, 4L << 20, signal);
                try (var e = expansion(warm ? compiler : new GraphCompiler<>(recipes), suffix, b)) {
                    for (int i = 0; i < stop; i++) check(!step(e, b), "Cancellation boundary passed completion");
                    interrupt(e, b, signal);
                    e.close();
                }
                check(b.reservedBytes() == 0, "Cancelled retained candidates leaked");
            }
        }
        PlanningBudget b;
        for (long work : new long[] {1, 64, 512, 2048, 4096, 8192, 32768}) {
            b = budget(work, 4L << 20, new AtomicBoolean());
            try (var e = expansion(compiler, suffix, b)) {
                try { while (!step(e, b)) {} MissingMaterialExpansionTest.verify(e.result(), Map.of()); }
                catch (PlanningBudget.Exhausted expected) {
                    check(expected.limit() == PlanningBudget.Limit.SEARCH_LIMIT, "Wrong work limit");
                    if (e.result() != null) MissingMaterialExpansionTest.verify(e.result(), Map.of());
                }
            }
            check(b.reservedBytes() == 0, "Work limit leaked proposals");
        }
        for (long bytes : new long[] {1, 512, 8192, 65536, 100_000, 128_000, 160_000, 256_000, 1L << 20}) {
            b = budget(1_000_000, bytes, new AtomicBoolean());
            try (var e = expansion(compiler, suffix, b)) {
                try { while (!step(e, b)) {} MissingMaterialExpansionTest.verify(e.result(), Map.of()); }
                catch (PlanningBudget.Exhausted expected) {
                    check(expected.limit() == PlanningBudget.Limit.MEMORY_LIMIT, "Wrong memory limit");
                    if (e.result() != null) MissingMaterialExpansionTest.verify(e.result(), Map.of());
                }
                e.close();
            }
            check(b.reservedBytes() == 0 && b.peakBytes() <= bytes, "Memory limit leaked proposal workspace");
        }
    }
    private static void scheduler(List<GraphRecipe<String>> recipes, boolean cancel) throws Exception {
        var cancelled = new AtomicBoolean(); var b = budget(4_000_000, 32L << 20, cancelled);
        try (var e = expansion(new GraphCompiler<>(recipes), suffix(recipes), b)) {
            while (e.result() == null) check(!e.step(), "No observable receipt before handoff");
            long before = b.nodes(); var entered = new CountDownLatch(1); var released = new CountDownLatch(1);
            try (var scheduler = new PlanningScheduler(1, 8, 64, 1_000_000_000)) {
                var future = scheduler.submit(new PlanningScheduler.Work<GraphPlan<String>>() {
                    boolean started;
                    public boolean advance(PlanningScheduler.Slice slice) {
                        if (!started) {
                            started = true; entered.countDown();
                            try { if (!released.await(5, TimeUnit.SECONDS)) throw new AssertionError("Test handoff timed out"); }
                            catch (InterruptedException failure) { Thread.currentThread().interrupt(); throw new AssertionError(failure); }
                        }
                        while (slice.nextUncharged()) if (e.step()) return true;
                        return false;
                    }
                    public GraphPlan<String> result() { return e.result(); }
                    public void close() { e.close(); }
                }, b);
                check(entered.await(5, TimeUnit.SECONDS), "Heavy refill did not start");
                var marker = scheduler.submit(new PlanningScheduler.Work<Long>() {
                    long observed;
                    public boolean advance(PlanningScheduler.Slice slice) { observed = b.nodes() - before; if (cancel) cancelled.set(true); return true; }
                    public Long result() { return observed; }
                }, budget(1000, 1L << 20, new AtomicBoolean()));
                released.countDown();
                check(marker.get(10, TimeUnit.SECONDS) <= 64, "Refill monopolized the scheduler");
                try {
                    var plan = future.get(10, TimeUnit.SECONDS); check(!cancel && plan != null, "Cancelled refill returned a plan");
                    MissingMaterialExpansionTest.verify(plan, Map.of());
                } catch (CancellationException expected) { check(cancel, "Unexpected cancellation"); }
                catch (ExecutionException failure) { check(cancel && failure.getCause() instanceof CancellationException, "Unexpected scheduler failure " + failure); }
            } finally { released.countDown(); }
        }
        check(b.reservedBytes() == 0, "Scheduled refill leaked workspace");
    }
    private static void check(boolean value, String why) { checks++; if (!value) throw new AssertionError(why); }
}
