// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

/** Literal per-unit owner queues, disjoint domains, split payments and restarts. */
public final class OutputChoiceLineTest {
    private static final int WIDTH = 9;
    private static final int ALIAS = 1000;
    private static final int FIXED = -1;

    public static void main(String[] args) {
        for (long seed : List.of(90571L, 131337L, 115781L)) drains(seed);
        invalid();
        domains();
        overflow();
        System.out.println("OutputChoiceLineTest PASS");
    }

    private static void drains(long seed) {
        var random = new Random(seed);
        var ledger = new OutputObligations<Integer>(Map.of());
        var unit = new ArrayList<ArrayDeque<Long>>();
        var rejected = new ArrayList<Long>();
        for (int i = 0; i < WIDTH; i++) unit.add(new ArrayDeque<>());
        int live = 0;
        for (int i = 1; i <= 1024; i++) {
            var choices = new ArrayList<OutputObligations.ReturnChoice<Integer>>();
            var amounts = new LinkedHashMap<Integer, Long>();
            boolean reject = random.nextInt(4) == 0;
            for (int j = 0; j < 5; j++) {
                int key = j % 2 == 0 ? i % WIDTH : random.nextInt(WIDTH);
                long n = 1 + random.nextInt(7);
                choices.add(new OutputObligations.ReturnChoice<>(j, key, Set.of(key, key + ALIAS), n));
                amounts.merge(key, n, Long::sum);
                if (!reject) for (int k = 0; k < n; k++) unit.get(key).add((long) i);
            }
            amounts.put(FIXED, 1L);
            long owner = ledger.dispatch("r", 1, amounts, reject, choices);
            check(owner == i);
            if (reject) rejected.add(owner);
            else live++;
        }
        java.util.Collections.shuffle(rejected, random);
        for (long owner : rejected) ledger.reject(owner);
        check(!ledger.ambiguous() && ledger.receivable(FIXED) == live);
        int calls = 0;
        while (ledger.hasChoices()) {
            int i = random.nextInt(WIDTH);
            var due = unit.get(i);
            int actual = random.nextBoolean() ? i : i + ALIAS;
            check(ledger.receivable(actual) == due.size());
            if (due.isEmpty()) {
                check(!ledger.variableKey(actual));
                continue;
            }
            int n = 1 + random.nextInt(Math.min(57, due.size()));
            long preparing = due.getFirst(), paid = 0;
            var sequence = new ArrayList<Long>();
            for (int j = 0; j < n; j++) {
                long owner = due.removeFirst();
                sequence.add(owner);
                if (owner == preparing) paid++;
            }
            var observed = new ArrayList<Long>();
            var receipt = ledger.receive(actual, n, preparing, (owner, key, amount) -> {
                check(key == actual);
                for (int j = 0; j < amount; j++) observed.add(owner);
            });
            check(sequence.equals(observed) && receipt.preparingAmount() == paid);
            check(receipt.predicted() == i && receipt.changed() == (actual != i) && receipt.amount() == n);
            check(ledger.receivable(i + ALIAS) == due.size() && ledger.inFlight(i) == due.size());
            check(ledger.inFlight(i + ALIAS) == 0);
            if (++calls % 103 == 0) {
                var saved = ledger.snapshot();
                ledger = new OutputObligations<>(saved);
                check(saved.equals(ledger.snapshot()));
            }
        }
        for (var queue : unit) check(queue.isEmpty());
        check(ledger.all().equals(Map.of(FIXED, (long) live)));
        ledger.returned(FIXED, live);
        check(!ledger.hasFlights());
    }

