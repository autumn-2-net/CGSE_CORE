// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;

import static java.math.BigInteger.*;

/** A translated conflict can only be used with every guard from its producer. */
public final class ConflictRetentionStopTest {
    public static void main(String[] args) {
        interruptedCopy();
        interleaved();
        tightMemory();
    }

    private static CountConflict fact(int n) {
        return new CountConflict(List.of(CountConflict.bound(0, valueOf(n), true)));
    }

    private static CountMapping pullback(int shift, boolean on) {
        var sum = new CountMapping.Expression(Map.of(1, ONE, 2, ONE), valueOf(-shift));
        return new CountMapping(List.of(sum), List.of(CountConflict.bound(0, on ? ONE : ZERO, on)));
    }

    private static void interruptedCopy() {
        var facts = List.of(fact(1), fact(2), fact(3));
        var mapping = pullback(2, true);
        // Stop at each checkpoint in the second copy, including the gaps
        // between reserving scratch, translating, and settling actual usage.
        for (int stop = 1; ; stop++) {
            var pool = new PlanningMemory(8192);
            var checks = new AtomicInteger();
            var b = new PlanningBudget(0, 1024, () -> checks.decrementAndGet() == 0).memory(pool);
            boolean complete = false;
            try (var archive = new CountMapping.Archive(b)) {
                archive.collect(facts, () -> facts.subList(0, 1), null);
                long baseline = b.reservedBytes();
                checks.set(stop);
                try {
                    complete = archive.collect(mapping, () -> facts, () -> mapping);
                    if (!complete || archive.snapshot().size() != 4) throw new AssertionError("unfinished handoff");
                } catch (CancellationException expected) {
                    if (!archive.snapshot().equals(List.of(facts.get(0))) || b.reservedBytes() != baseline || pool.used() != baseline)
                        throw new AssertionError("partial copy at " + stop);
                }
            } finally {
                if (b.reservedBytes() != 0 || pool.used() != 0) throw new AssertionError("cancelled transfer leaked");
                b.closeMemory();
            }
            if (complete) return;
        }
    }

    private static void interleaved() {
        var b = new PlanningBudget(0, 2_000_000, 2L << 20, () -> false, () -> 0);
        var source = new ArrayList<CountConflict>();
        for (int i = 1; i <= 257; i++) source.add(fact(i));
        // Equal but independent sources use different conditions and offsets.
        var other = new ArrayList<>(source);
        var copies = new AtomicInteger();
        try (var archive = new CountMapping.Archive(b)) {
            boolean left = false, right = false;
            while (!left || !right) {
                if (!left) left = CountFrontierChecks.visit(b, 1, () -> archive.collect(source, () -> source,
                        () -> { copies.incrementAndGet(); return pullback(2, true); }));
                if (!right) right = CountFrontierChecks.visit(b, 17, () -> archive.collect(other, () -> other,
                        () -> { copies.incrementAndGet(); return pullback(3, false); }));
            }
            var kept = archive.snapshot();
            if (copies.get() != 2 || kept.size() != 2 * source.size() || new HashSet<>(kept).size() != kept.size())
                throw new AssertionError("missing or repeated conflict in a resumed transfer");
            for (int enabled = 0; enabled <= 1; enabled++) for (int sum = 0; sum <= 261; sum++) {
                var point = new BigInteger[]{valueOf(enabled), valueOf(sum / 2), valueOf(sum - sum / 2)};
                int excluded = 0;
                for (var entry : kept) if (entry.impliedBy(point, point, b)) excluded++;
                if (excluded != Math.min(source.size(), Math.max(0, sum - (enabled == 1 ? 2 : 3))))
                    throw new AssertionError("incorrect guard or origin at " + Arrays.toString(point));
            }
        }
        if (b.reservedBytes() != 0) throw new AssertionError("delivered conflict leaked");
    }

    private static void tightMemory() {
        var b = new PlanningBudget(0, 4096, 2048, () -> false, () -> 0);
        b.parked(shortage -> { throw new AssertionError("speculative copy evicted a live search"); });
        var terms = new LinkedHashMap<Integer, BigInteger>();
        for (int i = 0; i < 64; i++) terms.put(i, ONE);
        var wide = new CountConflict(List.of(new ExactLinearProgram.Constraint(terms, ONE)));
        var facts = List.of(wide, fact(1), fact(2), fact(3));
        var identity = CountMapping.representatives(terms.keySet().stream().mapToInt(Integer::intValue).toArray());
        try (var archive = new CountMapping.Archive(b); var scope = b.retained(archive)) {
            archive.collect(facts, () -> facts, () -> identity);
            if (!archive.snapshot().equals(facts.subList(1, 4))) throw new AssertionError("wide fact hid smaller ones");
            long bytes = b.availableBytes() + 1;
            b.reserve(bytes);
            if (!archive.snapshot().equals(facts.subList(1, 3))) throw new AssertionError("wrong eviction size");
            b.release(bytes);
        }
        if (b.reservedBytes() != 0) throw new AssertionError("evicted conflict leaked");
    }
}
