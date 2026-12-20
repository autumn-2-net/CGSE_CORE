// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;

import static java.math.BigInteger.*;

/** Each port has spare capacity, yet no column can be rounded down. */
public final class CountLotNoiseTest {
    private static void term(BalancedFlow.Material<String> row, int id, int delta) {
        row.term(id, valueOf(delta));
        if (delta > 0) row.source = row.source == -1 ? id : -2;
        else row.drain = row.drain == -1 ? id : -2;
    }

    private static void exercise(int seed, int size, boolean cancel) {
        var random = new Random(seed);
        var rows = new ArrayList<BalancedFlow.Material<String>>();
        var stock = new LinkedHashMap<String, Long>();
        long prepaid = 1_000_000_007L;
        var ticket = new BalancedFlow.Material<>("ticket");
        term(ticket, 0, 1);
        term(ticket, 1, -1);
        rows.add(ticket);
        stock.put(ticket.key, prepaid);
        int[] required = new int[size];
        for (int j = 0; j < size; j++) {
            // floor((a*x + a-1)/a) = x. Solving all input rows tightly
            // and rounding their solution violates every consumption limit.
            int a = 5 + random.nextInt(13);
            required[j] = 2 + random.nextInt(7);
            int capacity = a * required[j] + a - 1;
            var supply = new BalancedFlow.Material<>("S" + j);
            term(supply, 0, capacity);
            term(supply, 2 + j, -a);
            rows.add(supply);
            stock.put(supply.key, capacity * prepaid);
        }
        // A rectangular demand side with several interchangeable suppliers.
        // Removing any one unit loses at least three, only one is spare.
        for (int i = 0; i < (size + 1) / 2; i++) {
            var demand = new BalancedFlow.Material<>("D" + i);
            int consume = -1;
            for (int j = 0; j < size; j++) {
                if (j / 2 != i && !random.nextBoolean()) continue;
                int rate = 3 + random.nextInt(16);
                term(demand, j + 2, rate);
                consume += rate * required[j];
            }
            term(demand, 1, -consume);
            rows.add(demand);
        }
        Collections.shuffle(rows, random);
        boolean[] stopped = {false};
        var budget = new PlanningBudget(0, 32_000, 4L << 20, () -> stopped[0], System::nanoTime);
        try (var projection = new CountLotProjection<>(rows, size + 2, stock, budget)) {
            while (!projection.step()) {
                if (cancel && budget.reservedBytes() > 50_000) stopped[0] = true;
            }
            if (cancel || projection.size() != 1) throw new AssertionError("No private mix " + seed);
            for (int j = 0; j < size; j++) {
                var mix = projection.quota(j + 2);
                if (mix == null || !mix.repeated().equals(valueOf(required[j])) ||
                        !mix.first().equals(valueOf(required[j] * prepaid)))
                    throw new AssertionError("Invalid integral mix " + seed + "/" + j);
            }
            projection.rewind();
            var runs = ONE.shiftLeft(111);
            var counts = new BigInteger[size + 2];
            counts[0] = runs;
            counts[1] = runs.add(valueOf(prepaid));
            while (!projection.expand(counts)) {}
            for (var row : rows) {
                var held = valueOf(stock.getOrDefault(row.key, 0L));
                for (var e : row.terms.entrySet()) held = held.add(e.getValue().multiply(counts[e.getKey()]));
                if (held.signum() < 0) throw new AssertionError("Negative stock for " + row.key);
            }
        } catch (CancellationException cancelled) {
            if (!stopped[0]) throw cancelled;
        } finally {
            if (budget.reservedBytes() != 0) throw new AssertionError("Retained mix storage");
        }
    }

    public static void main(String[] args) {
        for (int seed = 0; seed < 96; seed++) exercise(seed, 7 + seed % 14, false);
        exercise(47, 24, true);
        System.out.println("CountLotNoiseTest passed 96 shuffled rectangular mixes and cancellation");
    }
}
