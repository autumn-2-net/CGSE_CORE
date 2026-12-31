// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Dependency graph for cooperating continuations in one model/view. The group
 * owns no work allowance or policy. AnytimeQueue selects the next runnable
 * cursor and accounts service. A group is one migratable cursor at the caller.
 * Independent groups may run in parallel, mutable task state is never shared.
 *
 * Declare inputs and outputs before the first visit. A publication is immutable
 * until the last reader drops it. A reader keeps its current version across
 * visits, advancing only on a successful poll. A normal topic delivers every
 * accepted version. A latest topic is for superseding snapshots only, never for
 * individual constraints or proofs. Failed offers leave the producer in charge
 * of retrying a required publication. No scheduling state implies a proof.
 */
final class TaskGroup implements AutoCloseable {
    @FunctionalInterface
    interface Task extends AutoCloseable {
        TaskState step(Cursor cursor);
        @Override default void close() {}
    }

    /** Instance is the trace id if enabled, otherwise the local registration ordinal. */
    record Input<T>(Object scope, String source, long instance, long version, T value) {}

    private enum Dependency { ANY, REQUIRED, OPTIONAL }

    private final PlanningBudget budget;
    private final Object scope;
    private final AnytimeQueue queue;
    private final ArrayList<Cursor> tasks = new ArrayList<>();
    private int live;
    private final ArrayDeque<Cursor> notifications = new ArrayDeque<>();
    private final ArrayList<Cursor> deferred = new ArrayList<>();
    private boolean started, closed, visiting;

    TaskGroup(PlanningBudget budget, Object scope) {
        this.budget = Objects.requireNonNull(budget);
        this.scope = Objects.requireNonNull(scope);
        queue = new AnytimeQueue(budget);
    }

    <T> Topic<T> topic() { return new Topic<>(false, false); }
    <T> Topic<T> latest() { return new Topic<>(true, false); }

    /** One reader may take exclusive ownership of a mutable continuation. */
    <T> Topic<T> handoff() { return new Topic<>(false, true); }

    final class Topic<T> {
        private final boolean latest, exclusive;
        private final ArrayList<Reader<T>> readers = new ArrayList<>();
        private int writers, listeners;
        private long version;

        private Topic(boolean latest, boolean exclusive) {
            this.latest = latest;
            this.exclusive = exclusive;
        }

        private void checkOwner(TaskGroup group) {
            if (TaskGroup.this != group) throw new IllegalArgumentException("Foreign input scope");
        }

        private Reader<T> reader(Cursor cursor) {
            for (var reader : readers) if (reader.cursor == cursor) return reader;
            throw new IllegalArgumentException("Undeclared input");
        }

        private void finishWriter() {
            if (--writers == 0 && started)
                for (var reader : readers) if (reader.cursor.waiting) notifications.add(reader.cursor);
        }
    }

    private final class Shared<T> {
        final Input<T> input;
        final long bytes;
        final Consumer<T> release;
        int readers;

        Shared(Cursor source, Topic<T> topic, T value, long bytes, Consumer<T> release) {
            input = new Input<>(scope, source.id, source.instance(), ++topic.version, value);
            this.bytes = bytes;
            this.release = release;
            // Publisher loan. A wake-up may immediately retire a subscriber
            // (closed join), or a disposer may fail partway through fan-out.
            readers = 1;
        }

        void drop() {
            if (--readers != 0) return;
            try {
                if (release != null) release.accept(input.value());
            } finally {
                budget.release(bytes);
            }
        }
    }

    private final class Reader<T> {
        final Topic<T> topic;
        final Cursor cursor;
        final Dependency role;
        final ArrayDeque<Shared<T>> pending = new ArrayDeque<>(1);
        Shared<T> current;
        long held;

        Reader(Topic<T> topic, Cursor cursor, Dependency role) {
            this.role = role;
            this.topic = topic;
            this.cursor = cursor;
        }

        void accept(Shared<T> value) {
            if (cursor.task == null) return;
            if (topic.latest && !pending.isEmpty()) release(pending.remove());
            pending.add(value);
            value.readers++;
            held += value.bytes;
            cursor.refresh();
        }

        Input<T> poll() {
            if (pending.isEmpty()) return null;
            drop();
            current = pending.remove();
            return current.input;
        }

