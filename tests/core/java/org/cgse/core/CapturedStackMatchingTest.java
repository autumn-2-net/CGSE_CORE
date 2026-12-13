// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;

public final class CapturedStackMatchingTest {
    private static PlanningBudget budget() {
        return new PlanningBudget(0, 60_000_000, 60_000_000, 8192, 128L << 20, () -> false, System::nanoTime, true);
    }

    // Every key is short of a stack. Half the slots take the largest residues.
    private static void residues(boolean equal) {
        int n = 4096;
        var b = budget();
        var left = new LinkedHashMap<Integer, BigInteger>();
        var used = new LinkedHashMap<Integer, BigInteger>();
        for (int i = 0; i < n; i++) left.put(i, valueOf(equal ? 1 : i + 1));
        try (var m = new CapturedStackMatching<>(left, b)) {
            if (!m.add(new ArrayList<>(left.keySet()), valueOf(equal ? 2 : n + 1), valueOf(n / 2), used))
                throw new AssertionError(m.declined());
            while (!m.step()) {}
            long gap = left.values().stream().filter(v -> v.signum() < 0).mapToLong(v -> -v.longValueExact()).sum();
            long expected = equal ? n / 2 : (long) (n / 2) * (n / 2 + 1) / 2;
            if (m.declined() != null || used.size() != n / 2 || gap != expected || b.nodes() >= 100L * n)
                throw new AssertionError(m.declined() + " gap=" + gap + " work=" + b.nodes());
        }
        if (b.reservedBytes() != 0) throw new AssertionError("workspace leak");
    }

    private static void exchange() {
        var b = budget();
        var left = new HashMap<>(Map.of("A", TEN, "B", valueOf(7), "C", valueOf(8), "D", ONE));
        var first = new HashMap<String, BigInteger>();
        var second = new HashMap<String, BigInteger>();
        try (var m = new CapturedStackMatching<>(left, b)) {
            // The second slot should take C, then move the earlier A to B.
            // Spending D directly instead would add six more missing items.
            if (!m.add(List.of("A", "B"), TEN, ONE, first) ||
                    !m.add(List.of("A", "C", "C", "D"), TEN, TWO, second))
                throw new AssertionError(m.declined());
            while (!m.step()) {}
            if (m.declined() != null || !first.equals(Map.of("B", ONE)) || !second.equals(Map.of("A", ONE, "C", ONE)) ||
                    !left.equals(Map.of("A", ZERO, "B", valueOf(-3), "C", valueOf(-2), "D", ONE)))
                throw new AssertionError(first + " " + second + " " + left);
        }
        if (b.reservedBytes() != 0) throw new AssertionError("exchange leak");
    }

    public static void main(String[] args) {
        residues(true);
        residues(false);
        exchange();
        System.out.println("CapturedStackMatchingTest passed");
    }
}
