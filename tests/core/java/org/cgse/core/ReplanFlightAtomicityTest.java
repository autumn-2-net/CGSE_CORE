// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** Interrupt a handoff with a real accepted prefix. Replay both live and saved ownership to completion. */
public final class ReplanFlightAtomicityTest {
    private int cut = -1, calls;
    private static final class IndexFault extends RuntimeException { }

    private final class Key {
        private final String id;
        Key(String id) { this.id = id; }

        @Override public int hashCode() {
            if (cut >= 0 && ++calls == cut) throw new IndexFault();
            return id.hashCode();
        }
    }

    private final Key a = new Key("A"), b = new Key("B"), e = new Key("E"),
            x = new Key("X"), y = new Key("Y"), t = new Key("T");
    private final GraphRecipe<Key> prefix = new GraphRecipe<>("prefix", "prefix",
            List.of(new GraphRecipe.Slot<>(a, 1)), Map.of(x, 1L, y, 1L));
    private final GraphRecipe<Key> old = new GraphRecipe<>("old", "old",
            List.of(new GraphRecipe.Slot<>(x, 2)), Map.of(t, 1L));
    private final GraphRecipe<Key> next = new GraphRecipe<>("new", "new", List.of(new GraphRecipe.Slot<>(x, 1),
            new GraphRecipe.Slot<>(b, 1), new GraphRecipe.Slot<>(e, 1)), Map.of(t, 1L));
    private final GraphPlan<Key> original = new GraphPlan<>(t, 1, false, new PlanStep.Sequence(List.of(
            new PlanStep.Batch("prefix", 1), new PlanStep.Batch("old", 1))), Map.of("prefix", prefix, "old", old),
            Map.of(a, 1L, x, 1L), Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
    private final GraphPlan<Key> replacement = new GraphPlan<>(t, 1, false, new PlanStep.Batch("new", 1),
            Map.of("new", next), next.inputs(), Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private final class Machine implements GraphJobRuntime.Adapter<Key> {
        final GraphRecipe<Key> expected;
        int pushes;
        long delivered, refunded;

        Machine(GraphRecipe<Key> expected) { this.expected = expected; }
        public long capacity(GraphRecipe<Key> recipe, long n) { return n; }
        public GraphJobRuntime.Outcome push(GraphRecipe<Key> recipe, long n, Map<Key, Long> inputs) {
            check(++pushes == 1 && n == 1 && expected.id().equals(recipe.id()) && expected.inputs().equals(inputs),
                    "duplicate push or wrong material");
            return GraphJobRuntime.Outcome.ACCEPTED;
        }
        public long deliver(Key key, long n) { check(key == t, "wrong delivery"); delivered += n; return n; }
        public long refund(Key key, long n) { check(key == y, "unexpected surplus"); refunded += n; return n; }
    }

    private void finish(GraphJobRuntime<Key> job, boolean installed) {
        var suffix = installed ? next : old;
        var machine = new Machine(suffix);
        // X is both a physical flight and an old external request. Only the latter is replaceable.
        check(job.inFlight().equals(prefix.executionOutputs()) && job.pendingRuns().equals(Map.of(suffix.id(), 1L))
                && job.committedRuns().equals(Map.of("prefix", 1L)), "lost flight or cursor");
        check(job.owned().equals(installed ? Map.of(b, 1L) : Map.of())
                && job.externalWaiting().equals(Map.of(installed ? e : x, 1L)), "incorrect custody");
        check(job.accept(e, 1, false) == (installed ? 1 : 0) && job.accept(y, 1, false) == 1
                && job.accept(x, 2, false) == (installed ? 1 : 2) && job.accept(x, 1, false) == 0, "wrong receipts");
        check(job.tick(machine, 1, 1, () -> 0L) == 1 && machine.pushes == 1, "suffix stalled");
        check(job.accept(t, 1, false) == 1, "lost product");
        for (int i = 2; i < 16 && !job.finished(); i++) job.tick(machine, i, 8, () -> 0L);
        check(job.state() == GraphJobRuntime.State.COMPLETED && machine.delivered == 1 && machine.refunded == 1
                && job.inFlight().isEmpty() && job.owned().isEmpty() && job.expected().isEmpty()
                && job.externalWaitingExact().isEmpty(), "lost or duplicated material");
    }

    private int replay(GraphJobRuntime.Backend backend, boolean begin, int at) {
        var job = new GraphJobRuntime<>(original, Map.of(a, 1L), Map.of(x, 1L), Map.of(), backend);
        var machine = new Machine(prefix);
        check(job.tick(machine, 0, 1, () -> 0L) == 1 && machine.pushes == 1, "prefix not accepted");
        var checkpoint = begin ? null : job.beginReplan();
        job.drainChangedKeys();
        var before = job.snapshot();
        long version = job.version();
        var extra = Map.of(b, 1L);
        var supply = Map.of(e, 1L);
        boolean installed = false, failed = false;
        calls = 0;
        cut = at;
        try {
            if (begin) checkpoint = job.beginReplan();
            else installed = job.replaceSuffix(checkpoint.epoch(), replacement, extra, supply);
        } catch (IndexFault expected) {
            failed = true;
        } finally {
            cut = -1;
        }
        check(calls >= at && (begin || installed || at != 0), "missed hook or failed control");
        if (failed || !begin && !installed) {
            // The caller returns B on failure and may resume the old suffix.
            check(job.version() == version && job.snapshot().equals(before) && job.drainChangedKeys().isEmpty(),
                    "partial handoff at " + at);
            if (begin) checkpoint = job.beginReplan();
        }
        if (installed) check(job.drainChangedKeys().containsAll(Set.of(x, b, e)), "missing material notifications");
        check(job.replanCurrent(checkpoint.epoch()) != installed, "lost or stale checkpoint");
        if (!installed) job.abortReplan(checkpoint.epoch(), "");
        finish(new GraphJobRuntime<>(job.snapshot()), installed);
        finish(job, installed);
        return calls;
    }

    public static void main(String[] args) {
        for (var backend : GraphJobRuntime.Backend.values()) for (boolean begin : new boolean[]{true, false}) {
            var probe = new ReplanFlightAtomicityTest();
            probe.replay(backend, begin, 0); // populate any lazy plan caches
            int count = probe.replay(backend, begin, 0);
            check(count > 0, "no injection points");
            for (int at = 1; at <= count; at++) probe.replay(backend, begin, at);
        }
    }
}
