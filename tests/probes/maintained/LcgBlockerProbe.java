// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
// Maintained from LcgBlockerProbe-848ea80d264f. The untouched source is in probes/java.

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import org.cgse.core.ExactLinearProgram.Constraint;

import static java.math.BigInteger.*;

/** Compare scoped clause propagation and the LCG root domain with an interval truth table. */
public final class LcgBlockerProbe {
    private static int units, conflicts, skipped;

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static PlanningBudget budget() {
        return new PlanningBudget(0, Long.MAX_VALUE, 64L << 20, () -> false, () -> 0L);
    }

    private record Literal(int variable, boolean minimum, BigInteger value) {
        int truth(BigInteger[] low, BigInteger[] high) {
            var lo = low[variable];
            var hi = high[variable];
            if (minimum) {
                if (lo.compareTo(value) >= 0) return 1;
                if (hi != null && hi.compareTo(value) < 0) return 0;
            } else {
                if (hi != null && hi.compareTo(value) <= 0) return 1;
                if (lo.compareTo(value) > 0) return 0;
            }
            return -1;
        }

        Constraint row() {
            return CountConflict.bound(variable, value, minimum);
        }
    }

    private static void compare(List<Literal> terms, CountConflict clause, BigInteger[] lo, BigInteger[] hi) {
        int unknown = 0;
        Literal last = null;
        boolean falseTerm = false;
        for (var term : terms) {
            int truth = term.truth(lo, hi);
            if (truth == 0) falseTerm = true;
            if (truth < 0) {
                last = term;
                unknown++;
            }
        }
        boolean blocked = !falseTerm && unknown == 0;
        var expectedLo = lo.clone();
        var expectedHi = hi.clone();
        var b = budget();
        var result = clause.propagate(lo, hi, b);
        if (blocked) {
            conflicts++;
            check(result != null && result.row() == null, "missed conflict");
        } else if (!falseTerm && unknown == 1) {
            units++;
            var bound = last.value.add(last.minimum ? ONE.negate() : ONE);
            if (last.minimum) expectedHi[last.variable] = bound;
            else expectedLo[last.variable] = bound;
            check(result != null && CountConflict.bound(last.variable, bound, !last.minimum).equals(result.row()),
                    "wrong implication");
            check(result.premises().size() == terms.size() - 1, "missing unit premise");
        } else {
            skipped++;
            check(result == null, "false propagation");
        }
        // Learn a forbidden conjunction as a local premise. Only its root implications
        // are under test, with each state's bounds independent of the previous state.
        try (var solver = new CountLcg(List.of(), lo, hi, b)) {
            boolean imported = solver.learn(clause);
            check(falseTerm || imported, "live clause declined");
            while (!solver.step()) {}
            check(solver.infeasible() == blocked, "incorrect root conflict");
            var box = solver.rootBox();
            check(Arrays.equals(expectedLo, box.lower()) && Arrays.equals(expectedHi, box.upper()),
                    "root implication mismatch");
        }
        check(b.reservedBytes() == 0, "clause workspace leak");
    }

    private static void randomBoxes() {
        var random = new Random(219042);
        for (int sample = 0; sample < 1200; sample++) {
            int n = 2 + random.nextInt(20), length = 1 + random.nextInt(n);
            var vars = new ArrayList<Integer>();
            for (int i = 0; i < n; i++) vars.add(i);
            Collections.shuffle(vars, random);
            var terms = new ArrayList<Literal>();
            for (int i = 0; i < length; i++)
                terms.add(new Literal(vars.get(i), random.nextBoolean(), valueOf(random.nextInt(9) - 4)));
            var clause = new CountConflict(terms.stream().map(Literal::row).toList());
            for (int step = 0; step < 40; step++) {
                var lo = new BigInteger[n];
                var hi = new BigInteger[n];
                for (int i = 0; i < n; i++) {
                    lo[i] = valueOf(random.nextInt(11) - 5);
                    hi[i] = step % 7 == 0 ? null : lo[i].add(valueOf(random.nextInt(6)));
                }
                compare(terms, clause, lo, hi);
            }
        }
        check(conflicts > 0 && units > 0 && skipped > 0 && conflicts + units + skipped == 48_000,
                "incomplete truth table");
    }

    private static long wideClause() {
        int n = 128;
        var lo = new BigInteger[n];
        var hi = new BigInteger[n];
        Arrays.fill(lo, ONE);
        Arrays.fill(hi, TWO);
        lo[n - 1] = lo[n - 2] = ZERO;
        var terms = new ArrayList<Constraint>();
        for (int i = 0; i < n; i++) terms.add(CountConflict.bound(i, ONE, true));
        var clause = new CountConflict(terms);
        var b = budget();
        long start = b.threadWork();
        for (int i = 0; i < 20_000; i++)
            check(clause.propagate(lo, hi, b) == null, "two unresolved literals forced a bound");
        long scans = b.threadWork() - start;

        // Force either remaining literal and then both. Every delivery order must
        // wake the other watcher, even when clauses arrive before the long one.
        for (int forced = 0; forced < 4; forced++) for (boolean reverse : List.of(false, true)) {
            try (var solver = new CountLcg(List.of(), lo, hi, b)) {
                if (!reverse) check(solver.learn(clause), "long clause declined");
                for (int bit = 0; bit < 2; bit++) {
                    if ((forced & (1 << bit)) == 0) continue;
                    var disallowed = CountConflict.bound(n - 2 + bit, ZERO, false);
                    check(solver.learn(new CountConflict(List.of(disallowed))), "unary clause declined");
                }
                if (reverse) check(solver.learn(clause), "reordered clause declined");
                while (!solver.step()) {}
                check(solver.infeasible() == (forced == 3), "incorrect wide-clause conflict");
                if (forced != 3) {
                    var box = solver.rootBox();
                    for (int bit = 0; bit < 2; bit++) {
                        int id = n - 2 + bit;
                        boolean fixed = (forced & (1 << bit)) != 0;
                        check(box.lower(id).equals(fixed ? ONE : ZERO), "wrong lower bound");
                        check(box.upper(id).equals(fixed || forced == 0 ? TWO : ZERO), "stale blocker");
                    }
                }
            }
            check(b.reservedBytes() == 0, "wide-clause leak");
        }
        return scans;
    }

    public static void main(String[] args) {
        randomBoxes();
        System.out.printf("LCG states=48000 units=%d conflicts=%d skipped=%d clauseScans=20000 scanWork=%d%n",
                units, conflicts, skipped, wideClause());
    }
}
