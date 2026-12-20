// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayDeque;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.SplittableRandom;
import java.util.TreeSet;

/** Check timer identities and material channels independently of machine policy. */
public final class JitEventIndexTest {
    private record Event(int material, boolean capacity) {}
    private record Timer(int node, long due) {}

    public static void main(String[] args) {
        var random = new SplittableRandom(761873762L);
        for (int width : new int[] {1, 3, 31, 128, 4096, 8193}) {
            timers(width, random);
            materials(width, random);
        }
        restock();
        rollingMinimum();
        serviceWait();
        System.out.println("JitEventIndexTest PASS");
    }

    private static void timers(int width, SplittableRandom random) {
        var queue = new JitRetryQueue();
        var expected = new TreeSet<>(Comparator.comparingLong(Timer::due).thenComparingInt(Timer::node));
        for (int round = 0; round < 5; round++) {
            long start = 1000L * round;
            long offset = 1L + (long) round * width;
            var pending = new Timer[width];
            for (int node = 0; node < width; node++) {
                pending[node] = new Timer(node, start + 1 + random.nextInt(11));
                expected.add(pending[node]);
                queue.schedule(node, start, pending[node].due(), offset + node);
            }
            for (long now = start; now <= start + 11; now++) {
                for (int i = 0; i <= width / 6; i++) {
                    int node = random.nextInt(width);
                    boolean removed = expected.remove(pending[node]);
                    check(queue.returned(offset + node) == (removed ? node : -1));
                    check(queue.returned(offset + node) == -1);
                    if (removed) {
                        queue.selected(node, now);
                        queue.clear(node, true);
                    }
                }
                while (!expected.isEmpty() && expected.first().due() <= now) {
                    int next = expected.pollFirst().node();
                    check(queue.due(now) == next);
                    queue.selected(next, now);
                    queue.clear(next, true);
                }
                check(queue.due(now) == -1);
                check(queue.nextDue() == (expected.isEmpty() ? Long.MAX_VALUE : expected.first().due()));
            }
            check(!queue.watching() && expected.isEmpty());
        }
    }

    private static void materials(int width, SplittableRandom random) {
        var live = new LinkedHashMap<Event, ArrayDeque<Integer>>();
        var queues = new JitWaitIndex<Integer>();
        for (int i = 0; i < 5000; i++) {
            var event = new Event(random.nextInt(width), random.nextBoolean());
            if (live.isEmpty() || random.nextInt(5) < 3) {
                live.computeIfAbsent(event, k -> new ArrayDeque<>()).addLast(i);
                queues.subscribe(event.material, event.capacity, 0).queue.add(i, 0);
            } else if (random.nextBoolean()) {
                var key = live.keySet().iterator().next();
                var fifo = live.remove(key);
                int first = fifo.removeFirst();
                queues.probe(node -> {
                    check(first == node);
                    if (!key.capacity) check(!queues.needs(key.material));
                });
                if (!fifo.isEmpty()) live.put(key, fifo);
            } else {
                var fifo = live.remove(event);
                var channel = queues.release(event.material, event.capacity);
                var actual = channel == null ? null : channel.queue;
                check((fifo == null) == (actual == null));
                if (fifo != null) {
                    if (fifo.size() > 1) {
                        // A new subscriber must not enter the fork that just woke up.
                        queues.subscribe(event.material, event.capacity, 0).queue.add(i, 0);
                        live.put(event, new ArrayDeque<>(List.of(i)));
                    }
                    while (!fifo.isEmpty()) check(actual.poll(false) == fifo.removeFirst());
                    check(actual.isEmpty());
                }
            }
            check(live.isEmpty() == queues.isEmpty());
            check(queues.needs(event.material) == live.containsKey(new Event(event.material, false)));
            check(queues.hasCapacityWaiters() == live.keySet().stream().anyMatch(Event::capacity));
            check(queues.hasNeeds() == live.keySet().stream().anyMatch(k -> !k.capacity));
        }
    }

