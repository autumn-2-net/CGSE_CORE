// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.cgse.core.ExactLinearProgram.Constraint;

import static java.math.BigInteger.*;

/** Independent point sets and interval arithmetic for both original ConflictPoolProbe runs. */
public final class HistoricalConflictPoolTest {
    public static void main(String[] args) {
        scopeAndImplication();
        agreement();
        intervals();
        capacity();
        interruption();
    }

    private static PlanningBudget budget(long bytes) {
        return new PlanningBudget(0, 100_000_000, bytes, () -> false, System::nanoTime);
    }

    private static CountConflict forbidden(Constraint... rows) {
        return new CountConflict(List.of(rows));
    }

    private static Constraint cap(int i, int upper) {
        return CountConflict.bound(i, valueOf(upper), false);
    }

    private static void check(boolean value, String why) {
        if (!value) throw new AssertionError(why);
    }

    private static void scopeAndImplication() {
        var b = budget(4L << 20);
        try (var pool = new CountConflictPool(b); var separate = new CountConflictPool(b)) {
            var x = cap(0, 3);
            var y = CountConflict.bound(1, TWO, true);
            var first = forbidden(x, y);
            var duplicate = forbidden(y, x);
            pool.add(List.of(first));
            var revision = pool.revision();
            pool.add(List.of(duplicate, forbidden(cap(0, 2), CountConflict.bound(1, valueOf(3), true), cap(2, 4))));
            check(pool.revision() == revision && pool.snapshot().equals(List.of(first)), "subsumed publication");
            var wider = forbidden(cap(0, 4));
            pool.add(List.of(wider));
            check(pool.snapshot().equals(List.of(wider)), "lost stronger exclusion");
            var unrelated = forbidden(cap(2, 0));
            pool.add(List.of(unrelated));
            pool.used(List.of(unrelated));
            check(pool.snapshot().get(0).equals(unrelated), "invisible priority");
            var old = pool.snapshot();
            long all = b.availableBytes();
            b.reserve(all);
            try {
                pool.add(List.of(duplicate, forbidden()));
                check(pool.snapshot().equals(List.of(forbidden())), "lost unconditional contradiction");
            } finally { b.release(all); }
            check(separate.isEmpty() && old.contains(unrelated), "scope or snapshot mutation");
            try {
                old.add(first);
                throw new AssertionError("mutable publication");
            } catch (UnsupportedOperationException expected) {}
        }
        check(b.reservedBytes() == 0, "closed scope leak");
        try (var pool = new CountConflictPool(b); var pressure = b.retained(pool)) {
            var cover = forbidden(cap(0, 2));
            var alias = forbidden(cap(0, 1), cap(1, 4));
            pool.add(List.of(cover, alias));
            long paid = b.nodes();
            for (int i = 0; i < 10_000; i++) pool.add(List.of(alias));
            check(b.nodes() == paid && pool.snapshot().equals(List.of(cover)), "repeated containment");
            long request = b.availableBytes() + 1;
            b.reserve(request);
            b.release(request);
            check(pool.snapshot().contains(cover), "lost live evidence ahead of an alias");
            b.reserve(b.memoryLimitBytes());
            b.release(b.memoryLimitBytes());
            check(pool.isEmpty(), "cache survived complete withdrawal");
            pool.add(List.of(alias));
            check(pool.snapshot().contains(alias), "alias suppressed after covering eviction");
        }
        check(b.reservedBytes() == 0, "alias leak");
    }

    private static BitSet excluded(Collection<CountConflict> clauses) {
        var result = new BitSet(343);
        for (var item : clauses) {
            points: for (int n = 0; n < 343; n++) {
                if (result.get(n)) continue;
                int[] x = {n % 7 - 3, n / 7 % 7 - 3, n / 49 - 3};
                for (var row : item.assumptions()) {
                    int sum = 0;
                    for (var term : row.terms().entrySet())
                        sum += x[term.getKey()] * term.getValue().intValueExact();
                    if (sum > row.upper().intValueExact()) continue points;
                }
                result.set(n);
            }
        }
        return result;
    }

