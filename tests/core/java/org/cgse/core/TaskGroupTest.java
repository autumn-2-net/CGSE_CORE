// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.cgse.core.TaskState.*;

/** Observe event delivery, lifetime and source identity across worker handoffs. */
public final class TaskGroupTest {
    private static void check(boolean ok, String why) {
        if (!ok) throw new AssertionError(why);
    }

    private static PlanningBudget budget(AtomicBoolean cancel) {
        return new PlanningBudget(0, 1_000, 1L << 20, cancel::get, System::nanoTime);
    }

    private static void fanout() throws Exception {
        var b = budget(new AtomicBoolean());
        var scope = new Object();
        var closed = new ArrayList<Integer>();
        var all = new ArrayList<Integer>();
        var second = new ArrayList<Integer>();
        var hints = new ArrayList<Integer>();
        var worker = Executors.newSingleThreadExecutor();
        try (var group = new TaskGroup(b, scope)) {
            var stream = group.<Integer>topic();
            var latest = group.<Integer>latest();
            var out = group.<Integer>topic();
            group.add("source", c -> {
                for (int j = 1; j <= 3; ++j) {
                    int k = j;
                    check(c.offer(stream, 128, () -> k, closed::add), "declined shared event");
                    check(c.offer(latest, 64, () -> k), "declined hint");
                }
                return FINISHED;
            }).writes(stream, latest);
            group.add("view", c -> {
                var next = c.poll(stream);
                check(next != null && next.scope() == scope && next.version() == next.value()
                        && next.source().equals("source"), "lost scope or version");
                all.add(next.value());
                c.offer(out, 0, next::value);
                // Even a premature park cannot lose queued input or the final value at EOF.
                return WAITING;
            }).reads(stream).writes(out);
            group.add("view", c -> {
                var next = c.poll(stream);
                check(!closed.contains(next.value()), "released before last reader");
                second.add(next.value());
                return WAITING;
            }).reads(stream);
            group.add("sink", c -> {
                var next = c.poll(latest);
                if (next != null) hints.add(next.value());
                if (c.poll(out) != null) b.charge(1);
                return WAITING;
            }).reads(latest, out);
            check(group.step() != FINISHED && closed.isEmpty(), "end erased published inputs");
            int visits = 0;
            while ((visits % 2 == 0 ? worker.submit(group::step).get() : group.step()) != FINISHED) {
                check(++visits < 40, "readers stranded");
            }
            check(closed.equals(List.of(1, 2, 3)) && all.equals(closed) && second.equals(closed), "bad fanout");
            check(hints.equals(List.of(3)) && b.searchWork() == 3, "wrong coalescing");
            check(b.reservedBytes() == 0, "held inputs after exhaustion");
        } finally { worker.shutdownNow(); }
    }

    private static void restart() {
        var b = budget(new AtomicBoolean());
        var events = new ArrayList<TaskGroup.Input<String>>();
        try (var g = new TaskGroup(b, b)) {
            var feed = g.<String>topic();
            var end = g.<Integer>topic();
            for (var value : List.of("a", "b")) {
                g.add("writers", c -> {
                    c.offer(feed, 0, () -> value);
                    return FINISHED;
                }).writes(feed);
            }
            g.add("reader", c -> {
                var input = c.poll(feed);
                if (input != null) events.add(input);
                return WAITING;
            }).reads(feed).writes(end);
            g.add("unused", c -> { throw new AssertionError("wake without data"); }).reads(end);
            while (g.step() != FINISHED) {}
            check(events.size() == 2 && events.get(0).instance() != events.get(1).instance()
                    && events.get(0).version() + 1 == events.get(1).version(), "lost producer instance");
            check(b.reservedBytes() == 0, "dangling events");
        }
    }

