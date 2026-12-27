// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

/** A deliberately unindexed ledger checks FIFO ownership independently of the scheduler. */
public final class OutputQueueTest {
    private static final class Entry {
        final long id;
        final Map<Integer, Long> due = new LinkedHashMap<>();
        boolean untouched = true;
        Entry(long id) { this.id = id; }
    }

    private record Return(long owner, int key, long amount) {}

    private final List<Entry> live = new ArrayList<>();
    private final Map<Integer, Long> supply = new LinkedHashMap<>();
    private final Random rng;
    private long next = 1;
    private OutputObligations<Integer> ledger = new OutputObligations<>(Map.of());

    private OutputQueueTest(long seed) { rng = new Random(seed); }

    public static void main(String[] args) {
        new OutputQueueTest(420783L).compare(args.length == 0 ? 12500 : Integer.parseInt(args[0]));
        interchangeable();
        unordered();
        overlap();
        provider();
        System.out.println("OutputQueueTest PASS");
    }

    private void issue() {
        var entry = new Entry(next++);
        int width = rng.nextInt(5) == 0 ? 1 + rng.nextInt(12) : 1;
        for (int i = 0; i < width; i++) entry.due.put(rng.nextInt(12), 1 + rng.nextLong(5000));
        live.add(entry);
        var outputs = new LinkedHashMap<>(entry.due);
        String recipe = "r" + entry.id;
        if (rng.nextBoolean()) {
            long id = ledger.dispatch(recipe, 1, outputs, false, List.of());
            check(id == entry.id);
            outputs.clear();
        } else {
            var rule = new GraphRecipe<>(recipe, recipe, List.of(), outputs);
            Long id = ledger.prepare(rule, 1, rule.executionOutputs(), List.of());
            check(id == entry.id);
            if (rng.nextBoolean()) pay(entry.due.keySet().iterator().next(), id);
            ledger.confirm(id);
        }
    }

    private static long consume(Map<Integer, Long> map, int key, long limit) {
        long old = map.getOrDefault(key, 0L), paid = Math.min(old, limit);
        if (old == paid) map.remove(key);
        else map.put(key, old - paid);
        return paid;
    }

    private void pay(int key, long preparing) {
        long total = supply.getOrDefault(key, 0L);
        for (Entry entry : live) total += entry.due.getOrDefault(key, 0L);
        check(ledger.receivable(key) == total);
        long received = rng.nextInt(3) == 0 ? total : rng.nextLong(total + 1);
        long left = received - consume(supply, key, received), immediate = 0;
        var events = new ArrayList<Return>();
        for (var it = live.iterator(); it.hasNext() && left > 0;) {
            Entry entry = it.next();
            long paid = consume(entry.due, key, left);
            if (paid > 0) {
                entry.untouched = false;
                events.add(new Return(entry.id, key, paid));
                if (entry.id == preparing) immediate += paid;
                if (entry.due.isEmpty()) it.remove();
                left -= paid;
            }
        }
        var actual = new ArrayList<Return>();
        var receipt = ledger.receive(key, received, preparing,
                (id, k, amount) -> actual.add(new Return(id, k, amount)));
        check(events.equals(actual) && left == 0);
        check(receipt.equals(new OutputObligations.Receipt<>(key, received, immediate, false)));
    }

    private void validate() {
        var expected = new LinkedHashMap<Integer, Long>();
        var saved = ledger.snapshot();
        check(saved.external().equals(supply) && next == saved.nextId() && saved.flights().size() == live.size());
        for (int i = 0; i < live.size(); i++) {
            Entry entry = live.get(i);
            var flight = saved.flights().get(i);
            check(flight.id() == entry.id && !flight.ambiguous() && flight.recipe().equals("r" + entry.id));
            check(entry.due.equals(flight.remaining()));
            check(List.copyOf(entry.due.keySet()).equals(List.copyOf(flight.remaining().keySet())));
            entry.due.forEach((key, n) -> expected.merge(key, n, Long::sum));
        }
        check(expected.equals(ledger.inFlight()));
        for (int key = 0; key < 12; key++) check(ledger.inFlight(key) == expected.getOrDefault(key, 0L));
        supply.forEach((key, n) -> expected.merge(key, n, Long::sum));
        check(expected.equals(ledger.all()) && expected.keySet().equals(ledger.receivableKeys()));
        check(ledger.hasFlights() == !live.isEmpty());
    }

    private void compare(int count) {
        for (int i = 0; i < count; i++) {
            int key = rng.nextInt(12);
            int op = rng.nextInt(100);
            if (op < 41 && live.size() < 64) issue();
            else if (op < 47 && !live.isEmpty()) {
                var entry = live.get(rng.nextInt(live.size()));
                if (entry.untouched) {
                    ledger.reject(entry.id);
                    live.remove(entry);
                }
            } else if (op < 53) {
                long n = 1 + rng.nextInt(1000);
                ledger.addExternal(Map.of(key, n));
                supply.merge(key, n, Long::sum);
            } else if (op < 60) ledger.deferExternal(key, consume(supply, key, rng.nextInt(300)));
            else pay(key, 0);
            if (i % 17 == 0) validate();
            if (i % 71 == 0) ledger = new OutputObligations<>(ledger.snapshot());
        }
        validate();
    }

