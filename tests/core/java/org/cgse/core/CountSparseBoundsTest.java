// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;

/** Wide direct roots, pressure and conditional clauses on opposite ends of a sparse model. */
public final class CountSparseBoundsTest {
    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }

    private static PlanningBudget budget() {
        return new PlanningBudget(0, 2_000_000, 2_000_000, 0, 64L << 20, () -> false, System::nanoTime);
    }

    private static BigInteger[] filled(int n, BigInteger value) {
        var values = new BigInteger[n];
        Arrays.fill(values, value);
        return values;
    }

    private static void roots(int n) {
        var b = budget();
        var low = filled(n, ZERO);
        var high = filled(n, TWO);
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        for (int i = 1; i <= 96; i++)
            rows.add(new ExactLinearProgram.Constraint(Map.of(n - i, TWO), valueOf(3)));
        try (var models = CountModelViews.create(rows, low, high, b);
             var other = CountModelViews.create(rows, low, high, b)) {
            var v = models.original();
            var start = models.domains(v);
            try (var s = new CountLcg(v, start, b, null, false)) {
                long old = 0;
                int deliveries = 0;
                while (s.rootVersion() < rows.size()) {
                    boolean stop = s.step();
                    long end = s.rootVersion();
                    check(!stop || end == rows.size(), "Root propagation stopped early");
                    if (old == end) continue;
                    check(!s.publishRoots(other, other.original(), old), "Source passed as foreign view");
                    check(!s.publishRoots(other, v, old), "Source published outside its model");
                    if (old == 0) {
                        long held = b.availableBytes();
                        b.reserve(held);
                        try {
                            check(!s.publishRoots(models, v, old), "Storage accepted under pressure");
                            long work = b.searchTicks();
                            check(!s.publishRoots(models, v, old) && work == b.searchTicks(), "Polled a blocked root");
                            check(models.boundVersion() == 0, "Failed initial write advanced version");
                        } finally {
                            b.release(held);
                        }
                    }
                    long before = b.searchWork();
                    check(s.publishRoots(models, v, old), "Missed delta after recovery");
                    if (old > 0) check(b.searchWork() - before <= end - old + 1, "Rescanned the root box");
                    old = end;
                    deliveries++;
                }
                check(deliveries > 1, "Need independently visible deltas");
                check(other.boundVersion() == 0 && models.boundVersion() == deliveries, "Wrong publication scope");
                var narrowed = models.domains(v);
                check(narrowed.version() == deliveries, "New search did not receive latest facts");
                check(models.nextBoundSide(0) == 2 * (n - rows.size()) + 1, "Skipped the first changed side");
                for (int i = 0; i < n; i++) {
                    int cap = i < n - rows.size() ? 2 : 1;
                    check(narrowed.upper(i).intValueExact() == cap && narrowed.lower(i).signum() == 0,
                            "Domain does not match unary oracle");
                    check(start.upper(i).equals(TWO), "Mutated an old scope");
                }
                narrowed.lower()[0] = ONE;
                narrowed.upper()[0] = ZERO;
                var again = models.domains(v);
                check(again.lower(0).equals(ZERO) && again.upper(0).equals(TWO) && v.lower()[0].equals(ZERO),
                        "Writable root facts escaped through a snapshot");
                long before = b.searchTicks();
                check(models.domains(v).version() == deliveries && before == b.searchTicks(), "Copied unchanged snapshot");
                b.proofJournal(new CountProof.Journal(1L << 20));
                try {
                    check(models.domains(v).version() == 0 && !models.sharesBounds(v), "Uncertified proof axiom");
                    check(models.importProofBounds(v, new CountModelViews.BoundCursor(), s) == 0,
                            "Unsupported affine certificate imported");
                } finally {
                    b.proofJournal(null);
                }
            }
        }
        check(b.reservedBytes() == 0, "Retained root memory");
    }

    private static void guarded(int n) {
        var b = budget();
        var rows = List.of(new ExactLinearProgram.Constraint(Map.of(0, ONE, n - 1, ONE), ONE));
        var low = filled(n, ZERO);
        var high = filled(n, ONE);
        var restricted = low.clone();
        restricted[n - 1] = ONE;
        var first = new ExactLinearProgram.Constraint(Map.of(0, ONE.negate()), ONE.negate());
        var last = new ExactLinearProgram.Constraint(Map.of(n - 1, ONE.negate()), ONE.negate());
        var cut = List.of(new CountConflict(List.of(first)));
        try (var models = CountModelViews.create(rows, low, high, b);
             var bus = CountViewConflicts.create(b, models.original())) {
            var v = models.original();
            // Even a nonzero delivery version cannot turn a private branch
            // x_last >= 1 into a root implication x0 <= 0.
            var branch = new CountModelViews.Domains(restricted, high, 1);
            try (var source = new CountLcg(v, branch, b, null, false)) {
                while (source.rootVersion() == 0 && !source.step()) {}
                check(source.rootVersion() > 0, "Branch failed to derive a bound");
                check(!source.publishRoots(models, v, 0) && models.boundVersion() == 0,
                        "Conditional implication escaped as an unguarded root fact");
            }
            // x0 >= 1 is impossible only conditional on x_last >= 1.
            bus.publish(v, restricted, high, cut, 0, bus);
            var facts = new ArrayList<CountConflict>();
            check(bus.transfer(v, 0, models, facts::add) == 1, "Conditional clause lost");
            check(Set.copyOf(facts.get(0).assumptions()).equals(Set.of(first, last)), "Guard lost");
            models.publishConflicts(v, new CountModelViews.Domains(restricted, high, 0), cut, 0, bus);
            check(models.conflictVersion() == 1, "Wide conflict rejected");
            low[0] = ONE;
            high[n - 1] = ZERO;
            try (var receiver = new CountLcg(rows, low, high, b)) {
                check(models.importConflicts(v, new CountFactCursor(), models, receiver) == 0,
                        "False guard removed the valid point x0=1, x_last=0");
            }
        }
        check(b.reservedBytes() == 0, "Retained guarded fact memory");
    }


    private static void snapshots(int n) {
        var b = budget();
        var low = filled(n, ZERO);
        var high = filled(n, TWO);
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        rows.add(new ExactLinearProgram.Constraint(Map.of(0, ONE.negate()), TWO.negate()));
        for (int i = 1; i <= 96; i++)
            rows.add(new ExactLinearProgram.Constraint(Map.of(n - i, TWO), valueOf(3)));
        try (var m = CountModelViews.create(rows, low, high, b)) {
            var v = m.original();
            low[0] = ONE;
            check(m.publishBounds(v, low, high), "Initial lower bound");
            var first = m.domains(v);
            low[0] = TWO;
            check(m.publishBounds(v, low, high), "Tighter lower bound");
            var second = m.domains(v);
            check(first.lower()[0].equals(ONE) && second.lower()[0].equals(TWO), "Old domain changed");
            check(v.lower()[0].equals(ZERO), "Declared axiom changed");
            Arrays.fill(high, n - 96, n, ONE);
            long held = b.availableBytes();
            b.reserve(held);
            try {
                check(!m.publishBounds(v, low, high), "No capacity for all 96 sides");
                long prior = b.searchTicks();
                check(!m.publishBounds(v, low, high) && b.searchTicks() == prior, "Starved publication rescanned");
                check(second.upper()[n - 96].equals(TWO), "Partial write changed an old guard");
            } finally {
                b.release(held);
            }
            check(m.publishBounds(v, low, high), "Lost retry after a partially paid prefix");
            var last = m.domains(v);
            check(Arrays.equals(last.lower(), low) && Arrays.equals(last.upper(), high), "Wrong final box");
            check(first.upper()[n - 96].equals(TWO) && v.upper()[n - 96].equals(TWO), "Aliased domain arrays");
            check(m.fixedColumns() == 1, "Repeated prefix changed fixed-column count");
            long seen = m.boundVersion();
            check(m.publishBounds(v, low, high) && m.boundVersion() == seen, "Duplicate root event");
        }
        check(b.reservedBytes() == 0, "Released partial storage more than once");
    }

    // Four two-way groups. Both dimensions require the alternating split.
    private static void retryPartition(long available) {
        int n = 1025;
        var b = budget();
        var low = filled(n, ZERO);
        var high = filled(n, ZERO);
        Arrays.fill(high, 0, 8, ONE);
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        for (int i = 0; i < 8; i += 2)
            rows.add(new ExactLinearProgram.Constraint(Map.of(i, ONE, i + 1, ONE), ONE));
        for (int[] weights : new int[][]{{1, 2, 4, 8}, {3, 5, 7, 11}}) {
            for (int bin = 0; bin < 2; bin++) {
                var terms = new TreeMap<Integer, BigInteger>();
                int rhs = 0;
                for (int g = 0; g < 4; g++) {
                    terms.put(2 * g + bin, valueOf(-weights[g]));
                    if (g % 2 == bin) rhs -= weights[g];
                }
                rows.add(new ExactLinearProgram.Constraint(terms, valueOf(rhs)));
            }
        }
        try (var models = CountModelViews.create(rows, low, high, b);
             var search = new CountViewSearch(models, b)) {
            long held = b.availableBytes() - available;
            b.reserve(held);
            try {
                var offer = CountAllocationLayout.offer(rows, low, high, b);
                check(offer.search() == null && offer.pendingBytes() > b.availableBytes(),
                        "A temporary workspace shortage was recorded as a structural failure");
                long bytes = b.reservedBytes();
                search.resume();
                check(b.reservedBytes() == bytes, "Started while workspace unavailable");
                long work = b.searchTicks();
                search.resume();
                check(b.searchTicks() == work, "Retried with unchanged free space");
            } finally {
                b.release(held);
            }
            long before = b.reservedBytes();
            search.resume();
            check(b.reservedBytes() > before, "A transient workspace refusal closed the vector arm");
        }
        check(b.reservedBytes() == 0, "Leaked resumed partition");
    }

    private static void partitionAdmission() {
        int n = 8192;
        var b = budget();
        var low = filled(n, ZERO);
        var high = filled(n, ZERO);
        Arrays.fill(high, 0, 8, ONE);
        var rows = List.of(new ExactLinearProgram.Constraint(Map.of(0, ONE, 1, ONE), ONE),
                new ExactLinearProgram.Constraint(Map.of(2, ONE, 3, ONE), ONE),
                new ExactLinearProgram.Constraint(Map.of(4, ONE, 5, ONE), ONE),
                new ExactLinearProgram.Constraint(Map.of(6, ONE, 7, ONE), ONE),
                new ExactLinearProgram.Constraint(Map.of(0, ONE.negate(), 2, ONE.negate(), 4, ONE.negate(), 6, ONE.negate()), ONE.negate()),
                new ExactLinearProgram.Constraint(Map.of(1, ONE.negate(), 3, ONE.negate(), 5, ONE.negate(), 7, ONE.negate()), ONE.negate()));
        long held = b.availableBytes() - (1L << 20);
        b.reserve(held);
        try {
            long start = b.searchTicks();
            check(CountAllocationLayout.offer(rows, low, high, b).pendingBytes() > b.availableBytes() &&
                    b.searchTicks() == start, "Inspected a matrix neither engine can afford");
        } finally {
            b.release(held);
        }
        try (var search = CountAllocationLayout.offer(rows, low, high, b).search()) {
            check(search != null, "Permanent memory rejection");
        }
    }

    public static void main(String[] args) {
        retryPartition(384L << 10); // scalar workspace fits, vector does not
        retryPartition(128L << 10); // neither
        partitionAdmission();
        for (int n : new int[]{1025, 8192}) {
            roots(n);
            snapshots(n);
            guarded(n);
        }
    }
}
