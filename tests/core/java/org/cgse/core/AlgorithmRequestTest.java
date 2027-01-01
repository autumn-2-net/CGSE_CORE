// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import org.cgse.core.AlgorithmRequests.*;

/** Same order, same loan, one worker at a time. No thread is needed to
 * wait for a nested solver, even on a single-worker scheduler. */
public final class AlgorithmRequestTest {
    private static void check(boolean condition) {
        if (!condition) throw new AssertionError();
    }

    public static void main(String[] args) throws Exception {
        for (int width : new int[]{1, 4}) async(width);
        sharing();
        dependencies();
        limits();
        disposal();
        if (share(1) != share(13)) throw new AssertionError("A request multiplied its owner's weight");
    }

    private static Provider<Integer> counter(PlanningBudget b, String id, int stop) {
        return new Provider<>(b, id, () -> new Task<Integer>() {
            int position;
            @Override public boolean step() { b.charge(1); return ++position == stop; }
            @Override public Integer result() { return position; }
            @Override public void close() {}
        });
    }

    private static void async(int width) throws Exception {
        var budget = new PlanningBudget(0, 7, () -> false);
        budget.enableAlgorithmMetrics();
        var leaf = counter(budget, "leaf", 7);
        var request = new Provider<>(budget, "composite", () -> new Task<Integer>() {
            final Handle<Integer> child = budget.requests.request(leaf);
            int calls;
            @Override public boolean step() {
                if (++calls > 2) throw new AssertionError("Parent busy-polled its dependency");
                return child.step();
            }
            @Override public Integer result() { return child.result() + 1; }
            @Override public void close() { child.close(); }
        });
        var work = new PlanningScheduler.Work<Integer>() {
            final Handle<Integer> handle = budget.requests.request(request);
            CompletableFuture<Boolean> next;
            @Override public boolean advance(PlanningScheduler.Slice slice) {
                if (next != null && next.join()) return true;
                next = handle.dispatch(slice);
                return false;
            }
            @Override public CompletableFuture<?> waitingFor() { return next; }
            @Override public Integer result() { return handle.result(); }
            @Override public void close() { handle.close(); }
        };
        try (var scheduler = new PlanningScheduler(width, 1, 4, 1_000_000)) {
            check(scheduler.submit(work, budget).get(10, TimeUnit.SECONDS) == 8);
        }
        var metrics = budget.algorithmMetrics().algorithms();
        check(metrics.get("leaf").searchTicks() == 7 * PlanningBudget.WORK_SCALE);
        check(metrics.get("composite").searchTicks() == 0);
        check(budget.searchWork() == 7 && budget.reservedBytes() == 0);
    }

