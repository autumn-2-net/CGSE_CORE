// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

public final class JitContestedPoolTest {
    private static final class Ledger implements OutputObligations.ReturnObserver<String> {
        long total;
        final List<Object> known = new ArrayList<>();
        final List<Object> tentative = new ArrayList<>();

        @Override public void returned(long id, String key, long amount) { total += amount; }
        @Override public void completed(long id, Object pool) { known.add(pool); }
        @Override public void possible(long id, Object pool) { tentative.add(pool); }
    }

    private static void add(OutputObligations<String> book, Object token, Map<String, Long> outputs) {
        book.confirm(book.dispatch("provider", 1, outputs, false, List.of()), token);
    }

    private static void provenance() {
        Object a = new String("slot"), b = new String("slot"); // equal but distinct live pools
        for (int mode = 0; mode < 6; mode++) {
            var book = new OutputObligations<String>(Map.of());
            var ledger = new Ledger();
            add(book, a, Map.of("x", 2L));
            add(book, mode == 0 ? a : mode == 3 ? null : b, Map.of("x", 1L));
            if (mode == 2) book = new OutputObligations<>(book.snapshot());
            if (mode == 4) book.addExternal(Map.of("x", 1L));
            if (mode == 5) book.receive("x", 1, 0, ledger);
            book.receive("x", book.receivable("x"), 0, ledger);
            check(book.receivable("x") == 0 && ledger.total == 3, "wrong physical amount");
            check(ledger.known.size() == (mode == 0 ? 2 : 0), "false definite release");
            check(ledger.tentative.size() == (mode == 1 ? 2 : mode == 5 ? 1 : 0), "wrong confidence");
            if (mode == 1) check(ledger.tentative.get(0) == a && ledger.tentative.get(1) == b, "provider identity");
            if (mode == 5) check(ledger.tentative.get(0) == b, "partial ambiguity");
        }
        var book = new OutputObligations<String>(Map.of());
        var ledger = new Ledger();
        add(book, a, Map.of("x", 1L, "y", 1L));
        add(book, b, Map.of("x", 1L));
        book.receive("x", 1, 0, ledger);
        book.receive("y", 1, 0, ledger);
        check(ledger.known.isEmpty() && ledger.tentative.isEmpty(), "intermediate ambiguity erased by last output");
    }

    private static void capacity() {
        Object pool = new Object();
        for (boolean busy : new boolean[] {false, true}) {
            var retries = new JitRetryQueue();
            for (int i = 0; i < 4; i++) retries.schedule(i, 0, 5, 0, pool, 1);
            int first = retries.poolReturned(100, pool, true);
            check(first >= 0 && retries.nextDue() == 5, "speculative wake");
            for (long id = 101; id < 201; id++)
                check(retries.poolReturned(id, pool, true) == -1, "unbounded simultaneous probes");
            retries.selected(first, 1);
            if (busy) {
                retries.schedule(first, 1, 6, 0, pool, 1);
                check(retries.afterGrant(1) < 0 && retries.due(4) < 0, "busy borrowed probe renewed its deadline");
                var unique = new HashSet<Integer>();
                for (int i = 0; i < 4; i++) {
                    int due = retries.due(5);
                    check(due >= 0 && unique.add(due), "lost or repeated waiter");
                }
                check(unique.contains(first) && retries.due(5) < 0, "stale probe");
            } else {
                retries.clear(first, true);
                retries.accepted(pool, 1);
                int second = retries.afterGrant(1);
                check(second >= 0 && second != first && retries.afterGrant(1) < 0, "one nomination per grant");
                retries.accepted(pool, 1);
                retries.schedule(second, 1, 6, 0, pool, 1);
                check(retries.afterGrant(1) < 0, "busy left a speculative nomination behind");
            }
        }
    }

    private static void priority(boolean reversed) {
        var outputs = new LinkedHashMap<String, Long>();
        outputs.put(reversed ? "x" : "other", 1L);
        outputs.put(reversed ? "other" : "x", 1L);
        var raw = List.of(new GraphRecipe.Slot<>("raw", 1));
        var rules = Map.of("a", new GraphRecipe<>("a", "a", raw, outputs),
                "b", new GraphRecipe<>("b", "b", raw, Map.of("x", 1L)),
                "c", new GraphRecipe<>("c", "c", List.of(new GraphRecipe.Slot<>("x", 1),
                        new GraphRecipe.Slot<>("other", 1)), Map.of("goal", 1L)));
        var word = new PlanStep.Sequence(List.of(new PlanStep.Batch("a", 2), new PlanStep.Batch("b", 1),
                new PlanStep.Batch("c", 2)));
        var counts = Map.of("a", BigInteger.TWO, "b", BigInteger.ONE, "c", BigInteger.TWO);
        var frontier = new JitMaterialFrontier<>(word, counts, rules, key -> key.equals("raw") ? 3 : 0, null);
        check(frontier.unstartedWriter("a") && frontier.unstartedWriter("b") &&
                !frontier.unstartedWriter("c"), "wrong contested sources");
        frontier.accepted("a", 1, false, id -> {});
        check(!frontier.unstartedWriter("a") && frontier.unstartedWriter("b"), "grant did not retire rank");
    }

    public static void main(String[] args) {
        provenance();
        capacity();
        priority(false);
        priority(true);
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