    private static void agreement() {
        var rng = new Random(9260413);
        for (int round = 0; round < 500; round++) {
            var b = budget(1L << 20);
            try (var pool = new CountConflictPool(b)) {
                var all = new ArrayList<CountConflict>();
                var oracle = new BitSet(343);
                for (int j = 0; j < 24; j++) {
                    var rows = new ArrayList<Constraint>();
                    int n = 1 + rng.nextInt(4);
                    for (int k = 0; k < n; k++) {
                        var terms = new LinkedHashMap<Integer, BigInteger>();
                        for (int v = 0; v < 3; v++) if (rng.nextBoolean()) terms.put(v, valueOf(rng.nextInt(7) - 3));
                        rows.add(new Constraint(terms, valueOf(rng.nextInt(13) - 6)));
                    }
                    if (!all.isEmpty() && rng.nextInt(3) == 0) {
                        rows = new ArrayList<>(all.get(rng.nextInt(all.size())).assumptions());
                        Collections.shuffle(rows, rng);
                    }
                    var next = new CountConflict(rows);
                    all.add(next);
                    pool.add(List.of(next));
                    oracle.or(excluded(List.of(next)));
                    if (j % 6 == 0 || j == 23)
                        check(oracle.equals(excluded(pool.snapshot())), "exclusion changed at " + round + "/" + j);
                }
            }
            check(b.reservedBytes() == 0, "random pool leak");
        }
        var b = budget(16L << 20);
        try (var pool = new CountConflictPool(b)) {
            var rows = new ArrayList<Constraint>();
            for (int i = 0; i < 6; i++) rows.add(cap(i, 0));
            var random = new Random(178123);
            for (int i = 0; i < 1500; i++) {
                Collections.shuffle(rows, random);
                pool.add(List.of(new CountConflict(rows)));
            }
            check(pool.snapshot().size() == 1, "duplicate permutation");
            var low = new BigInteger[6];
            var high = new BigInteger[6];
            Arrays.fill(low, ZERO);
            Arrays.fill(high, ONE);
            for (int i = 0; i < 2000; i++) check(pool.snapshot().get(0).propagate(low, high, b) == null,
                    "ambiguous disjunction forced a row");
        }
        check(b.reservedBytes() == 0, "permutation leak");
    }

    private static BigInteger extreme(Constraint row, BigInteger[] lo, BigInteger[] hi, boolean maximum) {
        BigInteger value = ZERO;
        for (var term : row.terms().entrySet()) {
            var coordinate = (term.getValue().signum() > 0) == maximum ? hi : lo;
            if (coordinate[term.getKey()] == null) return null;
            value = value.add(coordinate[term.getKey()].multiply(term.getValue()));
        }
        return value;
    }

