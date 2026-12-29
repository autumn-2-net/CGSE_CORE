// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;

import static java.math.BigInteger.*;

/** Compare compact support bounds and lifted incumbents with a full-coordinate row-mask DP. */
public final class SeedSupportProjectionTest {
    private static final long WORK = 2_000_000, MEMORY = 64L << 20;
    private static int solved, samples, interruptions;
    private static long scanned;

    private static void check(boolean condition, Object detail) {
        if (!condition) throw new AssertionError(detail);
    }

    private static BitSet cut(int... ids) {
        var bits = new BitSet();
        for (int id : ids) bits.set(id);
        return bits;
    }

    private static int exact(List<BitSet> rows, int n) {
        int[] costs = new int[1 << rows.size()];
        Arrays.fill(costs, n + 1);
        costs[0] = 0;
        for (int id = 0; id < n; id++) {
            int hits = 0;
            for (int i = 0; i < rows.size(); i++) if (rows.get(i).get(id)) hits |= 1 << i;
            for (int i = costs.length - 1; i >= 0; i--)
                costs[i | hits] = Math.min(costs[i | hits], costs[i] + 1);
        }
        return costs[costs.length - 1];
    }

    private static void replay(CountHittingSet arm, List<BitSet> rows, int n, int optimum) {
        check(arm.lowerBound().intValueExact() <= optimum, "invalid lower bound");
        if (arm.infeasible()) {
            check(optimum > n && arm.counts() == null && !arm.optimal(), "false impossibility");
            return;
        }
        if (arm.counts() == null) {
            check(!arm.optimal() && arm.cost() == null, "claimed an absent cover");
            return;
        }
        var answer = arm.counts();
        check(answer.length == n, "lost original coordinates");
        var selected = new BitSet();
        for (int i = 0; i < n; i++) {
            check(ZERO.equals(answer[i]) || ONE.equals(answer[i]), "nonbinary support");
            if (ONE.equals(answer[i])) selected.set(i);
        }
        for (var row : rows) check(row.intersects(selected), row + " uncovered by " + selected);
        check(arm.cost().intValueExact() == selected.cardinality() && selected.cardinality() >= optimum, "bad lifted cost");
        if (arm.optimal()) check(arm.cost().equals(arm.lowerBound()) && selected.cardinality() == optimum, "bad optimum");
    }

    private static void evaluate(List<BitSet> rows, int n, long grant, long bytes, boolean required) {
        int optimum = exact(rows, n);
        var before = rows.stream().map(x -> (BitSet) x.clone()).toList();
        var b = new PlanningBudget(0, grant, bytes, () -> false, System::nanoTime);
        try (var arm = CountHittingSet.unitCosts(rows, n, b)) {
            samples++;
            if (arm == null) {
                check(!required && n > 64, "unexpected rejection " + n + " / " + grant);
                return;
            }
            int visits = 0;
            replay(arm, before, n, optimum);
            while (!arm.step()) {
                replay(arm, before, n, optimum);
                check(++visits <= grant, "did not yield a decision");
            }
            replay(arm, before, n, optimum);
            if (required) check(arm.optimal() || arm.infeasible(), "incomplete " + n + " " + b.diagnostics());
            if (arm.optimal() || arm.infeasible()) solved++;
        } catch (PlanningBudget.Exhausted stop) {
            if (required || stop.limit() != PlanningBudget.Limit.SEARCH_LIMIT) throw stop;
        } finally {
            if (required) check(b.nodes() <= grant, "request overrun " + grant + " " + b.nodes());
            check(b.reservedBytes() == 0 && before.equals(rows), "retained workspace or mutated input");
            scanned += b.nodes();
        }
    }

    private static void decline(List<BitSet> rows, int n, long grant, long bytes) {
        var b = new PlanningBudget(0, grant, bytes, () -> false, System::nanoTime);
        try (var arm = CountHittingSet.unitCosts(rows, n, b)) {
            check(arm == null || !arm.optimal() && !arm.infeasible() && arm.lowerBound().signum() == 0 &&
                    arm.counts() == null, "decline promoted to evidence");
        } catch (PlanningBudget.Exhausted stop) {
            if (stop.limit() != PlanningBudget.Limit.SEARCH_LIMIT) throw stop;
        } finally {
            check(b.reservedBytes() == 0, "decline leak");
        }
    }

    private static void interruptions(List<BitSet> rows, int n) {
        int optimum = exact(rows, n);
        for (int stop = 1; stop <= 1000; stop++) {
            var visits = new AtomicInteger();
            int limit = stop;
            var b = new PlanningBudget(0, WORK, MEMORY, () -> visits.incrementAndGet() == limit, System::nanoTime);
            try (var arm = CountHittingSet.unitCosts(rows, n, b)) {
                check(arm != null, "unexpected admission refusal");
                while (!arm.step()) replay(arm, rows, n, optimum);
                replay(arm, rows, n, optimum);
                check(arm.optimal(), "did not close");
                check(interruptions > 10, "missing cancellation probes");
                return;
            } catch (CancellationException expected) {
                interruptions++;
            } finally {
                check(b.reservedBytes() == 0, "cancellation leak at " + stop);
            }
        }
        throw new AssertionError("no uninterrupted completion");
    }