    // An older save can have gaps and a different order from its numeric ids.
    // The head owns the first receipt even if its id is the greatest.
    private static void unordered() {
        var a = new OutputObligations.Flight<>(491L, "a", 1, Map.of(8, 2L), true);
        var b = new OutputObligations.Flight<>(132L, "b", 1, Map.of(8, 3L), true);
        var c = new OutputObligations.Flight<>(190L, "c", 1, Map.of(8, 4L), true);
        var queue = new OutputObligations<>(new OutputObligations.Snapshot<>(Map.of(), List.of(a, b, c), 492L));
        queue.confirm(491L);
        queue.reject(132L);
        queue.confirm(190L);
        check(!queue.ambiguous());
        check(queue.receive(8, 3, 491L).preparingAmount() == 2);
        check(queue.inFlight(8) == 3);
        check(queue.snapshot().flights().get(0).id() == 190L);
        long next = queue.dispatch("d", 2, Map.of(8, 2L), true, List.of());
        check(next == 492L);
        queue.returned(8, 5);
        queue.confirm(next);
        check(!queue.hasFlights());
        try {
            new OutputObligations<>(new OutputObligations.Snapshot<>(Map.of(), List.of(a, b, a), 492L));
            throw new AssertionError("duplicate owner");
        } catch (IllegalArgumentException expected) {
            check(expected.getMessage().contains("Duplicate"));
        }
    }

    private static void overlap() {
        var outputs = new LinkedHashMap<Integer, Long>();
        outputs.put(2, 1L);
        outputs.put(7, 4L);
        var queue = new OutputObligations<Integer>(Map.of());
        long a = queue.dispatch("a", 1, outputs, true, List.of());
        long b = queue.dispatch("b", 1, outputs, true, List.of());
        for (int i = 0; i < 3; i++) queue.dispatch("tail", 1, Map.of(2, 2L), false);
        queue.confirm(b);
        queue.confirm(a);
        check(queue.receive(2, 4, b).preparingAmount() == 1);
        check(queue.inFlight(2) == 4 && queue.inFlight(7) == 8);
        queue = new OutputObligations<>(queue.snapshot());
        check(queue.receive(7, 5, a).preparingAmount() == 4);
        check(queue.receive(7, 3, b).preparingAmount() == 3);
        queue.returned(2, 4);
        check(!queue.hasFlights());
    }

    private static void interchangeable() {
        var ledger = new OutputObligations<Integer>(Map.of());
        var choices = List.of(new OutputObligations.ReturnChoice<>(0, 1, Set.of(1, 2), 2),
                new OutputObligations.ReturnChoice<>(1, 1, Set.of(1, 2), 5));
        var outputs = Map.of(1, 7L, 3, 1L);
        ledger.dispatch("a", 1, outputs, false, choices);
        long second = ledger.dispatch("b", 1, outputs, true, choices);
        long third = ledger.dispatch("c", 1, outputs, false, choices);
        ledger.reject(second);
        check(!ledger.compatible(Map.of(2, 1L), List.of()));
        check(ledger.receivable(2) == 14 && ledger.inFlight(2) == 0 && ledger.inFlight(1) == 14);
        ledger.returned(3, 1);
        ledger.returned(2, 3);
        var saved = ledger.snapshot();
        ledger = new OutputObligations<>(saved);
        check(ledger.snapshot().equals(saved));
        var receipt = ledger.receive(2, 6, third);
        check(receipt.changed() && receipt.predicted() == 1 && receipt.preparingAmount() == 2);
        check(ledger.receivable(1) == 5 && ledger.receivable(2) == 5 && ledger.receivable(3) == 1);
        ledger.returned(1, 5);
        check(!ledger.hasChoices() && ledger.compatible(Map.of(2, 1L), List.of()));
        check(ledger.receivableKeys().equals(Set.of(3)));
        ledger.returned(3, 1);
        check(!ledger.hasFlights());
    }

    private static void provider() {
        var ledger = new OutputObligations<Integer>(Map.of());
        Object pool = new Object();
        var completed = new ArrayList<Long>();
        var observer = new OutputObligations.ReturnObserver<Integer>() {
            public void returned(long owner, Integer key, long count) {}
            public void completed(long owner, Object resource) {
                check(resource == pool);
                completed.add(owner);
            }
        };
        var rule = new GraphRecipe<>("r", "r", List.of(), Map.of(1, Long.MAX_VALUE, 2, 1L));
        var id = ledger.prepare(rule, 1, rule.executionOutputs(), List.of());
        ledger.confirm(id, pool);
        ledger.receive(1, Long.MAX_VALUE - 1, 0, observer);
        check(ledger.outputProbeTicket(1, "r", 1, true) == 0);
        ledger.receive(2, 1, 0, observer);
        check(ledger.outputProbeTicket(1, "r", 1, true) == id && completed.isEmpty());
        ledger.receive(1, 1, 0, observer);
        check(completed.equals(List.of(id)));
    }

    private static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }
}