        void retry() {
            if (current == null) throw new IllegalStateException("No current input");
            if (topic.latest && !pending.isEmpty()) drop();
            else {
                pending.addFirst(current);
                current = null;
            }
        }

        void drop() {
            var old = current;
            current = null;
            if (old != null) release(old);
        }

        private void release(Shared<T> value) {
            held -= value.bytes;
            value.drop();
        }

        // Only a still-live writer can replace pending latest input.
        // Every current loan and all FIFO messages survive until this
        // reader runs again, even if all other subscribers release them.
        long pinnedBytes() {
            if (!topic.latest || topic.writers == 0) return held;
            return current == null ? 0 : current.bytes;
        }

        void close() {
            topic.listeners--;
            try { drop(); }
            finally {
                try { finishAll(pending, this::release); }
                finally { pending.clear(); }
            }
        }
    }

    Cursor add(String id, Task task) {
        registering();
        var cursor = new Cursor(Objects.requireNonNull(id), Objects.requireNonNull(task));
        cursor.ticket = queue.optional(cursor, id);
        if (cursor.ticket != null) {
            tasks.add(cursor);
            live++;
        } else {
            cursor.task = null;
            task.close();
        }
        return cursor;
    }

    private void registering() {
        if (started || closed) throw new IllegalStateException("Task declarations sealed");
    }

    final class Cursor {
        private final String id;
        private final int ordinal;
        private final ArrayList<Reader<?>> inputs = new ArrayList<>();
        private final ArrayList<Topic<?>> outputs = new ArrayList<>();
        private Task task;
        private AnytimeQueue.Ticket ticket;
        private AnytimeQueue.Turn turn;
        private boolean waiting, localWork;
        private long space;

        private Cursor(String id, Task task) {
            this.id = id;
            this.task = task;
            this.ordinal = tasks.size() + 1;
        }

        private long instance() {
            var probe = ticket.probe();
            return probe == null ? ordinal : probe.id;
        }

        String id() { return id; }
        void focus(long choices) { active(); turn.focus(choices); }
        void progress() { active(); turn.progress(); }

        /** One of these inputs is sufficient, in addition to any required joins. */
        Cursor reads(Topic<?>... topics) { return subscribe(Dependency.ANY, topics); }

        /** Require a current or pending value on every channel before waking. */
        Cursor joins(Topic<?>... topics) { return subscribe(Dependency.REQUIRED, topics); }

        /** An optional input can inform work already available in the model. */
        Cursor watches(Topic<?>... topics) { return subscribe(Dependency.OPTIONAL, topics); }

        private Cursor subscribe(Dependency role, Topic<?>[] topics) {
            registering();
            if (task == null) return this;
            try {
                for (var topic : topics) subscribe(topic, role);
                if (role != Dependency.OPTIONAL && !waiting) waiting(true);
                return this;
            } catch (RuntimeException | Error failure) {
                rollback(failure);
                throw failure;
            }
        }

        private <T> void subscribe(Topic<T> topic, Dependency role) {
            topic.checkOwner(TaskGroup.this);
            for (var input : inputs) if (input.topic == topic) throw new IllegalArgumentException("Duplicate input");
            if (topic.exclusive && topic.listeners != 0) throw new IllegalArgumentException("Multiple handoff owners");
            var reader = new Reader<>(topic, this, role);
            inputs.add(reader);
            topic.readers.add(reader);
            topic.listeners++;
        }

        Cursor writes(Topic<?>... topics) {
            registering();
            if (task == null) return this;
            try {
                for (var topic : topics) {
                    topic.checkOwner(TaskGroup.this);
                    if (outputs.contains(topic)) throw new IllegalArgumentException("Duplicate output");
                    outputs.add(topic);
                    topic.writers++;
                }
                return this;
            } catch (RuntimeException | Error failure) {
                rollback(failure);
                throw failure;
            }
        }

        // A failed declaration must not leave an orphan producer or consume an exclusive input.
        private void rollback(Throwable failure) {
            try { finish(); }
            catch (RuntimeException | Error cleanup) {
                if (cleanup != failure) failure.addSuppressed(cleanup);
            }
        }

        <T> Input<T> poll(Topic<T> topic) {
            active();
            return topic.reader(this).poll();
        }

        void drop(Topic<?> topic) {
            active();
            topic.reader(this).drop();
        }

