// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.LongSupplier;

/** A checked optimum does not depend on retaining the next warm start. */
public final class BasisReceiptTest {
    private static final class Fault extends RuntimeException {}
    private static final class Fatal extends Error {}
    private static final class Clock implements LongSupplier {
        final String mode;
        ExactLinearProgram active;
        boolean reached;
        boolean timedOut;
        Clock(String mode) { this.mode = mode; }
        public long getAsLong() {
            // Optional retention can fail after the exact primal and dual
            // have become the solver's answer. Observe that boundary directly.
            if (!reached && active != null && active.result() == ExactLinearProgram.Result.OPTIMAL) {
                reached = true;
                switch (mode) {
                    case "cancel" -> throw new CompletionException(new CancellationException());
                    case "fatal" -> throw new CompletionException(new Fatal());
                    case "fault" -> throw new Fault();
                    case "time" -> timedOut = true;
                }
            }
            return timedOut ? 1_000_002 : 1;
        }
    }

    private static void run(String mode, boolean hint) {
        int n = hint ? 24 : 64;
        var clock = new Clock(mode);
        var budget = new PlanningBudget(1, 4_000_000, 64L << 20, () -> false, clock);
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        var weights = new BigInteger[n];
        Arrays.fill(weights, hint ? BigInteger.ONE.negate() : BigInteger.ONE);
        for (int i = 0; i < n; i++) {
            // The fractional case minimizes sum x subject to 2 xi - x(i-1) >= 1.
            // Its exact result may retain a numerical hint but never an exact basis.
            if (hint) rows.add(new ExactLinearProgram.Constraint(i == 0 ? Map.of(i, BigInteger.TWO.negate()) :
                    Map.of(i, BigInteger.TWO.negate(), i - 1, BigInteger.ONE), BigInteger.ONE.negate()));
            else rows.add(new ExactLinearProgram.Constraint(Map.of(i, BigInteger.ONE), BigInteger.ONE));
        }
        try (var lp = hint ? ExactLinearProgram.probe(rows, weights, budget, null) :
                new ExactLinearProgram(n, rows, weights, budget, null, true)) {
            if (lp == null) throw new AssertionError("missing relaxation");
            clock.active = lp;
            try {
                while (!lp.step()) {}
            } catch (RuntimeException | Fatal e) {
                if (mode.equals("cancel") && PlanRetention.cause(e) instanceof CancellationException ||
                        mode.equals("fatal") && PlanRetention.cause(e) instanceof Fatal) return;
                throw new AssertionError("lost optimum, result=" + lp.result() + " mode=" + mode + " hint=" + hint, e);
            }
            if (!clock.reached || mode.equals("cancel") || mode.equals("fatal")) throw new AssertionError("missed basis");
            var point = lp.point();
            if (lp.result() != ExactLinearProgram.Result.OPTIMAL || point.length != n)
                throw new AssertionError("wrong status or dimension");
            for (int i = 0; i < n; i++) {
                var denominator = BigInteger.ONE.shiftLeft(i + 1);
                var expected = hint ? new ExactRational(denominator.subtract(BigInteger.ONE), denominator) : ExactRational.ONE;
                if (point[i].compareTo(expected) != 0) throw new AssertionError("wrong answer");
            }
            try (var basis = lp.takeBasis(); var history = lp.takeHint()) {
                boolean saved = mode.equals("plain") || mode.equals("poll");
                if ((basis != null) != (saved && !hint) || (history != null) != (saved && hint))
                    throw new AssertionError("wrong retained state");
            }
            if (mode.equals("time")) {
                if (!lp.step()) throw new AssertionError("lost completed answer");
                try {
                    budget.checkpoint();
                    throw new AssertionError("ignored deadline on further work");
                } catch (PlanningBudget.Exhausted expected) {
                    if (expected.limit() != PlanningBudget.Limit.TIMEOUT) throw expected;
                }
            }
            if (mode.equals("poll")) {
                budget.charge(budget.remainingWork());
                if (!lp.step()) throw new AssertionError("terminal result disappeared");
                budget.cancel();
                try {
                    lp.step();
                    throw new AssertionError("cancel missed");
                } catch (CancellationException expected) {}
            }
        } finally {
            if (budget.reservedBytes() != 0) throw new AssertionError("leak " + budget.reservedBytes());
        }
    }
    public static void main(String[] args) {
        for (var mode : args.length == 0 ? "plain time fault cancel fatal poll".split(" ") : args) {
            run(mode, false);
            run(mode, true);
        }
    }
}
