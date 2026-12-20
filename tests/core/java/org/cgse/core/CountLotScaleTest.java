// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Map;
import java.util.Random;

import static java.math.BigInteger.*;

/** The aggregate opening can be feasible even when an individual lot cannot be made. */
public final class CountLotScaleTest {
    public static void main(String[] args) {
        for (long count : new long[]{2, 18, 1L << 32, Long.MAX_VALUE / 2 - 1}) {
            for (int trial = 0; trial < 16; trial++) {
                checkOpening(count, 1, trial);
                checkOpening(count, 2, trial);
            }
        }
        System.out.println("CountLotScaleTest passed 128 private groups, exact and indivisible prepaid lots");
    }

    private static BalancedFlow.Material<String> row(String key, int... rates) {
        var m = new BalancedFlow.Material<>(key);
        for (int j = 0; j < rates.length; j++) {
            if (rates[j] == 0) continue;
            m.term(j, valueOf(rates[j]));
            if (rates[j] > 0) m.source = m.source == -1 ? j : -2;
            else m.drain = m.drain == -1 ? j : -2;
        }
        return m;
    }

    private static void checkOpening(long count, int feed, int trial) {
        // One opening ticket covers one withdrawal. Both converters
        // consume two A and one B, returning two C. When feed=1, only
        // pairs of opening tickets can pay for a whole conversion.
        var rows = new ArrayList<BalancedFlow.Material<String>>();
        rows.add(row("ticket", 1, -1, 0, 0));
        rows.add(row("A", 2, 0, -2, -2));
        rows.add(row("B", 1, 0, -1, -1));
        rows.add(row("C", 0, -1, 2, 2));
        Collections.shuffle(rows, new Random(trial));
        var stock = Map.of("ticket", count, "A", count * feed, "B", count);
        var budget = new PlanningBudget(0, 10_000, 2L << 20, () -> false, System::nanoTime);
        try (var projection = new CountLotProjection<>(rows, 4, stock, budget)) {
            while (!projection.step()) {}
            if (projection.size() != 1) throw new AssertionError("Lost aggregate opening " + count + "/" + feed);
            var runs = valueOf(Long.MAX_VALUE).add(TEN);
            BigInteger[] point = {runs, valueOf(count).add(runs), ZERO, ZERO};
            projection.rewind();
            while (!projection.expand(point)) {}
            for (BigInteger value : point) if (value.signum() < 0) throw new AssertionError("Negative count");
            for (var m : rows) {
                var held = valueOf(stock.getOrDefault(m.key, 0L));
                for (var term : m.terms.entrySet()) held = held.add(term.getValue().multiply(point[term.getKey()]));
                if (held.signum() < 0) throw new AssertionError("Unfunded " + m.key);
            }
            // No regular supply may be borrowed by the first count withdrawals.
            if (feed == 1 && !projection.quota(2).first().add(projection.quota(3).first()).equals(valueOf(count / 2)))
                throw new AssertionError("Incorrect opening allocation");
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Leaked scaled or original tableau");
    }
}
