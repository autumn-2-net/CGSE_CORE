// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

import org.cgse.core.ExactLinearProgram.Constraint;

import static java.math.BigInteger.*;

/** The first local ticket cannot pay for a complete component or capacity chain. */
public final class CountPreparationContinuityTest {
    private static final int N = 128;

    public static void main(String[] args) {
        var shared = new ArrayList<Constraint>();
        var groups = new ArrayList<Constraint>();
        var component = new ArrayList<Constraint>();
        var chain = new ArrayList<Constraint>();
        chain.add(new Constraint(Map.of(0, ONE, 1, ONE), TWO));
        var source = new TreeMap<Integer, BigInteger>();
        source.put(2 * N, ONE);
        for (int i = 0; i < N; i++) {
            int x = 2 * i, y = x + 1;
            shared.add(new Constraint(Map.of(2 * N, ONE, x, ONE.negate(), y, ONE.negate()), ZERO));
            groups.add(new Constraint(Map.of(x, ONE, y, ONE), TWO));
            source.put(x, ONE.negate());
            source.put(y, ONE.negate());
            component.add(new Constraint(Map.of(i, ONE, i + 1, ONE), TEN));
            chain.add(new Constraint(Map.of(i, ONE.negate(), i + 1, ONE), ZERO));
        }
        groups.add(new Constraint(source, ZERO));
        // The optimum for the joined demand consumes every group at capacity.
        compare(2 * N + 1, groups, valueOf(2L * N));
        // Adjacent capacities bound each component variable. A shared
        // demand alone still has an open upper endpoint.
        compare(N + 1, component, TEN);
        compare(2 * N + 1, shared, null);
        // x1 <= x0 and x0+x1 <= 2 force every later count down to one.
        compare(N + 1, chain, ONE);
        // Every subscriber must see the later joint capacity. Projecting
        // this many signed pairs still has to yield inside one coordinate.
        compare(N + 1, feedback(N, false), valueOf(6));
        // The projected row has one coefficient 2. Its last variable
        // can reach 3 when the common input also equals 3.
        compare(N / 4 + 1, feedback(N / 4, true), valueOf(3));
        earlyFacts(chain);
    }

    private static List<Constraint> feedback(int n, boolean wide) {
        var rows = new ArrayList<Constraint>();
        rows.add(CountConflict.bound(0, TEN, false));
        var capacity = new TreeMap<Integer, BigInteger>();
        capacity.put(0, ONE);
        for (int i = 1; i <= n; i++) {
            rows.add(new Constraint(Map.of(0, ONE.negate(), i, ONE), ZERO));
            // Exclude x1 from the wide row. Its delayed tightening
            // triggers the feedback pass over the remaining subscribers.
            if (wide ? i > 1 : i == 1) capacity.put(i, ONE);
        }
        rows.add(new Constraint(capacity, valueOf(6)));
        return rows;
    }

    private static void compare(int n, List<Constraint> rows, BigInteger expected) {
        BigInteger[] high = null;
        long whole = -1;
        for (boolean sliced : List.of(false, true)) {
            var b = new PlanningBudget(0, 100_000, 16L << 20, () -> false, System::nanoTime);
            long start = b.threadTicks();
            try (var pass = sliced ? LpTurns.visit(b, () -> new CountBounds(n, rows, b, rows.size()))
                    : new CountBounds(n, rows, b, rows.size())) {
                if (sliced && (b.searchWork() > 8 || pass.snapshot() != null))
                    throw new AssertionError("unsliced or partially shared setup");
                boolean done;
                do {
                    long before = b.searchWork();
                    done = sliced ? LpTurns.visit(b, pass::step) : pass.step();
                    if (sliced && b.searchWork() - before > 8) throw new AssertionError("setup burst");
                } while (!done);
                var upper = pass.upperBounds();
                if (pass.declined() || pass.blocked() || !Objects.equals(upper[n - 1], expected))
                    throw new AssertionError("lost joint bound " + upper[n - 1]);
                if (sliced && (whole != b.threadTicks() - start || !Arrays.equals(high, upper)))
                    throw new AssertionError("restarted or changed a partial aggregate " +
                            whole + " vs " + (b.threadTicks() - start));
                high = upper;
                whole = b.threadTicks() - start;
            }
            if (b.reservedBytes() != 0) throw new AssertionError("setup leak");
        }
        for (int fraction : new int[]{1, 2, 3}) {
            var cancel = new AtomicBoolean();
            var b = new PlanningBudget(0, 100_000, 16L << 20, cancel::get, System::nanoTime);
            try (var pass = LpTurns.visit(b, () -> new CountBounds(n, rows, b, rows.size()))) {
                while (b.threadTicks() < whole * fraction / 4)
                    if (LpTurns.visit(b, pass::step)) throw new AssertionError("ended before cancellation");
                cancel.set(true);
                try {
                    LpTurns.visit(b, pass::step);
                    throw new AssertionError("ignored cancellation");
                } catch (CancellationException expectedStop) {
                    if (pass.blocked() || pass.conflictingAssumptions() != null)
                        throw new AssertionError("interrupted preparation exported a proof");
                }
            }
            if (b.reservedBytes() != 0) throw new AssertionError("cancelled aggregate leaked");
        }
    }

    private static void earlyFacts(List<Constraint> rows) {
        var b = new PlanningBudget(0, 100_000, 16L << 20, () -> false, System::nanoTime);
        try (var pass = LpTurns.visit(b, () -> new CountBounds(N + 1, rows, b, rows.size()))) {
            pass.learnGlobal(List.of(CountConflict.bound(0, ZERO, false)));
            while (!LpTurns.visit(b, pass::step)) {}
            if (pass.blocked() || !ZERO.equals(pass.upperBounds()[N]))
                throw new AssertionError("global row lost while building subscriptions");
        }
        if (b.reservedBytes() != 0) throw new AssertionError("deferred fact leak");
        var tight = new PlanningBudget(0, 100_000, 64, () -> false, System::nanoTime);
        try (var pass = LpTurns.visit(tight, () -> new CountBounds(N + 1, rows, tight, rows.size()))) {
            if (!pass.declined() || pass.blocked() || !pass.step() || tight.reservedBytes() != 0)
                throw new AssertionError("the caller needs synchronous admission");
        }
    }
}
