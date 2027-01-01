// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import static java.math.BigInteger.*;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

import org.cgse.core.ExactLinearProgram.Constraint;

/** Hashes only select buckets. A paused comparison can meet a new owner on resume. */
public final class CountInterfaceSliceTest {
    public static void main(String[] args) {
        collision();
        if (firstCell(256) != firstCell(1 << 20)) throw new AssertionError("Prepaid unused table cells");
        long table = capacity(31, 8192, 10_000, true, true);
        capacity(31, 8192, table, false, true);
        capacity(31, 32768, table, false, true);
        capacity((1 << 20) - 1, 8192, table, false, false);
        capacity((1 << 20) - 1, 32768, table, false, true);
        for (boolean impossible : List.of(false, true)) {
            long ticks = table(impossible, 16384, 1_000_000);
            long allowed = (ticks + PlanningBudget.WORK_SCALE - 1) / PlanningBudget.WORK_SCALE;
            for (int grant : new int[]{1, 3, 64}) {
                if (table(impossible, grant, allowed) != ticks)
                    throw new AssertionError("Charged a table transition on resume");
            }
        }
        for (boolean reverse : List.of(false, true)) {
            for (boolean inconsistent : List.of(false, true)) {
                long sliced = projected(reverse, inconsistent, 1);
                long whole = projected(reverse, inconsistent, 16384);
                if (sliced != whole) throw new AssertionError("Different work for one projection " + sliced + "/" + whole);
            }
        }
        System.out.println("Interface key interleaving, fixed coordinates and exact assembly passed");
    }