    private static void invalid() {
        var ledger = new OutputObligations<Integer>(Map.of());
        var a = new OutputObligations.ReturnChoice<>(1, 1, Set.of(1, 2), 3);
        var b = new OutputObligations.ReturnChoice<>(2, 1, Set.of(1, 3), 3);
        var c = new OutputObligations.ReturnChoice<>(3, 2, Set.of(1, 2), 3);
        for (var domain : List.of(List.of(a), List.of(a, b), List.of(a, c), List.of(a, a, a))) {
            try {
                ledger.dispatch("r", 1, Map.of(1, 6L), false, domain);
                throw new AssertionError("invalid ownership accepted");
            } catch (IllegalArgumentException expected) { /* malformed contract */ }
            check(!ledger.hasFlights() && !ledger.hasChoices());
        }
        ledger.dispatch("r", 1, Map.of(1, 6L), false, List.of(a, a));
        check(!ledger.compatible(Map.of(2, 5L), List.of()));
        check(!ledger.compatible(Map.of(1, 3L), List.of(b)));
        var before = ledger.snapshot();
        try {
            ledger.returned(2, 7);
            throw new AssertionError("overpayment accepted");
        } catch (IllegalStateException expected) { /* no partial update */ }
        check(before.equals(ledger.snapshot()));
    }

    private static void domains() {
        var ledger = new OutputObligations<Integer>(Map.of(4, 1L));
        var base = new OutputObligations.ReturnChoice<>(0, 1, Set.of(1, 2), 1);
        ledger.dispatch("live", 1, Map.of(1, 1L, 3, 1L), false, List.of(base));
        var random = new Random(374185);
        for (int test = 0; test < 10000; test++) {
            // A literal check over the five possible keys: fixed products
            // may not be variable, and any intersecting domains must match.
            var amounts = new LinkedHashMap<Integer, Long>();
            var choices = new ArrayList<OutputObligations.ReturnChoice<Integer>>();
            int count = random.nextInt(5);
            for (int i = 0; i < count; i++) {
                int key = random.nextInt(5);
                var keys = new java.util.HashSet<Integer>();
                keys.add(key);
                if (random.nextBoolean()) keys.add(random.nextInt(5));
                var part = new OutputObligations.ReturnChoice<>(i, key, keys, 1 + random.nextInt(3));
                choices.add(part);
                amounts.merge(key, part.amount(), Long::sum);
            }
            for (int i = 0; i < 5; i++) if (random.nextInt(4) == 0) amounts.merge(i, 1L, Long::sum);
            if (!choices.isEmpty() && random.nextInt(5) == 0) amounts.remove(choices.get(0).predicted());

            boolean valid = true, compatible = true;
            for (int i = 0; i < 5; i++) {
                long fixed = amounts.getOrDefault(i, 0L);
                OutputObligations.ReturnChoice<Integer> member = null;
                for (var a : choices) {
                    if (a.predicted() == i) fixed -= a.amount();
                    if (!a.allowed().contains(i)) continue;
                    if (member != null && (!member.predicted().equals(a.predicted()) ||
                            !member.allowed().equals(a.allowed()))) valid = false;
                    member = a;
                    if (i == 3 || i == 4 || base.allowed().contains(i) &&
                            (!base.predicted().equals(a.predicted()) || !base.allowed().equals(a.allowed())))
                        compatible = false;
                }
                if (fixed < 0 || fixed != 0 && member != null) valid = false;
                if (fixed > 0 && base.allowed().contains(i)) compatible = false;
            }
            try {
                boolean observed = ledger.compatible(amounts, choices);
                check(valid && observed == compatible);
            } catch (IllegalArgumentException malformed) {
                check(!valid);
            }
        }
    }

    private static void overflow() {
        var ledger = new OutputObligations<Integer>(Map.of());
        for (long n : List.of(Long.MAX_VALUE, 1L)) {
            var choice = new OutputObligations.ReturnChoice<>(0, 1, Set.of(1, 2), n);
            ledger.dispatch("r", 1, Map.of(1, n), true, List.of(choice));
        }
        try {
            ledger.receivable(2);
            throw new AssertionError("owner total wrapped");
        } catch (ArithmeticException expected) { /* checked aggregate */ }
        ledger.reject(2);
        check(ledger.receivable(1) == Long.MAX_VALUE);
        ledger.returned(2, Long.MAX_VALUE);
        check(!ledger.hasChoices() && !ledger.hasFlights());
    }

    private static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }
}