    private static void intervals() {
        var r = new Random(641041);
        var b = budget(1L << 20);
        for (int run = 0; run < 100_000; run++) {
            var rows = new ArrayList<Constraint>();
            int n = r.nextInt(7);
            for (int i = 0; i < n; i++) {
                var terms = new LinkedHashMap<Integer, BigInteger>();
                for (int j = 0; j < 4; j++) if (r.nextBoolean()) terms.put(j, valueOf(r.nextInt(9) - 4));
                BigInteger limit = valueOf(r.nextInt(41) - 20);
                if (run % 17 == 0) {
                    BigInteger scale = ONE.shiftLeft(130).add(ONE);
                    terms.replaceAll((k, v) -> v.multiply(scale));
                    limit = limit.multiply(scale).add(ONE);
                }
                rows.add(new Constraint(terms, limit));
            }
            BigInteger[] lo = new BigInteger[4], hi = new BigInteger[4];
            for (int j = 0; j < 4; j++) {
                lo[j] = valueOf(r.nextInt(9) - 4);
                hi[j] = r.nextInt(4) == 0 ? null : lo[j].add(valueOf(r.nextInt(6)));
            }
            var clause = new CountConflict(rows);
            var forced = new ArrayList<Constraint>();
            var open = new ArrayList<Constraint>();
            boolean impossible = false;
            for (var row : clause.assumptions()) {
                var low = extreme(row, lo, hi, false);
                var high = extreme(row, lo, hi, true);
                if (low != null && low.compareTo(row.upper()) > 0) impossible = true;
                if (high != null && high.compareTo(row.upper()) <= 0) forced.add(row);
                else open.add(row);
            }
            check(clause.impliedBy(lo, hi, b) == open.isEmpty(), "wrong closure");
            var hit = clause.propagate(lo, hi, b);
            check((hit == null) == (impossible || open.size() > 1), "wrong propagation");
            if (hit == null) continue;
            check(hit.premises().equals(forced), "lost premises");
            if (open.isEmpty()) check(hit.row() == null, "missed contradiction");
            else {
                var row = open.get(0);
                var cut = hit.row();
                check(row.terms().size() == cut.terms().size() && row.upper().add(cut.upper()).equals(ONE.negate()),
                        "wrong complement");
                for (var term : row.terms().entrySet())
                    check(term.getValue().negate().equals(cut.terms().get(term.getKey())), "wrong coefficient");
            }
        }
        check(b.reservedBytes() == 0, "propagation leak");
    }

    private static void capacity() {
        var b = budget(1500);
        try (var pool = new CountConflictPool(b)) {
            var first = forbidden(cap(0, 0));
            pool.add(List.of(first));
            long held = b.reservedBytes();
            pool.add(List.of(forbidden(cap(1, 0))));
            check(pool.snapshot().equals(List.of(first)) && b.reservedBytes() == held, "optional refusal");
        }
        check(b.reservedBytes() == 0, "refusal leak");
        var huge = ONE.shiftLeft(600_000);
        var multi = new ArrayList<Constraint>();
        for (int i = 0; i < 250; i++) multi.add(cap(i, 0));
        var shapes = List.of(forbidden(new Constraint(Map.of(0, huge, 1, ONE), ZERO)),
                forbidden(new Constraint(Map.of(0, ONE), huge)), new CountConflict(multi));
        for (var shape : shapes) {
            for (long bytes : new long[]{64L << 10, 1L << 20}) {
                var capped = budget(bytes);
                try (var pool = new CountConflictPool(capped)) {
                    pool.add(List.of(shape));
                    check(pool.isEmpty() == (bytes == 64L << 10), "wrong byte admission");
                    check(capped.reservedBytes() <= bytes, "overcommit");
                }
                check(capped.reservedBytes() == 0, "shape leak");
            }
        }
    }

    private static void interruption() {
        var cancel = new AtomicBoolean();
        var calls = new AtomicInteger();
        var b = new PlanningBudget(0, 1_000_000, 1L << 20,
                () -> cancel.get() && calls.incrementAndGet() > 3, System::nanoTime);
        try (var pool = new CountConflictPool(b)) {
            for (int i = 0; i < 10; i++) pool.add(List.of(forbidden(cap(i, 0))));
            long held = b.reservedBytes();
            cancel.set(true);
            try {
                pool.add(List.of(forbidden(cap(12, 0))));
                throw new AssertionError("ignored cancellation");
            } catch (CancellationException expected) { cancel.set(false); }
            check(b.reservedBytes() == held && pool.snapshot().size() == 10, "partial admission");
        }
        check(b.reservedBytes() == 0, "cancel leak");
        var exhausted = new PlanningBudget(0, 3, 1L << 20, () -> false, System::nanoTime);
        try (var pool = new CountConflictPool(exhausted)) {
            try {
                for (int i = 0; i < 20; i++) pool.add(List.of(forbidden(cap(i, 0))));
                throw new AssertionError("uncharged checks");
            } catch (PlanningBudget.Exhausted stop) {
                check(stop.limit() == PlanningBudget.Limit.SEARCH_LIMIT, "unexpected stop");
            }
        }
        check(exhausted.reservedBytes() == 0, "exhaustion leak");
    }
}