    private static void sharing() throws Exception {
        var b = new PlanningBudget(0, 1, () -> false).disableAlgorithms(Set.of("off"));
        var start = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var closed = new AtomicInteger();
        Provider<Integer> off = new Provider<>(b, "off", () -> { throw new AssertionError(); });
        var on = new Provider<>(b, "on", () -> new Task<Integer>() {
            @Override public boolean step() {
                start.countDown();
                try { check(release.await(5, TimeUnit.SECONDS)); }
                catch (InterruptedException e) { throw new AssertionError(e); }
                b.charge(1);
                return true;
            }
            @Override public Integer result() { return 9; }
            @Override public void close() { closed.incrementAndGet(); }
        });
        var pool = Executors.newSingleThreadExecutor();
        try (var a = b.requests.request(new Capability<>("choice", List.of(off, on)));
             var other = b.requests.request(on);
             var disabled = b.requests.request(off)) {
            check(disabled.step() && disabled.result() == null);
            var computed = pool.submit(a::step);
            check(start.await(5, TimeUnit.SECONDS));
            check(!other.step());
            var ready = other.ready();
            check(!ready.isDone());
            a.close();
            check(closed.get() == 0 && b.reservedBytes() > 0);
            release.countDown();
            ready.get(5, TimeUnit.SECONDS);
            check(computed.get(5, TimeUnit.SECONDS) && other.step() && other.result() == 9);
            check(b.searchWork() == 1);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
        check(closed.get() == 1 && b.reservedBytes() == 0);
    }

    private static void dependencies() {
        var b = new PlanningBudget(0, 6, () -> false);
        var foreign = new PlanningBudget(0, 6, () -> false);
        try {
            b.requests.request(counter(foreign, "foreign", 1));
            throw new AssertionError("Wrong budget charged");
        } catch (IllegalArgumentException expected) { check(foreign.searchWork() == 0); }
        var refs = new ArrayList<Handle<Integer>>();
        for (int i = 0; i < 2; i++) {
            int next = 1 - i;
            refs.add(b.requests.request(new Provider<>(b, "link", () -> new Task<Integer>() {
                @Override public boolean step() { return refs.get(next).step(); }
                @Override public Integer result() { throw new AssertionError(); }
                @Override public void close() {}
            })));
        }
        try {
            check(!refs.get(0).step());
            refs.get(0).step();
            throw new AssertionError("Cycle not rejected");
        } catch (IllegalStateException expected) {
            check(expected.getMessage().contains("Cyclic"));
        } finally { refs.forEach(Handle::close); }
        try (var a = b.requests.request(counter(b, "same", 1));
             var c = b.requests.request(counter(b, "same", 2))) {
            check(a.step() && !c.step() && c.step());
            check(a.result() == 1 && c.result() == 2);
        }
        check(b.reservedBytes() == 0);
    }

    private static void disposal() {
        var budget = new PlanningBudget(0, 32, () -> false);
        var disposed = new AtomicInteger();
        for (int i = 0; i < 2; i++) {
            var handle = budget.requests.request(new Provider<>(budget, "fault", () -> new Task<Integer>() {
                public boolean step() { return false; }
                public Integer result() { throw new AssertionError(); }
                public void close() { disposed.incrementAndGet(); throw new IllegalStateException("closing"); }
            }));
            check(!handle.step());
        }
        try { budget.closeMemory(); throw new AssertionError("lost failure"); }
        catch (IllegalStateException failure) { check(failure.getSuppressed().length == 1); }
        check(disposed.get() == 2 && budget.reservedBytes() == 0);
        budget.closeMemory();
    }

    private static void limits() {
        var b = new PlanningBudget(0, 1, () -> false);
        try (var a = b.requests.request(counter(b, "limit", 2))) {
            check(!a.step());
            try { a.step(); throw new AssertionError(); }
            catch (PlanningBudget.Exhausted expected) { check(expected.limit() == PlanningStatus.Stop.SEARCH_LIMIT); }
        }
        check(b.reservedBytes() == 0);
        var cancelled = new PlanningBudget(0, 5, () -> false);
        try (var a = cancelled.requests.request(counter(cancelled, "cancel", 4))) {
            check(!a.step());
            cancelled.cancel();
            try { a.step(); throw new AssertionError(); } catch (CancellationException expected) {}
        }
        check(cancelled.reservedBytes() == 0);
        for (var budget : List.of(new PlanningBudget(0, 32, 100, () -> false, System::nanoTime),
                new PlanningBudget(0, 32, () -> false).disableAlgorithms(Set.of(CountRequests.QUICK)))) {
            var row = new ExactLinearProgram.Constraint(Map.of(), BigInteger.ONE.negate());
            try (var proof = CountRequests.excludesCounterexample(List.of(row),
                    new BigInteger[]{BigInteger.ZERO}, new BigInteger[]{BigInteger.ONE}, budget)) {
                check(proof.step() && proof.result() == null);
            }
            check(budget.reservedBytes() == 0);
        }
    }

    private static int share(int children) {
        var b = new PlanningBudget(0, 4096, () -> false);
        var q = new AnytimeQueue(b);
        var owner = q.add("owner");
        q.add("peer");
        var inner = new AnytimeQueue(b);
        for (int i = 0; i < children; i++) inner.add(i);
        var p = new Provider<>(b, "nested", () -> new Task<Void>() {
            @Override public boolean step() {
                try (var turn = inner.select().begin()) { turn.focus(); b.charge(1); }
                return false;
            }
            @Override public Void result() { return null; }
            @Override public void close() { inner.finish(); }
        });
        int selected = 0;
        try (var handle = b.requests.request(p)) {
            for (int i = 0; i < 4096; i++) {
                var ticket = q.select();
                try (var turn = ticket.begin()) {
                    if (ticket == owner) { selected++; check(!handle.step()); }
                    else b.charge(1);
                }
            }
        }
        q.finish();
        check(b.searchWork() == 4096 && b.reservedBytes() == 0 && Math.abs(2048 - selected) <= 1);
        return selected;
    }
}
