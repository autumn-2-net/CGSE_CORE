// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;

/** Independently expand required lots on trees, then replay every unfolded row. */
public final class CountStockFoldingTest {
    private static PlanningBudget budget(long bytes) {
        return new PlanningBudget(0, 1_000_000, 1_000_000, 8192, bytes, () -> false, System::nanoTime, true);
    }

    private static BalancedFlow.Material<String> row(String key, int... coefficients) {
        var r = new BalancedFlow.Material<>(key);
        for (int i = 0; i < coefficients.length; i += 2) r.term(coefficients[i], valueOf(coefficients[i + 1]));
        return r;
    }

    private static void tree(Random rng, int n) {
        var b = budget(16L << 20);
        int amount = rng.nextInt(20) + 1;
        var need = new BigInteger[n];
        need[n - 1] = valueOf(amount);
        var rows = new ArrayList<BalancedFlow.Material<String>>();
        rows.add(row("target", n - 1, 1));
        var raw = row("raw");
        raw.raw = true;
        var bill = ZERO;
        for (int j = n - 1; j >= 0; j--) {
            if (j < n - 1) {
                int to = j + 1 + rng.nextInt(n - 1 - j);
                int output = rng.nextInt(11) + 1;
                int multiplier = rng.nextInt(4) + 1;
                rows.add(row("m" + j, j, output, to, -output * multiplier));
                need[j] = need[to].multiply(valueOf(multiplier));
            }
            var perLot = valueOf(1 + rng.nextInt(7));
            raw.term(j, perLot.negate());
            bill = bill.add(need[j].multiply(perLot));
        }
        rows.add(raw);
        Collections.shuffle(rows.subList(1, rows.size()), rng);
        try (var fold = new CountStockFolding<>(rows, n, Map.of(), b);
             var lp = new CountDualTableau(n + 1, b)) {
            while (!fold.step()) {}
            if (fold.failed() || raw.support.size() != 1 || !raw.support.containsKey(n - 1))
                throw new AssertionError("incomplete tree");
            for (var r : rows) {
                if (r.projected) continue;
                lp.begin(r == rows.get(0) ? valueOf(-amount) : ZERO);
                r.support.forEach(lp::term);
                if (r == raw) lp.purchase(n);
                lp.end();
            }
            while (!lp.step()) {}
            if (!lp.attained() || !bill.equals(lp.count(n))) throw new AssertionError("purchase");
            for (int j = 0; j < n; j++) if (!need[j].equals(fold.count(lp, j)))
                throw new AssertionError("firing " + j);
            for (var r : rows) {
                var total = r == raw ? bill : r == rows.get(0) ? valueOf(-amount) : ZERO;
                for (var arc : r.terms.entrySet())
                    total = total.add(fold.count(lp, arc.getKey()).multiply(arc.getValue()));
                if (total.signum() != 0) throw new AssertionError("replay " + r.key);
            }
        }
        if (b.reservedBytes() != 0) throw new AssertionError("memory");
    }

    private static void protectedRows() {
        var end = row("end", 5, 1);
        var held = row("held", 0, 1, 5, -1);
        var split = row("split", 1, 1, 5, -1, 4, -1);
        var dual = row("dual", 2, 1, 5, -1);
        var coproduct = row("side", 2, 1, 4, -2);
        var fractional = row("left", 3, 3, 5, -5);
        var token = row(null, 4, 1, 5, -1);
        var rows = List.of(end, held, split, dual, coproduct, fractional, token);
        var b = budget(1 << 20);
        try (var fold = new CountStockFolding<>(rows, 6, Map.of("held", 1L), b)) {
            while (!fold.step()) {}
            if (fold.failed() || rows.stream().anyMatch(r -> r.projected || r.support != r.terms))
                throw new AssertionError("lost an independent constraint");
        }
        // The root of a closed chain cannot be eliminated.
        var ring = List.of(row("end", 0, 1), row("a", 1, 2, 2, -2), row("b", 2, 3, 1, -3));
        try (var fold = new CountStockFolding<>(ring, 3, Map.of(), b)) {
            while (!fold.step()) {}
            if (fold.failed() || ring.stream().filter(r -> r.projected).count() != 1)
                throw new AssertionError("closed chain");
        }
        if (b.reservedBytes() != 0) throw new AssertionError("memory");
    }

    public static void main(String[] args) {
        var rng = new Random(91275011);
        for (int i = 0; i < 256; i++) tree(rng, 2 + rng.nextInt(65));
        tree(rng, 1024);
        protectedRows();
        System.out.println("CountStockFoldingTest PASS");
    }
}
