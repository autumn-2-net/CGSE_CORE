// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.ToLongFunction;

/** Shared capacity is a wake hint. Only a fresh preflight can authorize a push. */
public final class JitProviderPoolTest implements GraphJobRuntime.Adapter<String> {
    private enum Hint { SHARED, REBOUND, VETO, FAILED, STALE, UNSUPPORTED }
    private final Hint mode;
    private final Object first = new Object() {
        @Override public int hashCode() { throw new AssertionError("pool identity escaped"); }
        @Override public boolean equals(Object other) { throw new AssertionError("token compared by value"); }
    };
    private final Object second = new Object();
    private final GraphJobRuntime<String> job;
    private int probes, paid;
    private boolean busy, granted, secondSlot;

    private JitProviderPoolTest(Hint mode, int width) {
        this.mode = mode;
        var steps = new ArrayList<PlanStep>();
        var rules = new LinkedHashMap<String, GraphRecipe<String>>();
        for (int i = 0; i < width; i++) {
            String id = "job" + i;
            rules.put(id, new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>("raw", 1)),
                    Map.of("out", 1L, "remainder", 2L)));
            steps.add(new PlanStep.Batch(id, 1));
        }
        var plan = new GraphPlan<>("out", width, false, new PlanStep.Sequence(steps), rules,
                Map.of("raw", (long) width), Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        job = new GraphJobRuntime<>(plan, plan.initial(), Map.of(), Map.of(), GraphJobRuntime.Backend.JIT_GRAPH);
    }

    public static void main(String[] args) {
        for (Hint mode : Hint.values()) new JitProviderPoolTest(mode, 2).completion();
        new JitProviderPoolTest(Hint.SHARED, 512).competition();
        for (boolean crossDeadline : new boolean[]{false, true})
            new JitProviderPoolTest(Hint.SHARED, 4).splitReleases(crossDeadline);
        fairness();
        alarms();
        stolenSlot();
        independentReleases();
        pausedSink(true);
        pausedSink(false);
        collision(true);
        collision(false);
        funding();
        completedLot();
        singleUse();
        mixed();
        System.out.println("JitProviderPoolTest PASS");
    }

    private static void fairness() {
        var queue = new JitFlowQueue();
        queue.add(0, 1);
        for (int i = 1; i < 128; i++) queue.add(i, 100);
        for (int i = 0; i < 12; i++) {
            check(queue.pollProvider() != 0, "priority never favored a funded lot");
            queue.add(128 + i, 100);
        }
        check(queue.pollProvider() == 0, "oldest binding starved under sustained load");
    }

    private static void stolenSlot() {
        var pool = new Object();
        for (boolean same : new boolean[]{true, false}) {
            var queue = new JitRetryQueue();
            queue.schedule(3, 0, 5, 0, pool, 1);
            check(queue.poolReturned(1, pool) == 3, "first completion");
            queue.selected(3, 1);
            var busy = same ? pool : new Object();
            queue.schedule(3, 1, 6, 0, busy, 1);
            check(queue.nextDue() == 5 && queue.due(2) == -1, "busy probe changed deadline");
            if (same) {
                check(queue.poolReturned(2, pool) == 3, "second completion lost after stolen slot");
                queue.selected(3, 2);
                queue.clear(3, true);
                check(!queue.watchingPools() && queue.due(6) == -1, "duplicate timer after acceptance");
            } else {
                check(queue.poolReturned(2, pool) == -1 && queue.poolReturned(3, busy) == -1 &&
                        queue.due(4) == -1 && queue.due(5) == 3, "rebound pool inherited an early probe");
            }
        }
    }

    private static void independentReleases() {
        var pool = new Object();
        for (boolean inline : new boolean[]{false, true}) {
            var queue = new JitRetryQueue();
            for (int node = 1; node <= 3; node++)
                queue.schedulePool(node, 0, 5, pool, 1, false, inline);
            int first = inline ? queue.due(1) : queue.poolReturned(1, pool);
            check(first == 1, "first turn");
            if (!inline) {
                check(queue.promoteNext(first) == 2, "paired producer");
                queue.clear(first, false);
                first = 2;
            }
            queue.selected(first, 1);
            queue.schedule(first, 1, 6, 0, pool, 1);
            int peer = queue.poolReturned(2, pool);
            check(peer == first + 1, "lost independent waiter");
            queue.selected(peer, 2);
            queue.schedule(peer, 2, 7, 0, pool, 5);
            if (inline) {
                int other = queue.poolReturned(3, pool);
                check(other == 3 || other == peer, "third slot");
                if (other == peer) peer = 3;
                queue.clear(other, true);
            }
            check(queue.poolReturned(4, pool) == peer, "unrelated probe inherited a borrowed deadline");
            queue.clear(peer, true);
            check(queue.due(4) == -1 && queue.due(5) == first && queue.due(5) == -1,
                    "speculative probe left its original alarm");
        }
    }

    private static void alarms() {
        var queue = new JitFlowQueue();
        queue.add(1, 1);
        queue.add(2, 3);
        queue.add(3, 2);
        check(queue.peek(true) == 2 && queue.peek(false) == 1 && queue.poll(true) == 2, "preview changed rank");
        check(queue.peek(true) == 1 && queue.poll(true) == 1 && queue.poll(true) == 3, "FIFO turn lost");
        check(queue.peek(true) == -1, "empty preview");

        var pool = new Object();
        var retries = new JitRetryQueue();
        retries.schedule(1, 0, 5, 0, pool, 10);
        retries.schedule(2, 0, 5, 0, pool, 1);
        check(retries.poolReturned(40, pool) == 1 && retries.nextOnReleasedPool(1) == 2, "wrong release");
        retries.schedule(3, 1, 6, 0, pool, 2);
        check(retries.nextOnReleasedPool(1) == -1 && retries.due(5) == -1, "stale release after renewal");
        check(retries.due(6) == 3 && !retries.releasedOnDuePool(1), "renewed alarm inherited priority");
        check(retries.due(6) == 2 && !retries.watchingPools(), "lost waiter");

        retries.schedule(4, 6, 11, 0, pool, 10);
        retries.schedule(5, 6, 11, 0, pool, 2);
        check(retries.poolReturned(41, pool) == 4 && retries.promoteNext(4) == 5, "missing producer");
        retries.selected(5, 7);
        retries.schedule(5, 7, 12, 0, pool, 2);
        check(!retries.watchingPools() && retries.due(10) == -1 && retries.due(11) == 5,
                "rejected early producer lost its original retry");
    }

    // Two unsuccessful timer probes give the oldest member the next
    // release. Finishing a source ahead of a sink must neither lose the
    // sink on refusal nor let both spend the single advertised slot.
    private static void pausedSink(boolean accept) {
        var finish = new GraphRecipe<>("finish", "P", List.of(new GraphRecipe.Slot<>("x", 1)), Map.of("out", 1L));
        var source = new GraphRecipe<>("source", "Q", List.of(new GraphRecipe.Slot<>("x", 1)), Map.of("y", 1L));
        var renew = new GraphRecipe<>("renew", "R", List.of(new GraphRecipe.Slot<>("y", 1)), Map.of("x", 2L));
        var steps = new PlanStep.Repeat(new PlanStep.Sequence(List.of(new PlanStep.Batch("finish", 1),
                new PlanStep.Batch("source", 1), new PlanStep.Batch("renew", 1))), 4);
        var recipes = new LinkedHashMap<String, GraphRecipe<String>>();
        for (var rule : List.of(finish, source, renew)) recipes.put(rule.id(), rule);
        var plan = new GraphPlan<>("out", 4, false, steps, recipes,
                Map.of("x", 2L), Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        PlanVerifier.verify(plan);
        PlanVerifier.verifyRuntimeInventory(plan);
        var pool = new Object();
        ToLongFunction<String> held = key -> key.equals("x") ? 2L : 0L;
        var scheduler = new JitGraphScheduler<>(plan, steps, plan.patternTimesExact(), held);
        scheduler.timing.tick(0, true);
        scheduler.seedWindows(Map.of(), Map.of(), Map.of(), held);
        check(scheduler.poll(0, held, held).recipe().equals("finish"), "wrong initial order");
        scheduler.retryPool(5, pool, 1);
        for (int tick : new int[]{0, 5, 10}) {
            check(scheduler.poll(tick, held, held).recipe().equals("source"), "source not probed");
            scheduler.retryPool(tick + 5, pool, 1);
        }
        scheduler.poolReturned(20, pool);
        check(scheduler.poll(11, held, held).recipe().equals("source"), "producer lost the open slot");
        if (accept) {
            ToLongFunction<String> left = key -> key.equals("x") ? 1L : 0L;
            scheduler.accepted(1, left);
            check(scheduler.poll(11, left, left) == null, "release used twice");
            scheduler.poolReturned(21, pool);
            check(scheduler.poll(12, left, left).recipe().equals("finish"), "sink lost its turn");
        } else {
            scheduler.retryPool(16, pool, 1);
            check(scheduler.poll(11, held, held).recipe().equals("finish"), "failed handoff left slot idle");
            scheduler.retryPool(16, pool, 1);
            check(scheduler.poll(14, held, held) == null, "duplicate handoff");
            // Both probes inherit the original deadline. Ties use node order.
            check(scheduler.poll(15, held, held).recipe().equals("finish"), "sink lost deadline");
            scheduler.retry(20);
            check(scheduler.poll(15, held, held).recipe().equals("source"), "source lost deadline");
            scheduler.retry(20);
            check(scheduler.poll(15, held, held) == null, "duplicate timer");
        }
    }

    private static void collision(boolean intelligent) {
        var source = new GraphRecipe<>("source", "a", List.of(new GraphRecipe.Slot<>("raw", 1)), Map.of("feed", 1L));
        var join = new GraphRecipe<>("join", "b", List.of(new GraphRecipe.Slot<>("feed", 1),
                new GraphRecipe.Slot<>("side", 1)), Map.of("out", 1L));
        var steps = new PlanStep.Sequence(List.of(new PlanStep.Batch("source", 1), new PlanStep.Batch("join", 2)));
        var stock = Map.of("feed", 1L, "raw", 1L, "side", 2L);
        var plan = new GraphPlan<>("out", 2, false, steps, Map.of("source", source, "join", join),
                stock, Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        ToLongFunction<String> held = key -> stock.getOrDefault(key, 0L);
        var scheduler = new JitGraphScheduler<>(plan, steps, plan.patternTimesExact(), held);
        scheduler.timing.tick(0, intelligent);
        scheduler.seedWindows(Map.of(), Map.of(), Map.of(), key -> key.equals("side") ? 0 : held.applyAsLong(key));
        var pool = new Object();
        check(scheduler.poll(0, held, held).recipe().equals("source"), "initial probe");
        scheduler.retryPool(5, pool, 1);
        scheduler.resourceChanged("side");
        check(scheduler.poll(0, held, held).recipe().equals("join"), "join did not wake");
        scheduler.retryPool(5, pool, 1);
        scheduler.poolReturned(99, pool);
        check(scheduler.poll(5, held, held).recipe().equals(intelligent ? "source" : "join"), "wrong slot winner");
        scheduler.retry(10);
        check(scheduler.poll(5, held, held).recipe().equals(intelligent ? "join" : "source"), "refusal lost peer");
        scheduler.retry(10);
        check(scheduler.poll(5, held, held) == null, "duplicate release");
    }

    private static void funding() {
        var source = new GraphRecipe<>("source", "a", List.of(new GraphRecipe.Slot<>("side", 2)), Map.of("feed", 3L));
        var join = new GraphRecipe<>("join", "b", List.of(new GraphRecipe.Slot<>("feed", 4),
                new GraphRecipe.Slot<>("side", 1)), Map.of("out", 1L));
        check(JitGraphScheduler.growsJoin(source, 2, join, 4, "feed", Map.of("feed", 5L, "side", 6L)::get, false),
                "partial input remainder ignored");
        check(!JitGraphScheduler.growsJoin(source, 2, join, 4, "feed", Map.of("feed", 5L, "side", 5L)::get, false),
                "same stock paid twice");
        check(!JitGraphScheduler.growsJoin(source, 1, join, 3, "feed", Map.of("feed", 5L, "side", 6L)::get, true),
                "one payment cannot finish the lot");
        check(!JitGraphScheduler.growsJoin(source, 1, join, Long.MAX_VALUE, "feed",
                Map.of("feed", Long.MAX_VALUE, "side", Long.MAX_VALUE)::get, false), "full output buffer");
        check(JitGraphScheduler.growsJoin(source, 1, join, 2, "feed", Map.of("feed", 5L, "side", 4L)::get, true),
                "affordable final lot");
        check(!JitGraphScheduler.growsJoin(source, Long.MAX_VALUE, join, 4, "feed",
                Map.of("feed", 5L, "side", Long.MAX_VALUE)::get, false), "producer cost overflow");
    }

    private static void completedLot() {
        var timing = new JitPoolTiming<String>();
        timing.tick(1, true);
        var out = Map.of("out", 2L);
        timing.confirmed(out, out, 0, 2, 4);
        check(!timing.completedLot("out", 0, 2), "unfinished batch");
        timing.drained("out");
        check(timing.completedLot("out", 0, 2) && !timing.completedLot("out", 1, 2), "wrong stage profile");
        timing.confirmed(out, out, 0, 1, 3);
        timing.confirmed(out, out, 0, 1, 2);
        timing.drained("out");
        check(!timing.completedLot("out", 0, 2), "two grants treated as one");
    }

    private int tick(int tick) {
        return job.tick(this, tick, 1024, () -> 0);
    }

    private void completion() {
        check(tick(0) == 1 && probes == 2, "setup");
        if (mode == Hint.STALE) {
            check(job.held("raw") == 1 && job.waiting("out") == 0 && paid == 1, "stale hint committed");
            return;
        }
        check(job.accept("out", 1, false) == 1 && job.accept("remainder", 1, false) == 1, "partial return");
        check(job.accept("remainder", 1, true) == 1 && tick(1) == 0 && probes == 2, "early wake");
        busy = false;
        check(job.accept("remainder", 1, false) == 1, "final return");
        if (mode == Hint.SHARED) check(tick(2) == 1 && probes == 3, "pool was not released");
        else check(tick(2) == 0 && probes == 2 && tick(5) == 1, "veto or timer ignored " + mode);
        check(paid == 2 && job.held("raw") == 0, "payment");
    }

    private void competition() {
        check(tick(0) == 1 && probes == 512, "initial capacity");
        for (int t = 1; t <= 20; t++) check(tick(t) == 0, "paid on busy");
        check(probes == 516, "busy checks multiplied by number of bindings " + probes);
        for (int i = 1; i <= 512; i++) {
            busy = false;
            check(job.accept("out", 1, false) == 1 && job.accept("remainder", 2, false) == 2, "return");
            check(tick(20 + i) == (i == 512 ? 0 : 1), "empty slot " + i);
        }
        check(paid == 512 && job.expected().isEmpty() && job.held("raw") == 0, "lost shared work");
    }

    private void splitReleases(boolean crossDeadline) {
        secondSlot = true;
        check(tick(0) == 2 && paid == 2 && busy, "parallel grant");
        // A returns its product, B its remainders. FIFO pays one owner,
        // but each lane still owes at least one key.
        check(job.accept("out", 1, false) == 1 && job.accept("remainder", 2, false) == 2, "first halves");
        check(tick(1) == 0 && job.held("raw") == 2 && paid == 2, "unpaid capacity");
        if (crossDeadline) check(tick(5) == 0 && paid == 2, "timer while occupied");
        int release = crossDeadline ? 6 : 2;
        busy = false;
        secondSlot = true;
        check(job.accept("remainder", 2, false) == 2 && job.accept("out", 1, false) == 1, "last halves");
        int checked = probes;
        check(job.tick(this, release, 0, () -> 0) == 0 && probes == checked, "zero grant");
        check(tick(release) == 2 && probes == checked + 2 && paid == 4 && busy, "stranded shared slot");
        check(job.accept("out", 2, false) == 2 && job.accept("remainder", 4, false) == 4, "last wave");
        check(tick(release + 1) == 0 && job.finished() && job.owned().isEmpty() && job.expected().isEmpty(),
                "residual credit became a dispatch");
    }

    private static void singleUse() {
        var q = new JitRetryQueue();
        var pools = new Object[]{new Object(), new Object()};
        for (int i = 0; i < pools.length; i++) {
            Object pool = pools[i];
            for (int k = 0; k < 4; k++) q.schedule(4 * i + k, 0, 5, 0, pool, 1);
            for (int j = 0; j < 2; j++) {
                int n = q.poolReturned(10 + i * 2 + j, pool);
                q.selected(n, j + 1);
                if (j == 0) q.schedule(n, 1, 6, 0, pool, 1);
                else {
                    q.clear(n, true);
                    q.accepted(pool, 2);
                }
            }
        }
        int left = q.afterGrant(2);
        int right = q.afterGrant(2);
        check(left >= 0 && right >= 0 && left / 4 != right / 4 && q.afterGrant(2) < 0, "shared recheck");
        q.selected(left, 2);
        q.schedule(left, 2, 7, 0, pools[left / 4], 1);
        q.selected(right, 2);
        q.clear(right, true);
        q.accepted(pools[right / 4], 2);
        check(q.afterGrant(2) < 0 && q.due(4) < 0 && q.nextDue() == 5, "unbounded hint or stale alarm");
    }

    private static void mixed() {
        // FIFO receipt accounting does not identify the machine when pools differ.
        var debt = new OutputObligations<String>(Map.of());
        var seen = new ArrayList<Long>();
        var observer = new OutputObligations.ReturnObserver<String>() {
            public void returned(long id, String key, long amount) {}
            public void completed(long owner, Object pool) { seen.add(owner); }
        };
        for (int i = 0; i < 2; i++) {
            long owner = debt.dispatch("r" + i, 1, Map.of("out", 1L), true, List.of());
            debt.confirm(owner, new Object());
        }
        debt.receive("out", 2, 0, observer);
        check(seen.isEmpty(), "mixed providers");
        long owner = debt.dispatch("external", 1, Map.of("out", 1L), true, List.of());
        debt.confirm(owner, new Object());
        debt.addExternal(Map.of("out", 1L));
        debt.receive("out", 2, 0, observer);
        check(seen.isEmpty(), "external contribution");
        owner = debt.dispatch("alone", 1, Map.of("out", 1L), true, List.of());
        debt.confirm(owner, new Object());
        debt.receive("out", 1, 0, observer);
        check(seen.equals(List.of(owner)), "clean round never recovered");
    }

    public long capacity(GraphRecipe<String> recipe, long count) {
        probes++;
        granted = !busy;
        return busy ? 0 : 1;
    }

    public Object providerPool() {
        if (mode == Hint.UNSUPPORTED) return null;
        if (!busy) return first;
        if (mode == Hint.REBOUND) return second;
        if (mode == Hint.FAILED) throw new IllegalStateException("hint unavailable");
        if (mode == Hint.STALE) job.accept("out", 1, false);
        return first;
    }

    public boolean retryOnOutput() { return mode != Hint.VETO; }

    public GraphJobRuntime.Outcome push(GraphRecipe<String> recipe, long n, Map<String, Long> escrow) {
        check(granted && !busy && n == 1 && escrow.equals(Map.of("raw", 1L)), "unapproved push");
        busy = !secondSlot;
        secondSlot = false;
        granted = false;
        paid++;
        return GraphJobRuntime.Outcome.ACCEPTED;
    }

    public long deliver(String key, long n) { return n; }
    public long refund(String key, long n) { return n; }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
