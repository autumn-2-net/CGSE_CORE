// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import org.cgse.core.ExactLinearProgram.Constraint;

import static java.math.BigInteger.*;

public final class CountCutPoolTest {
    public static void main(String[] args) {
        signedImplications();
        snapshots();
        seededPropagation();
    }

    private static void signedImplications() {
        var budget = new PlanningBudget(0, 1_000_000, 1L << 20, () -> false, System::nanoTime);
        for (int limit = -5; limit <= 5; limit++) {
            var row = new Constraint(Map.of(0, valueOf(-4), 1, TWO), valueOf(limit));
            var guard = new CountGuard(2, row);
            var exclusion = new CountConflict(List.of(CountConflict.opposite(row)));
            var implication = guard.conflict();
            for (int x = 0; x < 6; x++) for (int y = 0; y < 6; y++) for (int z = 0; z < 3; z++) {
                var point = new BigInteger[] { valueOf(x), valueOf(y), valueOf(z) };
                boolean over = -4 * x + 2 * y > limit;
                if (exclusion.impliedBy(point, point, budget) != over ||
                        implication.impliedBy(point, point, budget) != (over && z > 0))
                    throw new AssertionError("integer complement changed the scope");
            }
        }
    }

    private static void seededPropagation() {
        var b = new PlanningBudget(0, 1_000_000, 1L << 20, () -> false, System::nanoTime);
        var domain = List.of(CountConflict.bound(0, TEN, false));
        var share = List.of(CountConflict.bound(0, TWO, false));
        try (var root = new CountBounds(1, domain, b, 1)) {
            root.learnGlobal(share);
            while (!root.step()) {}
            if (!TWO.equals(root.upperBounds()[0])) throw new AssertionError("global tightening not used");
            var childDomain = List.of(domain.get(0), CountConflict.bound(0, valueOf(3), true));
            try (var image = root.snapshot(); var child = new CountBounds(1, childDomain, b, 1, image)) {
                long memory = b.reservedBytes();
                child.learnGlobal(share);
                if (memory != b.reservedBytes()) throw new AssertionError("inherited row installed twice");
                while (!child.step()) {}
                var reasons = child.conflictingAssumptions();
                if (!child.blocked() || reasons == null || !reasons.get(0) || reasons.cardinality() != 1)
                    throw new AssertionError("shared inequality lost its local premise");
            }
        }
        if (b.reservedBytes() != 0) throw new AssertionError("lost propagation workspace");
    }

    private static void snapshots() {
        long bytes = 1L << 20;
        var b = new PlanningBudget(0, 1_000_000, bytes, () -> false, System::nanoTime);
        try (var cuts = new CountCutPool(b); var pressure = b.retained(cuts)) {
            var global = CountConflict.bound(1, valueOf(5), false);
            var loose = new CountGuard(0, CountConflict.bound(1, valueOf(3), false));
            var tight = new CountGuard(0, CountConflict.bound(1, TWO, false));
            var other = new CountGuard(2, CountConflict.bound(1, ONE, false));
            cuts.offer(global);
            cuts.offer(loose);
            cuts.offer(other);
            var old = cuts.guards();
            cuts.offer(tight);
            cuts.offer(loose);
            if (!cuts.snapshot().equals(List.of(global)) || !Set.copyOf(cuts.guards()).equals(Set.of(tight, other)) ||
                    !Set.copyOf(old).equals(Set.of(loose, other)))
                throw new AssertionError("a guard contaminated its sibling, the original domain, or an issued snapshot");

            Map<Integer, BigInteger> terms = new LinkedHashMap<>();
            for (int i = 3; i < 320; i++) {
                terms.put(i, ONE);
                cuts.offer(new CountGuard(i, global));
                cuts.offer(CountConflict.bound(i, TWO, false));
            }
            var wide = new Constraint(terms, ONE);
            if (!cuts.offer(wide) || cuts.guards().size() != 319 || cuts.snapshot().size() != 319)
                throw new AssertionError("lost distinct scoped rows with available storage");
            cuts.used(List.of(global), tight);
            var oldRows = cuts.snapshot();
            var oldGuards = cuts.guards();
            long available = b.availableBytes();
            b.reserve(available);
            try {
                if (cuts.offer(CountConflict.bound(321, ONE, false)))
                    throw new AssertionError("optional insertion evicted a paid row");
            } finally {
                b.release(available);
            }
            long request = available + 1;
            b.reserve(request);
            b.release(request);
            if (cuts.guards().size() + cuts.snapshot().size() != 637 || !cuts.snapshot().contains(global) ||
                    !cuts.guards().contains(tight) || oldGuards.size() + oldRows.size() != 638)
                throw new AssertionError("cleared too much under one-byte pressure or damaged an issued snapshot");
        }
        if (b.availableBytes() != bytes) throw new AssertionError("leaked cut storage");
    }
}