    private static void manyRows(int last) {
        var rows = new ArrayList<BitSet>();
        // One common selector covers the first 136 distinct rows, then a
        // disjoint singleton makes the exact minimum two in either encoding.
        for (int i = 0; i < 17; i++) for (int j = i + 1; j < 17; j++) rows.add(cut(i, j, last));
        rows.add(cut(31));
        manyRows(rows, last + 1, 2, 65_536);
    }

    private static void manyRows(List<BitSet> rows, int n, int optimum, long work) {
        var budget = new PlanningBudget(0, work, MEMORY, () -> false, System::nanoTime);
        try (var arm = CountHittingSet.unitCosts(rows, n, budget)) {
            check(arm != null, "representable wide row set");
            while (!arm.step()) replay(arm, rows, n, optimum);
            replay(arm, rows, n, optimum);
            check(arm.optimal(), "failed to close the projected cover");
        }
        check(budget.reservedBytes() == 0, "wide row storage");
    }

    public static void main(String[] args) {
        var triangle = List.of(cut(0, 63), cut(63, 64), cut(0, 64));
        check(exact(triangle, 65) == 2, "bad reference");
        var denied = new PlanningBudget(0, WORK, () -> false);
        var original = new BigInteger[65];
        Arrays.fill(original, ONE);
        try (var arm = new CountHittingSet(triangle, original, denied)) {
            check(arm.step() && arm.counts() == null && arm.lowerBound().equals(ZERO) && !arm.optimal(),
                    "unprojected bottleneck changed");
        }
        check(denied.nodes() == 0 && denied.reservedBytes() == 0, "declined baseline charged");
        evaluate(triangle, 65, 4096, MEMORY, true);
        evaluate(List.of(cut(0, 63), cut(0), cut(63)), 64, 4096, MEMORY, true);
        evaluate(List.of(cut(2), cut(), cut(65)), 66, 4096, MEMORY, true);
        evaluate(List.of(), 66, 4096, MEMORY, true);
        evaluate(List.of(cut(0, 1, 65), cut(0, 1, 65), cut(1), cut(66)), 67, 4096, MEMORY, true);
        var distinct = new ArrayList<BitSet>();
        for (int row = 0; row < 7; row++) {
            var bits = new BitSet();
            for (int i = 1; i <= 64; i++) if ((i & (1 << row)) != 0) bits.set(i == 64 ? 1024 : i);
            distinct.add(bits);
        }
        evaluate(distinct, 1025, 65_536, MEMORY, true);
        distinct.get(0).set(1025);
        distinct.get(6).set(1025);
        decline(distinct, 1026, 65_536, MEMORY);
        manyRows(Collections.nCopies(129, cut(0, 64)), 65, 1, 4096);
        manyRows(63);
        manyRows(64);
        decline(List.of(cut(999_999)), 1_000_000, 4096, MEMORY);
        evaluate(triangle, 65, 255, MEMORY, true);
        for (int bits = 1; bits <= 16; bits++) evaluate(triangle, 65, 4096, 1L << bits, false);
        for (int g = 255; g < 401; g++) evaluate(triangle, 65, g, MEMORY, false);
        // Dense repeated choices, but just three distinct signatures.
        for (int n : new int[]{256, 1024, 2048}) {
            var cycle = List.of(new BitSet(), new BitSet(), new BitSet());
            for (int i = 0; i < n; i++) {
                cycle.get(i % 3).set(i);
                cycle.get((i + 1) % 3).set(i);
            }
            evaluate(cycle, n, 4096, MEMORY, true);
        }
        interruptions(triangle, 65);
        var random = new Random(1617);
        for (int trial = 0; trial < 120; trial++) {
            int n = 65 + random.nextInt(64), m = 3 + random.nextInt(5), groups = 2 + random.nextInt(6);
            var rows = new ArrayList<BitSet>();
            for (int i = 0; i < m; i++) rows.add(new BitSet());
            int[] incidence = random.ints(groups, 1, 1 << m).toArray();
            for (int i = 0; i < n; i++) {
                int mask = incidence[random.nextInt(groups)];
                for (int r = 0; r < m; r++) if ((mask & (1 << r)) != 0) rows.get(r).set(i);
            }
            for (var bits : rows) if (bits.isEmpty()) bits.set(random.nextInt(n));
            evaluate(rows, n, 4096, MEMORY, true);
            Collections.shuffle(rows, random);
            evaluate(rows, n, 4096, MEMORY, true);
        }
        System.out.println("SeedSupportProjectionTest PASS samples=" + samples + " closed=" + solved +
                " forcedCancellations=" + interruptions + " totalWork=" + scanned);
    }
}