    private static void cancellation(boolean cancel) {
        var stopped = new AtomicBoolean();
        var b = budget(stopped);
        var closed = new ArrayList<Integer>();
        try (var group = new TaskGroup(b, b)) {
            var input = group.<Integer>topic();
            group.add("producer", cursor -> {
                check(!cursor.offer(input, 2L << 20, () -> { throw new AssertionError(); }), "overcommit");
                cursor.offer(input, 512, () -> 1, closed::add);
                return FINISHED;
            }).writes(input);
            group.add("consumer", cursor -> {
                check(cursor.poll(input).version() == 1, "failed offer took a version");
                throw new IllegalArgumentException("injected failure");
            }).reads(input);
            group.step();
            check(b.reservedBytes() >= 512, "shared data not charged");
            stopped.set(cancel);
            try {
                group.step();
                throw new AssertionError("expected interruption");
            } catch (CancellationException ex) {
                check(cancel, "unexpected cancellation");
            } catch (IllegalArgumentException ex) {
                check(!cancel && "injected failure".equals(ex.getMessage()), "masked failure");
            }
            check(b.reservedBytes() == 0, "interruption leaked");
        }
        check(closed.equals(List.of(1)), "double release");
    }

    private static void handoff() {
        var b = budget(new AtomicBoolean());
        var released = new ArrayList<String>();
        try (var g = new TaskGroup(b, b)) {
            var source = g.<String>topic();
            var shared = g.<StringBuilder>handoff();
            g.add("owner", c -> {
                c.offer(source, 256, () -> "seed", released::add);
                return FINISHED;
            }).writes(source);
            g.add("fork", c -> {
                var parent = c.poll(source);
                check(c.derive(source, shared, () -> new StringBuilder(parent.value()),
                        child -> released.add(child.toString())), "detached input");
                return FINISHED;
            }).reads(source).writes(shared);
            g.add("child", c -> {
                check(released.isEmpty() && b.reservedBytes() >= 256, "parent freed before child");
                c.poll(shared).value().append("+");
                return FINISHED;
            }).reads(shared);
            try {
                g.add("second", c -> { throw new AssertionError("orphan task"); }).reads(shared);
                throw new AssertionError("multiple owners of a mutable cursor");
            } catch (IllegalArgumentException expected) {}
            while (g.step() != FINISHED) {}
            check(released.equals(List.of("seed+", "seed")) && b.reservedBytes() == 0, "bad child close order");
        }
    }

    private static void join() {
        var b = budget(new AtomicBoolean());
        for (boolean omit : new boolean[]{true, false}) {
            var pair = new ArrayList<String>();
            try (var g = new TaskGroup(b, b)) {
                var left = g.<String>topic();
                var right = g.<String>topic();
                g.add("write", c -> { c.offer(left, 64, () -> "a"); return FINISHED; }).writes(left);
                g.add("join", c -> {
                    var a = c.poll(left);
                    var bInput = c.poll(right);
                    check(a != null && bInput != null, "incomplete inputs");
                    pair.add(a.value() + bInput.value());
                    return WAITING;
                }).joins(left, right);
                g.add("other", c -> {
                    if (!omit) c.offer(right, 64, () -> "b");
                    return FINISHED;
                }).writes(right);
                while (g.step() != FINISHED) {}
                check(pair.equals(omit ? List.of() : List.of("ab")), "wrong dependency join");
                check(b.reservedBytes() == 0, "join retained a finished input");
            }
        }
    }

    private static void permissions() {
        var b = budget(new AtomicBoolean()).disableAlgorithms(Set.of("absent"));
        try (var left = new TaskGroup(b, b); var right = new TaskGroup(b, b)) {
            var signal = left.<Long>topic();
            right.add("sink", c -> {
                try {
                    c.offer(signal, 0, () -> 1L);
                    throw new AssertionError("undeclared output");
                } catch (IllegalArgumentException expected) { return FINISHED; }
            });
            try {
                right.add("invalid", c -> { throw new AssertionError("foreign task ran"); }).reads(signal);
                throw new AssertionError("foreign owner");
            } catch (IllegalArgumentException expected) {}
            left.add("absent", c -> { throw new AssertionError(); }).writes(signal);
            left.add("reader", c -> { throw new AssertionError(); }).reads(signal);
            check(left.step() == FINISHED && right.step() == FINISHED, "disabled writer left a blocked reader");
        }
    }

