// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.math.BigInteger.*;
import static org.cgse.core.ExactLinearProgram.Constraint;

/** Exercise the local count correction after a stronger startup condition. */
public final class CountRepairFeedbackTest {
    private static int checks;

    public static void main(String[] args) {
        for (int size : new int[]{2, 3, 7, 23, 47}) {
            for (int cost : new int[]{89, 90, 91, 100}) {
                for (boolean funded : new boolean[]{false, true}) {
                    for (boolean rotate : new boolean[]{false, true}) cycle(size, cost, funded, rotate);
                }
            }
        }
        settledStock();
        cutoffs();
        System.out.println("CountRepairFeedbackTest PASS checks=" + checks);
    }

    private static void cycle(int size, int cost, boolean funded, boolean rotate) {
        // A direct route with two inputs is always feasible. The tempting
        // single-input route charges the first material again after a loop.
        // Only a genuinely productive cycle or a funded conversion can
        // finish without the direct route.
        int amount = 711;
        var rows = new ArrayList<Constraint>();
        for (int i = 0; i < size; i++) {
            int stock = i == 1 && funded ? cost * 8 : 0;
            var terms = new LinkedHashMap<Integer, BigInteger>();
            terms.put(i, valueOf(-90));
            terms.put((i + size - 1) % size, valueOf(cost));
            if (i == 0) terms.put(size, ONE.negate());
            rows.add(new Constraint(terms, valueOf(i == 0 ? -amount : stock)));
        }
        rows.add(new Constraint(Map.of(size, ONE, size + 1, ONE.negate()), ZERO));
        rows.add(new Constraint(Map.of(size, ONE, size + 2, ONE.negate()), ZERO));
        if (rotate) Collections.reverse(rows);
        var direct = new BigInteger[size + 3];
        Arrays.fill(direct, ZERO);
        Arrays.fill(direct, size, size + 3, valueOf(amount));
        check(valid(rows, direct), "Broken constructive witness");
        var seed = new BigInteger[direct.length];
        Arrays.fill(seed, ZERO);
        var found = repair(rows, seed, 24_000, 16L << 20);
        check(found != null && valid(rows, found), "Lost route of length " + size + " with cost " + cost);
        if (funded) check(found[size].signum() == 0 && found[0].equals(valueOf(8)), "Ignored conversion stock");
        else if (cost >= 90) check(found[size].signum() > 0, "Self-financing loss");
    }

    private static void settledStock() {
        var seed = new BigInteger[]{ONE.shiftLeft(97), ZERO};
        var rows = List.of(new Constraint(Map.of(0, ONE.negate()), seed[0].negate()),
                new Constraint(Map.of(0, ONE, 1, TWO.negate()), seed[0].subtract(valueOf(13))));
        var found = repair(rows, seed, 8192, 1L << 20);
        check(Arrays.equals(found, new BigInteger[]{seed[0], valueOf(7)}), "Rounded new obligation incorrectly");
        var noRoom = new ArrayList<>(rows);
        noRoom.add(new Constraint(Map.of(1, ONE), valueOf(6)));
        check(repair(noRoom, seed, 8192, 1L << 20) == null, "Capacity violation");
    }

    private static BigInteger[] repair(List<Constraint> rows, BigInteger[] seed, long allowance, long memory) {
        var budget = new PlanningBudget(0, 100_000, memory, () -> false, System::nanoTime);
        var prior = seed.clone();
        BigInteger[] answer;
        try (var work = new CountDemandProjection(seed.length, rows, budget, allowance).repairFrom(seed)) {
            while (!work.step()) {}
            answer = work.result();
            check(work.work() <= allowance, "Uncharged work");
        }
        check(budget.reservedBytes() == 0 && budget.peakBytes() <= memory, "Workspace leak");
        check(Arrays.equals(seed, prior), "Changed the earlier count vector");
        if (answer != null) check(valid(rows, answer), "Unverified point");
        return answer;
    }

    private static void cutoffs() {
        var rows = new ArrayList<Constraint>();
        for (int i = 0; i < 100; i++) rows.add(new Constraint(Map.of(0, ONE.negate(), 1, TWO.negate()), ONE.negate()));
        for (long cap : new long[]{1, 17, 87, 128, 600, 1900, 8192})
            for (long memory : new long[]{1, 16384, 1L << 20})
                repair(rows, new BigInteger[]{ZERO, ZERO}, cap, memory);
        var stop = new AtomicBoolean();
        var budget = new PlanningBudget(0, 100_000, 1L << 20, stop::get, System::nanoTime);
        try (var work = new CountDemandProjection(2, rows, budget, 8192).repairFrom(new BigInteger[]{ZERO, ZERO})) {
            stop.set(true);
            while (!work.step()) {}
            throw new AssertionError("Cancellation lost");
        } catch (CancellationException expected) {
            check(budget.reservedBytes() == 0, "Cancellation retained memory");
        }
    }

    private static boolean valid(List<Constraint> rows, BigInteger[] point) {
        for (var value : point) if (value == null || value.signum() < 0) return false;
        for (var row : rows) {
            BigInteger sum = ZERO;
            for (var term : row.terms().entrySet()) sum = sum.add(point[term.getKey()].multiply(term.getValue()));
            if (sum.compareTo(row.upper()) > 0) return false;
        }
        return true;
    }

    private static void check(boolean value, String reason) {
        if (!value) throw new AssertionError(reason);
        checks++;
    }
}