        /** Retry an unconsumed input after a workspace refusal. The message
         * stays in its existing queue and may be superseded on a latest topic.
         * This is a wake condition, never a reservation or a promise. */
        TaskState retry(Topic<?> topic, long bytes) {
            return defer(Objects.requireNonNull(topic), bytes);
        }

        /** A live cursor may also resume its own local work without new input. */
        TaskState awaitSpace(long bytes) { return defer(null, bytes); }

        private TaskState defer(Topic<?> topic, long bytes) {
            active();
            if (bytes <= 0 || space != 0) throw new IllegalArgumentException("Invalid workspace wait");
            if (topic != null) topic.reader(this).retry();
            localWork = topic == null;
            space = bytes;
            deferred.add(this);
            return TaskState.WAITING;
        }

        private void active() {
            if (task == null || turn == null || !Thread.holdsLock(TaskGroup.this))
                throw new IllegalStateException("Cursor outside visit");
        }

        <T> boolean offer(Topic<T> topic, long payloadBytes, Supplier<T> snapshot) {
            return offer(topic, payloadBytes, snapshot, null);
        }

        boolean requested(Topic<?> topic) {
            active();
            if (!outputs.contains(topic)) throw new IllegalArgumentException("Undeclared output");
            return topic.listeners != 0;
        }

        /** Share a source snapshot with a derived immutable view or a child cursor. */
        <T> boolean derive(Topic<?> source, Topic<T> channel, Supplier<T> snapshot, Consumer<T> release) {
            active();
            var borrowed = source.reader(this).current;
            if (borrowed == null) throw new IllegalArgumentException("Missing source");
            return offer(channel, 0, () -> {
                T child = snapshot.get();
                if (child != null) borrowed.readers++;
                return child;
            }, child -> {
                try { release.accept(child); }
                finally { borrowed.drop(); }
            });
        }

        long envelope(Topic<?> topic) {
            return requested(topic) ? 112L + 8L * topic.listeners : 0;
        }

        // The factory may also acquire an independently accounted cursor.
        // Its disposer runs exactly once, including on consumer cancellation.
        <T> boolean offer(Topic<T> topic, long payloadBytes, Supplier<T> snapshot, Consumer<T> release) {
            long overhead = envelope(topic);
            if (overhead == 0) return false;
            if (payloadBytes < 0) throw new IllegalArgumentException("Negative payload");
            long bytes = Math.addExact(payloadBytes, overhead);
            if (!budget.tryReserveSpare(bytes)) return false;
            try {
                T data = snapshot.get();
                if (data == null) return false;
                var event = new Shared<>(this, topic, data, bytes, release);
                bytes = 0;
                try {
                    for (var reader : topic.readers) reader.accept(event);
                    return true;
                } finally { event.drop(); }
            } finally {
                budget.release(bytes);
            }
        }

        private void waiting(boolean value) {
            waiting = value;
            ticket.ready(!value);
        }

        private boolean impossibleWait() {
            long reclaimable = budget.reservedBytes();
            // Each version belongs to one topic and a cursor subscribes
            // only once per topic. Count its pinned bytes only once here.
            for (var input : inputs) reclaimable -= input.pinnedBytes();
            return budget.shortage(space) > reclaimable;
        }

        private void park() {
            waiting = true;
            refresh();
            if (waiting && task != null) ticket.ready(false);
        }

        private void refresh() {
            if (!waiting || task == null) return;
            if (localWork) {
                if (space == 0) {
                    localWork = false;
                    waiting(false);
                }
                return;
            }
            boolean pending = false, open = false, missing = false;
            boolean any = false, available = false, producing = false;
            for (var input : inputs) {
                boolean unread = !input.pending.isEmpty();
                boolean present = unread || input.current != null;
                boolean liveSource = input.topic.writers > 0;
                pending |= unread;
                open |= liveSource;
                if (input.role == Dependency.ANY) {
                    any = true;
                    available |= present;
                    producing |= liveSource;
                } else if (input.role == Dependency.REQUIRED && !present) {
                    if (!liveSource) {
                        finish();
                        return;
                    }
                    missing = true;
                }
            }
            if (pending && !missing && (!any || available)) {
                if (space == 0) waiting(false);
            } else if (!open || any && !available && !producing) finish();
        }

        private void finish() {
            if (task == null) return;
            var owner = task;
            task = null;
            live--;
            ticket.finish();
            try {
                owner.close();
            } finally {
                finishAll(inputs, Reader::close);
                if (!closed) for (var output : outputs) output.finishWriter();
            }
        }
    }

