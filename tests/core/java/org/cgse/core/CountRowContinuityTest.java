// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

import org.cgse.core.ExactLinearProgram.Constraint;

import static java.math.BigInteger.*;

public final class CountRowContinuityTest {
    private static final int N = 256;

    private static PlanningBudget budget() {
        return new PlanningBudget(0, 100_000, 8L << 20, () -> false, System::nanoTime);
    }

    public static void main(String[] args) {
        wide();
        repeatedPremise();
        fanout();
        interrupted();
    }

    private static Constraint sum() {
        var terms = new TreeMap<Integer, BigInteger>();
        for (int i = 0; i < N; i++) terms.put(i, ONE);
        return new Constraint(terms, TEN);
    }

    private static void wide() {
        var rows = List.of(sum(), CountConflict.bound(0, ONE, true), CountConflict.bound(1, TWO, true));
        long whole = -1;
        for (boolean sliced : new boolean[]{false, true}) {
            var b = budget();
            try (var pass = new CountBounds(N, rows, b, 1)) {
                long start = b.searchWork();
                if (sliced) drain(b, pass);
                else while (!pass.step()) {}
                var high = pass.upperBounds();
                if (!valueOf(8).equals(high[0]) || !valueOf(9).equals(high[1])) throw new AssertionError("own term");
                for (int i = 2; i < high.length; i++) if (!valueOf(7).equals(high[i]))
                    throw new AssertionError("lost projected term");
                long used = b.searchWork() - start;
                System.out.println("wide sliced=" + sliced + " work=" + used);
                if (used >= (long) N * N) throw new AssertionError("repeated premise scans " + used);
                if (sliced && used != whole) throw new AssertionError("charged again on resume");
                whole = used;
                try (var seed = Objects.requireNonNull(pass.snapshot())) {
                    for (int i = 0; i < 3; i++) {
                        var guarded = new ArrayList<>(rows);
                        guarded.add(CountConflict.bound(i, high[i].add(ONE), true));
                        try (var child = new CountBounds(N, guarded, b, 1, seed)) {
                            drain(b, child);
                            // A variable's own lower bound was not used to
                            // derive its ceiling. The other premises were.
                            var support = new BitSet();
                            support.set(0, 3);
                            if (i < 2) support.clear(i);
                            if (!support.equals(child.conflictingAssumptions()))
                                throw new AssertionError("bad premises " + child.conflictingAssumptions());
                        }
                    }
                }
            }
            if (b.reservedBytes() != 0) throw new AssertionError("row leak");
        }
    }

    private static void repeatedPremise() {
        // t >= 2 supplies the lower bounds on both x and y. Excluding
        // x from x+y+z <= 10 must retain that premise through y.
        var rows = List.of(new Constraint(Map.of(0, ONE, 1, ONE, 2, ONE), TEN),
                new Constraint(Map.of(0, ONE.negate(), 3, ONE), ZERO),
                new Constraint(Map.of(1, ONE.negate(), 3, ONE), ZERO),
                CountConflict.bound(3, TWO, true));
        var b = budget();
        try (var parent = new CountBounds(4, rows, b, 3)) {
            drain(b, parent);
            var next = new ArrayList<>(rows);
            next.add(CountConflict.bound(0, valueOf(9), true));
            try (var seed = Objects.requireNonNull(parent.snapshot());
                 var child = new CountBounds(4, next, b, 3, seed)) {
                drain(b, child);
                if (!BitSet.valueOf(new long[]{3}).equals(child.conflictingAssumptions()))
                    throw new AssertionError("lost shared premise");
            }
        }
        if (b.reservedBytes() != 0) throw new AssertionError("seed leak");
    }

    private static void fanout() {
        var rows = new ArrayList<Constraint>();
        for (int i = 1; i <= N; i++) rows.add(new Constraint(Map.of(0, ONE.negate(), i, ONE), ZERO));
        var b = budget();
        try (var parent = new CountBounds(N + 1, rows, b, rows.size())) {
            for (int i = 0; i < N; i++) if (parent.step()) throw new AssertionError("unexpected completion");
            parent.learnGlobal(List.of(CountConflict.bound(0, TEN, false)));
            while (parent.upperBounds()[0] == null)
                if (LpTurns.visit(b, parent::step)) throw new AssertionError("lost subscribers");
            // The first changed endpoint is visible before its last subscriber
            // has been revisited. Both a sibling and the owner must wake them.
            try (var seed = Objects.requireNonNull(parent.snapshot());
                 var child = new CountBounds(N + 1, rows, b, rows.size(), seed)) {
                for (var pass : List.of(child, parent)) {
                    drain(b, pass);
                    for (var high : pass.upperBounds()) if (!TEN.equals(high))
                        throw new AssertionError("notification lost in a suspended parent");
                }
            }
        }
        if (b.reservedBytes() != 0) throw new AssertionError("fanout leak");
    }

    private static void drain(PlanningBudget b, CountBounds pass) {
        boolean done;
        do {
            long mark = b.searchWork();
            done = LpTurns.visit(b, pass::step);
            if (b.searchWork() - mark > 8) throw new AssertionError("entire row in one visit");
        } while (!done);
        if (pass.declined()) throw new AssertionError("expected funded sweep");
    }

    private static void interrupted() {
        var stop = new AtomicBoolean();
        var b = new PlanningBudget(0, 100_000, 8L << 20, stop::get, System::nanoTime);
        try (var pass = new CountBounds(N, List.of(sum()), b, 1)) {
            if (LpTurns.visit(b, pass::step)) throw new AssertionError("missing continuation");
            stop.set(true);
            try {
                LpTurns.visit(b, pass::step);
                throw new AssertionError("ignored stop");
            } catch (CancellationException expected) {
                if (pass.blocked() || pass.conflictingAssumptions() != null)
                    throw new AssertionError("interrupted sweep exported a proof");
            }
        }
        if (b.reservedBytes() != 0) throw new AssertionError("cancelled sweep leaked");
    }
}
