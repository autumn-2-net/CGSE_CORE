// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.math.BigInteger.*;

public final class CountLinkedLotsTest {
    private static void check(boolean condition, Object detail) {
        if (!condition) throw new AssertionError(detail);
    }

    private static BalancedFlow.Material<String> row(String key, int... amounts) {
        var row = new BalancedFlow.Material<>(key);
        for (int i = 0; i < amounts.length; i += 2) {
            int j = amounts[i], n = amounts[i + 1];
            row.term(j, valueOf(n));
            if (n > 0) row.source = row.source == -1 ? j : -2;
            else row.drain = row.drain == -1 ? j : -2;
        }
        return row;
    }

    private static BigInteger[] solve(List<BalancedFlow.Material<String>> rows, int columns, long requested,
                                      Map<String, Long> stock, boolean preview, long bytes, boolean cancel) {
        var stop = new AtomicBoolean();
        var budget = new PlanningBudget(0, 1_000_000, 1_000_000, 8192, bytes, stop::get, System::nanoTime, true);
        int credits = 0;
        for (int i = 0; i < rows.size(); i++) {
            var row = rows.get(i);
            row.index = i;
            if (row.source == -1) { row.raw = true; credits++; }
        }
        try (var model = new CountLinkedLots<>(rows, stock, valueOf(requested), columns, preview ? credits : 0, budget)) {
            while (!model.step()) if (cancel) stop.set(true);
            return model.counts();
        } finally {
            check(budget.reservedBytes() == 0, budget.reservedBytes());
        }
    }

    // One deposit per withdrawal. An aggregate cover can be impossible to
    // split between turns. Both equations below have a unique one-turn mix.
    private static void turns(int p, int q, int need, long runs, int x, int y) {
        var rows = List.of(row("T", 3, 1), row("slot", 0, 1, 3, -1), row("raw", 0, -1),
                row("deposit", 0, need, 1, -p, 2, -q), row("withdraw", 1, p, 2, q, 3, -need));
        for (int gap : new int[]{0, 1}) {
            var v = solve(rows, 4, runs, Map.of("raw", runs - gap), gap == 1, 1L << 20, false);
            var n = valueOf(runs);
            check(Arrays.equals(v, new BigInteger[]{n, n.multiply(valueOf(x)), n.multiply(valueOf(y)), n}),
                    Arrays.toString(v));
        }
    }

    // Leaving a residue here is essential. Failure of the zero-residue
    // restriction cannot exclude running each of the two recipes once.
    private static void surplus() {
        var rows = List.of(row("T", 1, 1), row("parts", 0, 2, 1, -1),
                row("stock", 1, -1), row("raw", 0, -1));
        var stock = Map.of("raw", 1L, "stock", 1L);
        check(solve(rows, 2, 1, stock, false, 1L << 20, false) == null, "fractional purchase");
    }

    // P produces X and a surplus of Y. Q uses X, R uses Q's product
    // and Y. P = Q = R, even if the Y port precedes both tight ports.
    private static void surplusBypass() {
        for (var names : List.of("xyz", "xzy", "yxz", "yzx", "zxy", "zyx")) {
            for (int gap = 0; gap < 2; gap++) {
                var rows = new ArrayList<BalancedFlow.Material<String>>();
                rows.add(row("T", 2, 1));
                for (char name : names.toCharArray()) rows.add(switch (name) {
                    case 'x' -> row("X", 0, 1, 1, -1);
                    case 'z' -> row("Z", 1, 1, 2, -1);
                    default -> row("Y", 0, 5, 2, -1);
                });
                rows.add(row("raw", 0, -1));
                var n = valueOf(13);
                var v = solve(rows, 3, 13, Map.of("raw", 13L - gap), gap != 0, 1L << 20, false);
                check(Arrays.equals(v, new BigInteger[]{n, n, n}), names + " " + Arrays.toString(v));
            }
        }
    }

    // Expansion still licenses a join when it connects different groups.
    private static void expandingJoin() {
        var rows = List.of(row("T", 1, 1), row("parts", 0, 3, 1, -2), row("raw", 0, -1));
        var v = solve(rows, 2, 21, Map.of("raw", 14L), false, 1L << 20, false);
        check(Arrays.equals(v, new BigInteger[]{valueOf(14), valueOf(21)}), Arrays.toString(v));
    }

    private static void chain() {
        int n = 257;
        var rows = new ArrayList<BalancedFlow.Material<String>>();
        rows.add(row("T", n - 1, 1));
        for (int j = 1; j < n; j++) rows.add(row("M" + j, j - 1, 1, j, -2));
        var counts = solve(rows, n, 1, Map.of(), false, 4L << 20, false);
        for (int j = 0; j < n; j++) check(ONE.shiftLeft(n - j - 1).equals(counts[j]), j);
        check(solve(rows, n, 1, Map.of(), false, 4096, false) == null, "low memory");
        try {
            solve(rows, n, 1, Map.of(), false, 4L << 20, true);
            throw new AssertionError("cancellation");
        } catch (CancellationException expected) {
            // The common harness checks cancellation releases every reservation.
        }
    }

    public static void main(String[] args) {
        turns(4, 9, 43, 4, 4, 3);
        turns(11, 8, 62, 65537, 2, 5);
        surplus();
        chain();
        surplusBypass();
        expandingJoin();
        System.out.println("Linked lot and common period proposals passed");
    }
}