    private static void restock() {
        var events = new JitWaitIndex<Integer>();
        for (int i = 0; i < 8; i++) events.subscribe(119, false, 2).queue.add(i, i);
        var group = events.release(119, false);
        check(events.isEmpty() && group.queue.size() == 8);
        // This high-priority subscriber missed this delivery.
        events.subscribe(119, false, 3).queue.add(8, 1000);
        check(group.poll(true) == 0 && events.advance(group, k -> 3));
        // A second delivery extends the released prefix without creating
        // another ready entry. It makes the new subscriber eligible.
        check(events.release(119, false) == null && group.poll(true) == 8);
        check(!events.advance(group, k -> 0) && events.needs(119));
        check(group.pressure(1, 7) == 7);
        events.probe(node -> check(node == 1));
        check(events.needs(119) && events.release(119, false) == group);
        events.sharedMachine(119);
        check(group.pressure(1, 7) == 0);
        for (int i = 2; i < 8; i++) {
            check(group.poll(false) == i);
            check(events.advance(group, k -> 0) == (i < 7));
        }
        check(events.isEmpty() && events.release(119, false) == null);

        // No new receipt. Re-subscription during a wave may join its queue
        // but must not extend the original wave indefinitely.
        for (int i = 0; i < 8; i++) events.subscribe(71, false, 2).queue.add(i, 7);
        var one = events.release(71, false);
        for (int i = 0; i < 8; i++) {
            int node = one.poll(true);
            check(events.advance(one, k -> 1) == (i < 7));
            events.subscribe(71, false, 2).queue.add(node, 100);
        }
        check(events.needs(71) && events.release(71, false).queue.size() == 8);
    }

    private static void rollingMinimum() {
        var events = new JitWaitIndex<Integer>();
        for (int i = 0; i < 6; i++) events.subscribe(23, false, i == 0 ? 1 : 9).queue.add(i, 0);
        var group = events.release(23, false);
        // The cheap subscriber leaves. Every recheck in this release
        // belongs in the suffix and has a larger requirement.
        for (int i = 0; i < 6; i++) {
            check(group.poll(false) == i);
            check(events.advance(group, k -> 1) == (i < 5));
            if (i > 0) events.subscribe(23, false, 9).queue.add(i, 0);
        }
        check(events.release(23, false) == group);
        check(group.poll(false) == 1);
        check(!events.advance(group, k -> 8) && events.needs(23));
        // Suspending the old prefix must not discard its minimum. A
        // newly subscribed, more expensive customer cannot raise it.
        events.subscribe(23, false, 20).queue.add(1, 0);
        check(events.release(23, false) == group && group.poll(false) == 2);
        check(events.advance(group, k -> 9));
        events.subscribe(23, false, 3).queue.add(6, 0);
        check(events.release(23, false) == null);
        for (int next : new int[] {3, 4, 5, 1, 6}) {
            check(group.poll(false) == next);
            check(events.advance(group, k -> 3) == (next != 6));
        }
        check(events.isEmpty() && group.queue.isEmpty());
    }

    private static void serviceWait() {
        var clock = new JitPoolTiming<Integer>();
        clock.tick(0, true);
        clock.served(1, 2);
        long prior = clock.servicePressure(1, 100);
        clock.busy(1);
        clock.tick(1, true);
        clock.unfunded(1);
        clock.advanceIdle(50, 49);
        clock.served(1, 2);
        check(clock.servicePressure(1, 100) == prior);
        clock.busy(1);
        clock.advanceIdle(75, 25);
        clock.busy(1);
        clock.served(1, 2);
        check(clock.servicePressure(1, 100) > prior);
        check(clock.servicePressure(1, Long.MAX_VALUE) == Long.MAX_VALUE);
        check(clock.servicePressure(0, 100) == 100);
        clock.tick(76, false);
        check(clock.servicePressure(1, 100) == 100);
    }

    private static void check(boolean ok) {
        if (!ok) throw new AssertionError("event order or membership changed");
    }
}
