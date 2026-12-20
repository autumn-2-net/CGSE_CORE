// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.LinkedHashMap;
import java.util.Random;

/** Exact reference arithmetic through promotions, wide debits and re-use. */
public final class ExecutionCountsTest {
    private static final long MAX = Long.MAX_VALUE;
    private static final BigInteger LIMIT = BigInteger.valueOf(MAX);

    public static void main(String[] args) {
        var ledger = new ExecutionCounts<Integer>();
        ledger.add(0, MAX);
        ledger.add(0, 1);
        var saved = ledger.snapshot();
        var capped = ledger.longView();
        ledger.take(0, MAX, 1);
        check(ledger.exact(0).equals(BigInteger.ONE) && ledger.capped(0) == 1);
        ledger.take(0, 1, 1);
        check(ledger.isEmpty() && saved.get(0).equals(LIMIT.add(BigInteger.ONE)));
        check(capped.get(0) == MAX && ledger.longView().isEmpty());
        try {
            capped.put(0, 1L);
            throw new AssertionError("mutable snapshot");
        } catch (UnsupportedOperationException expected) {
            check(capped.get(0) == MAX);
        }
        ledger.add(0, LIMIT, MAX);
        ledger.take(0, MAX, MAX - 1);
        ledger.take(0, MAX - 1, 1);
        try {
            ledger.take(0, 2, MAX);
            throw new AssertionError("underflow");
        } catch (IllegalStateException expected) {
            check(ledger.capped(0) == 1);
        }
        ledger.clear();

        var random = new Random(9183356L);
        var expected = new LinkedHashMap<Integer, BigInteger>();
        for (int i = 0; i < 50_000; i++) {
            int k = random.nextInt(32);
            long runs = amount(random), unit = amount(random);
            var value = expected.getOrDefault(k, BigInteger.ZERO);
            var lots = BigInteger.valueOf(runs);
            var product = lots.multiply(BigInteger.valueOf(unit));
            if (random.nextInt(10) == 0) {
                value = random.nextBoolean() ? lots : BigInteger.ZERO;
                ledger.put(k, value);
            } else if (value.compareTo(product) >= 0 && random.nextBoolean()) {
                ledger.take(k, runs, unit);
                value = value.subtract(product);
            } else if (random.nextBoolean()) {
                ledger.add(k, runs);
                value = value.add(lots);
            } else {
                ledger.add(k, lots, unit);
                value = value.add(product);
            }
            if (value.signum() == 0) expected.remove(k);
            else expected.put(k, value);
            check(ledger.exact(k).equals(value) && ledger.capped(k) == value.min(LIMIT).longValueExact());
            if (i % 113 == 0) {
                check(ledger.snapshot().equals(expected));
                check(ledger.longView().equals(ExactAmounts.longView(expected)));
            }
        }
        check(ledger.snapshot().equals(expected));
        System.out.println("ExecutionCountsTest PASS");
    }

    private static long amount(Random r) {
        return switch (r.nextInt(4)) {
            case 0 -> MAX - r.nextInt(12);
            case 1 -> 1;
            case 2 -> 1L << r.nextInt(63);
            default -> 1 + r.nextInt(1000);
        };
    }

    private static void check(boolean ok) {
        if (!ok) throw new AssertionError("execution ledger differs from exact reference");
    }
}