    private static long firstCell(int size) {
        BigInteger[] low = {ZERO, ZERO}, high = {ONE, valueOf(size - 1L)};
        var rows = List.of(new Constraint(Map.of(0, ONE, 1, ONE), high[1]));
        var b = new PlanningBudget(0, 2000, 8L << 20, () -> false, System::nanoTime);
        try (var search = new CountSeparator(rows, low, high, b)) {
            CountFrontierChecks.finish(b, 1, () -> search.step() || search.progress() > 0);
            if (search.progress() != 1 || search.counts() != null || search.infeasible())
                throw new AssertionError("An unfinished table must not claim a result");
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Leaked a partial page");
        return b.searchTicks();
    }

    private static long capacity(int max, long memory, long work, boolean tableOnly, boolean expectWitness) {
        BigInteger[] low = {ZERO, ZERO, ZERO}, high = {valueOf(max), ONE, ONE};
        var rows = List.of(new Constraint(Map.of(0, ONE, 1, TWO), ONE),
                new Constraint(Map.of(0, ONE, 2, TWO), ONE));
        var b = new PlanningBudget(0, work, memory, () -> false, System::nanoTime);
        if (tableOnly) b.disableAlgorithms(Set.of("count_interface"));
        try (var search = new CountSeparator(rows, low, high, b)) {
            CountFrontierChecks.finish(b, 1, search::step);
            if (search.infeasible()) throw new AssertionError("Memory refusal closed a feasible box");
            var point = search.counts();
            if (point != null ? !Arrays.equals(point, low) : expectWitness)
                throw new AssertionError("Lost the all-zero assignment");
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Leaked a declined strategy");
        return b.searchWork();
    }

    private static long table(boolean impossible, int grant, long limit) {
        int leaves = 128;
        var low = new BigInteger[leaves + 1];
        var floor = ONE.shiftLeft(96);
        Arrays.fill(low, floor);
        var high = low.clone();
        Arrays.fill(high, floor.add(ONE));
        var rows = new ArrayList<Constraint>();
        // Equality on each edge forces the final root value to be
        // consistent with every child. The table is a proof in both orders.
        for (int i = 1; i <= leaves; i++) {
            var terms = new LinkedHashMap<Integer, BigInteger>();
            terms.put(i, ONE);
            terms.put(0, ONE.negate());
            rows.add(new Constraint(terms, ZERO));
            rows.add(new Constraint(Map.of(0, ONE, i, ONE.negate()), ZERO));
        }
        rows.add(new Constraint(Map.of(1, ONE.negate()), high[1].negate()));
        if (impossible) rows.add(new Constraint(Map.of(leaves, ONE), floor));
        var b = new PlanningBudget(0, limit, 8L << 20, () -> false, System::nanoTime);
        try (var s = new CountSeparator(rows, low, high, b)) {
            CountFrontierChecks.finish(b, grant, s::step);
            if (s.infeasible() != impossible || (impossible ? s.counts() != null : !Arrays.equals(s.counts(), high)))
                throw new AssertionError("Lost exact elimination result");
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Leaked table");
        return b.searchTicks();
    }

    private static void collision() {
        var stop = new AtomicBoolean();
        var b = new PlanningBudget(0, 1, 1, 0, 2L << 20, stop::get, System::nanoTime);
        b.compilationCharge(1);
        b.charge(1);
        int n = 2048;
        var ids = new LinkedHashSet<Integer>();
        var a = new BigInteger[n];
        Arrays.fill(a, ZERO);
        for (int i = 0; i < n; i++) ids.add(i);
        a[n - 1] = valueOf(31);
        var c = a.clone();
        c[n - 2] = ONE;
        c[n - 1] = ZERO;
        if (Arrays.hashCode(a) != Arrays.hashCode(c)) throw new AssertionError();
        var memo = new CountInterfaceMemo<String>(ids);
        var head = memo.new Match();
        CountFrontierChecks.finish(b, 1, () -> head.step(a, b));
        head.attach("A");
        var late = memo.new Match();
        long from = b.serviceTicks();
        // Pass key formation and stop in the middle of the colliding bucket.
        while (b.serviceTicks() - from <= (n + n / 2L) * PlanningBudget.Operation.SCAN.ticks) {
            long start = b.serviceTicks();
            if (CountFrontierChecks.visit(b, 1, () -> late.step(c, b))) throw new AssertionError("Premature hit");
            if (b.serviceTicks() - start > PlanningBudget.WORK_SCALE) throw new AssertionError("Unbounded cache visit");
        }
        var owner = memo.new Match();
        CountFrontierChecks.finish(b, 1, () -> owner.step(c, b));
        if (owner.result() != null) throw new AssertionError("Accepted a hash collision");
        owner.attach("C");
        CountFrontierChecks.finish(b, 1, () -> late.step(c, b));
        if (!"C".equals(late.result())) throw new AssertionError("Duplicate owner on resume");
        if (b.cacheAccessWork() == 0 || b.compilationWork() != 1 || b.searchWork() != 1)
            throw new AssertionError("The cache used the order budget");
        stop.set(true);
        try {
            memo.new Match().step(a, b);
            throw new AssertionError("Cancellation ignored");
        } catch (CancellationException expected) {}
    }

    private static long projected(boolean reverse, boolean inconsistent, long grant) {
        int n = 8192;
        var lower = new BigInteger[n];
        Arrays.fill(lower, TWO);
        var upper = lower.clone();
        int key = n - 1;
        upper[key] = valueOf(3);
        var rows = new ArrayList<Constraint>();
        // 2*x - key + F = 5, F fixed at 2. The last RHS may force
        // the other parity. Every inactive coefficient must vanish.
        for (int i = 0; i < 128; i++) {
            int id = i * 32;
            upper[id] = null;
            long rhs = inconsistent && i == 127 ? 6 : 5;
            for (int sign : new int[]{1, -1}) {
                var terms = new LinkedHashMap<Integer, BigInteger>();
                terms.put(id, valueOf(2L * sign));
                terms.put(key, valueOf(-sign));
                terms.put(id + 1, valueOf(sign));
                terms.put(id == 0 ? 32 : 0, ZERO);
                rows.add(new Constraint(terms, valueOf(sign * rhs)));
            }
        }
        if (reverse) Collections.reverse(rows);
        var b = new PlanningBudget(0, 1_000_000, 8L << 20, () -> false, System::nanoTime);
        try (var s = new CountInterfaceSearch(rows, lower, upper, b)) {
            CountFrontierChecks.finish(b, grant, s::step);
            if (s.infeasible() != inconsistent || (s.counts() == null) != inconsistent)
                throw new AssertionError("Incorrect projection under pressure");
            if (!inconsistent) {
                var x = s.counts();
                for (int i = 0; i < x.length; i++) {
                    if (!x[i].equals(i == key || upper[i] == null ? valueOf(3) : TWO))
                        throw new AssertionError("Unlifted coordinate " + i);
                }
            }
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Leaked search storage");
        return b.searchWork();
    }
}