    private static void mixedInputs() {
        var b = budget(new AtomicBoolean());
        for (boolean all : new boolean[]{false, true}) {
            var actual = new ArrayList<String>();
            try (var g = new TaskGroup(b, b)) {
                var early = g.<String>latest();
                var absent = g.<String>topic();
                var required = g.<String>topic();
                g.add("hint", c -> { c.offer(early, 8, () -> "hint"); return FINISHED; }).writes(early);
                var reader = g.add("sink", c -> {
                    var next = c.poll(required);
                    check(next != null && c.poll(absent) == null, "hint woke unpaid prerequisite");
                    actual.add(c.poll(early).value() + next.value());
                    return WAITING;
                }).watches(early, absent);
                if (all) reader.joins(required);
                else reader.reads(required);
                g.add("parent", c -> { c.offer(required, 8, () -> "+input"); return FINISHED; }).writes(required);
                while (g.step() != FINISHED) {}
                check(actual.equals(List.of("hint+input")), "optional input blocked consumer " + all);
            }
            check(b.reservedBytes() == 0, "stranded hint");
        }
    }

    private static void quiescence() {
        var b = budget(new AtomicBoolean());
        try (var g = new TaskGroup(b, b)) {
            var a = g.<String>topic();
            var z = g.<String>topic();
            var hint = g.<String>topic();
            g.add("feedback", c -> { throw new AssertionError("unseeded feedback ran"); })
                    .joins(a).watches(hint).writes(z);
            g.add("reply", c -> { throw new AssertionError("unseeded feedback ran"); }).reads(z).writes(a);
            g.add("hint", c -> { c.offer(hint, 8, () -> "cached"); return FINISHED; }).writes(hint);
            g.step();
            check(g.step() == FINISHED && b.reservedBytes() == 0, "stranded dependency cycle");
        }
    }

    private static void unchargedCancellation() {
        var stop = new AtomicBoolean();
        var b = budget(stop);
        try (var g = new TaskGroup(b, b)) {
            g.add("transition", c -> {
                if (stop.getAndSet(true)) throw new AssertionError("reentered after cancellation");
                return RUNNABLE;
            });
            try {
                g.step();
                g.step();
                throw new AssertionError("ignored cancellation");
            } catch (CancellationException expected) {}
            check(g.step() == FINISHED && b.searchWork() == 0, "bad cancelled scope");
        }
    }

    private static void chain() {
        var b = budget(new AtomicBoolean());
        try (var g = new TaskGroup(b, b)) {
            var previous = g.<Integer>topic();
            g.add("empty", c -> FINISHED).writes(previous);
            for (int i = 0; i < 5000; i++) {
                var out = g.<Integer>topic();
                g.add("forward", c -> { throw new AssertionError("lost EOF"); }).reads(previous).writes(out);
                previous = out;
            }
            g.step();
            check(g.step() == FINISHED, "did not drain terminal notifications");
        }
    }

    private static void instanceScope() {
        var b = budget(new AtomicBoolean());
        b.enableAlgorithmMetrics();
        var seen = new ArrayList<Long>();
        for (int i = 0; i < 2; ++i) {
            try (var g = new TaskGroup(b, b)) {
                var input = g.<Integer>topic();
                g.add("source", c -> { c.offer(input, 0, () -> 1); return FINISHED; }).writes(input);
                g.add("reader", c -> { seen.add(c.poll(input).instance()); return FINISHED; }).reads(input);
                while (g.step() != FINISHED) {}
            }
        }
        var ids = b.algorithmMetrics().instances().stream().filter(i -> i.algorithm().equals("source"))
                .map(AlgorithmMetrics.Instance::id).toList();
        check(ids.size() == 2 && ids.equals(seen), "input lost instance " + ids + " vs " + seen);
    }

