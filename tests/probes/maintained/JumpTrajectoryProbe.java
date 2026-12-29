// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
// Maintained from JumpTrajectoryProbe-b00577cafb95. The untouched source is in probes/java.
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

public final class JumpTrajectoryProbe {
    static long assertions, compared;
    static void check(boolean ok, String message) {
        assertions++;
        if (!ok)
            throw new AssertionError(message);
    }
    static PlanningBudget budget() {
        return new PlanningBudget(0, 50_000_000, 64L << 20, () -> false, System::nanoTime);
    }
    static void same(Object a, Object b) throws Exception {
        for (String key : List.of("values", "residual", "scores", "weights", "jumps", "dirty", "violated", "moves",
                     "bumps", "pairs", "first", "nextTerm", "partner", "last", "initialized", "work"))
            check(Objects.deepEquals(JumpGainProbe.field(a, key), JumpGainProbe.field(b, key)),
                    "trajectory differs " + key + " sample=" + compared);
        compared++;
    }
    public static void main(String[] args) throws Exception {
        Random random = new Random(673684325);
        for (int t = 0; t < 60; t++) {
            int n = 3 + random.nextInt(12);
            var lo = new BigInteger[n];
            var hi = new BigInteger[n];
            for (int i = 0; i < n; i++) {
                lo[i] = BigInteger.valueOf(random.nextInt(7) - 3);
                hi[i] = lo[i].add(BigInteger.ONE);
            }
            var rows = new ArrayList<ExactLinearProgram.Constraint>();
            for (int r = 0; r < 8; r++) {
                var terms = new LinkedHashMap<Integer, BigInteger>();
                for (int i = 0; i < n; i++) {
                    int c = random.nextInt(10) - 5;
                    if (c == 0)
                        c = 1;
                    terms.put(i, BigInteger.valueOf(c));
                }
                rows.add(new ExactLinearProgram.Constraint(terms, BigInteger.valueOf(random.nextInt(41) - 20)));
            }
            compare(rows, lo, hi);
            // Decline actual wide hinge caches under pressure in a second,
            // exactly equivalent version of the same model.
            var scaled = new ArrayList<ExactLinearProgram.Constraint>();
            for (var row : rows) {
                var terms = new LinkedHashMap<Integer, BigInteger>();
                row.terms().forEach((id, weight) -> terms.put(id, weight.shiftLeft(80)));
                scaled.add(new ExactLinearProgram.Constraint(terms, row.upper().shiftLeft(80)));
            }
            compare(scaled, lo, hi);
        }
        System.out.println("PASS samples=60 scalings=2 compared_states=" + compared + " assertions=" + assertions);
    }

    private static void compare(List<ExactLinearProgram.Constraint> rows,
            BigInteger[] lo, BigInteger[] hi) throws Exception {
        var first = budget();
        var second = budget();
        var third = budget();
        long external = 0;
        try (var a = new CountJump(rows, lo, hi, first, null);
                var b = new CountJump(rows, lo, hi, second, null);
                var c = new CountJump(rows, lo, hi, third, null)) {
            // Withhold optional cache space while the rows are indexed.
            // The final row also installs the frontier, so release before
            // processing it. Later optional algorithms retain equal memory.
            external = third.availableBytes();
            third.reserve(external);
            for (int k = 0; k < 1000; k++) {
                if (k == rows.size() - 1) {
                    third.release(external);
                    external = 0;
                }
                boolean doneA = a.step(), doneB = b.step(), doneC = c.step();
                check(doneA == doneB && doneA == doneC, "completion changed");
                // Compare independent launches with and without optional workspace, including charged work.
                same(a, b);
                same(a, c);
                check(Arrays.equals(a.counts(), b.counts()) && Arrays.equals(a.counts(), c.counts()),
                        "witness changed");
                if (a.counts() != null)
                    check(JumpGainProbe.holds(rows, a.counts()), "invalid witness");
                if (doneA) {
                    if (!a.paused())
                        break;
                    a.resume();
                    b.resume();
                    c.resume();
                }
            }
        } finally {
            third.release(external);
        }
        check(first.reservedBytes() == 0 && second.reservedBytes() == 0 && third.reservedBytes() == 0, "leak");
    }
}