    TaskState step() { return stepFocused(0); }

    synchronized TaskState stepFocused(long choices) {
        if (closed) return TaskState.FINISHED;
        if (visiting) throw new IllegalStateException("Reentrant group visit");
        visiting = true;
        Throwable stopped = null;
        try {
            budget.checkpoint();
            int beforeRefresh = live;
            if (!started) {
                started = true;
                for (var cursor : tasks) cursor.refresh();
            }
            // End-of-stream may propagate through a long dependency chain.
            // Drain iteratively, before issuing leases, so dead readers release
            // their inputs without consuming a worker or recursing on close.
            while (!notifications.isEmpty()) notifications.remove().refresh();
            if (!deferred.isEmpty()) {
                long available = budget.availableBytes();
                for (int i = deferred.size() - 1; i >= 0; i--) {
                    var cursor = deferred.get(i);
                    if (cursor.task != null && available < cursor.space) continue;
                    deferred.remove(i);
                    cursor.space = 0;
                    cursor.refresh();
                }
            }
            // End-of-stream can run user disposers before the next lease.
            if (beforeRefresh != live && !closed) budget.checkCancellation();
            if (closed) return TaskState.FINISHED;
            var ticket = queue.select();
            if (ticket == null) {
                // A blocked reader can pin an input needed by a smaller
                // sibling. First retire waits that would still fail after
                // freeing everything this reader can release. Their disposers
                // may free space or close the last writer of another input.
                boolean retired = false;
                for (var cursor : deferred) {
                    if (cursor.task == null || !cursor.impossibleWait()) continue;
                    cursor.finish();
                    retired = true;
                }
                if (retired && live != 0 && !closed) return TaskState.RUNNABLE;
                // No local work can publish or make space. Decline blocked
                // hints instead of spinning or claiming infeasibility.
                close();
                return TaskState.FINISHED;
            }
            var cursor = (Cursor) ticket.key();
            try (var turn = ticket.begin()) {
                if (choices > 0) turn.focus(choices);
                cursor.turn = turn;
                TaskState state;
                while (true) {
                    long before = budget.turnTicks();
                    state = Objects.requireNonNull(cursor.task.step(cursor));
                    if (closed) return TaskState.FINISHED;
                    if (cursor.space != 0 && state != TaskState.WAITING)
                        throw new IllegalStateException("Deferred cursor must wait");
                    if (state != TaskState.RUNNABLE || turn.yielded() || budget.turnTicks() == before) break;
                    // A nested grant can admit several paid steps in one visit.
                    // A stop at a continuation boundary must precede re-entry.
                    budget.checkpoint();
                    if (closed) return TaskState.FINISHED;
                }
                if (state == TaskState.FINISHED) cursor.finish();
                if (state == TaskState.WAITING) cursor.park();
                if (live == 0) close();
                if (closed) return TaskState.FINISHED;
                return state == TaskState.YIELDED ? state : TaskState.RUNNABLE;
            } finally {
                cursor.turn = null;
            }
        } catch (RuntimeException | Error failure) {
            stopped = failure;
            close();
            throw failure;
        } finally {
            visiting = false;
            if (closed) {
                try { retire(); }
                catch (RuntimeException | Error cleanup) {
                    if (stopped == null) throw cleanup;
                    if (cleanup != stopped) stopped.addSuppressed(cleanup);
                }
            }
        }
    }

    @Override public synchronized void close() {
        if (closed) return;
        closed = true;
        // A task or disposer may synchronously request retirement. Its
        // current visit still owns every borrowed input until it returns.
        if (!visiting) retire();
    }

    private void retire() {
        queue.finish();
        notifications.clear();
        deferred.clear();
        try { finishAll(tasks, Cursor::finish); }
        finally { tasks.clear(); }
    }

    // A faulty service or payload disposer cannot strand sibling resources.
    private static <T> void finishAll(Iterable<T> items, Consumer<T> finish) {
        Throwable first = null;
        for (var item : items) {
            try { finish.accept(item); }
            catch (RuntimeException | Error failure) {
                if (first == null) first = failure;
                else if (first != failure) first.addSuppressed(failure);
            }
        }
        if (first instanceof RuntimeException e) throw e;
        if (first instanceof Error e) throw e;
    }
}