    private static void releaseFailure() {
        var b = budget(new AtomicBoolean());
        var disposed = new ArrayList<Integer>();
        try (var group = new TaskGroup(b, "leases")) {
            var input = group.<Integer>latest();
            var out = group.<Integer>topic();
            group.add("producer", c -> {
                c.offer(out, 32, () -> 3, value -> {
                    disposed.add(value);
                    throw new IllegalStateException("cleanup");
                });
                c.offer(out, 32, () -> 4, disposed::add);
                c.offer(input, 32, () -> 1, value -> {
                    disposed.add(value);
                    throw new IllegalArgumentException("replaced");
                });
                c.offer(input, 32, () -> 2, disposed::add);
                return FINISHED;
            }).writes(input, out);
            group.add("first", c -> FINISHED).reads(input);
            group.add("second", c -> FINISHED).reads(input);
            group.add("last", c -> FINISHED).reads(out);
            try {
                group.step();
                throw new AssertionError("expected disposer failure");
            } catch (IllegalArgumentException e) {
                check("replaced".equals(e.getMessage()) && e.getSuppressed().length == 1, "hidden release error");
            }
        }
        disposed.sort(Integer::compare);
        check(disposed.equals(List.of(1, 2, 3, 4)), "partial broadcast leak");
        check(b.reservedBytes() == 0, "failed disposer stranded sibling resources");
    }

    private static void capacityWait(boolean release, boolean latest) {
        var b = budget(new AtomicBoolean());
        long held = b.availableBytes() / 2;
        b.reserve(held);
        var disposed = new ArrayList<Integer>();
        var received = new ArrayList<Integer>();
        try (var g = new TaskGroup(b, b)) {
            var input = latest ? g.<Integer>latest() : g.<Integer>topic();
            var seen = g.<Integer>topic();
            g.add("seed", c -> {
                c.offer(input, 32, () -> 1, disposed::add);
                return FINISHED;
            }).writes(input);
            g.add("later", c -> {
                check(c.poll(seen) != null, "premature publication");
                c.offer(input, 32, () -> 2, disposed::add);
                if (release) b.release(held);
                return FINISHED;
            }).reads(seen).writes(input);
            g.add("consumer", c -> {
                var version = c.poll(input);
                if (received.isEmpty()) {
                    check(version.value() == 1, "missing first input");
                    received.add(0);
                    c.offer(seen, 32, () -> 1);
                    return c.retry(input, held + 1);
                }
                check(release && b.availableBytes() > held, "woken without space");
                received.add(version.value());
                return WAITING;
            }).reads(input).writes(seen);
            int turns = 0;
            while (g.step() != FINISHED) check(++turns < 12, "polled blocked cursor");
        }
        if (!release) b.release(held);
        check(disposed.equals(List.of(1, 2)) && b.reservedBytes() == 0, "held retry payloads");
        var expected = !release ? List.of(0) : latest ? List.of(0, 2) : List.of(0, 1, 2);
        check(received.equals(expected), "lost or duplicated input " + received);
    }

    private static void interruptedJoin(boolean cancel) {
        var stop = new AtomicBoolean();
        var b = budget(stop);
        var released = new ArrayList<Integer>();
        try (var g = new TaskGroup(b, b)) {
            var parent = g.<Integer>topic();
            var guard = g.<Integer>topic();
            g.add("seed", c -> {
                c.offer(parent, 32, () -> 1, released::add);
                c.offer(guard, 32, () -> 2);
                return FINISHED;
            }).writes(parent, guard);
            g.add("guarded", c -> {
                check(c.poll(parent) != null && c.poll(guard) != null, "retry bypassed join");
                if (!cancel) c.drop(guard);
                return c.retry(parent, b.availableBytes());
            }).joins(parent, guard);
            g.step();
            g.step();
            stop.set(cancel);
            try {
                check(g.step() == FINISHED && !cancel, "parked join ignored EOF or cancellation");
            } catch (CancellationException expected) {
                check(cancel, "unexpected cancellation");
            }
        }
        check(released.equals(List.of(1)) && b.reservedBytes() == 0, "stranded retry");
    }

    public static void main(String[] args) throws Exception {
        interruptedJoin(false);
        interruptedJoin(true);
        for (boolean release : new boolean[]{false, true})
            for (boolean latest : new boolean[]{false, true}) capacityWait(release, latest);
        mixedInputs();
        quiescence();
        unchargedCancellation();
        chain();
        instanceScope();
        releaseFailure();
        fanout();
        restart();
        cancellation(false);
        cancellation(true);
        permissions();
        handoff();
        join();
        System.out.println("TaskGroupTest PASS");
    }
}
