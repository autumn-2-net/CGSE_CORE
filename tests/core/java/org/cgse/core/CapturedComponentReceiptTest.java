// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;

/** Alias lookup can transfer the settled cost. Current member assignments still require real work. */
public final class CapturedComponentReceiptTest {
    private record Part(int a, int b, int price, int copies, boolean split, boolean common) {}
    private record Run(long first, long second, long compiled, boolean reused, boolean stopped) {}

    private static void add(CapturedStackMatching<Integer> matching, Part part, int a,
                            Map<Integer, BigInteger> balance, List<Map<Integer, BigInteger>> assigned) {
        balance.put(a, valueOf(part.a));
        balance.put(a + 1, valueOf(part.b));
        var costs = new LinkedHashMap<Integer, BigInteger>();
        // Reverse key order in the second component. Matching by position is invalid.
        if (a != 0) costs.put(a + 1, valueOf(3));
        costs.put(a, valueOf(part.price));
        if (a == 0) costs.put(a + 1, valueOf(3));
        for (int j = 0; j < (part.split ? part.copies : 1); j++) {
            var pick = new HashMap<Integer, BigInteger>();
            assigned.add(pick);
            if (!matching.add(costs.keySet(), ONE, part.split ? ONE : valueOf(part.copies), pick, costs))
                throw new AssertionError("unexpected admission failure");
        }
    }

    private static void check(Part part, int a, Map<Integer, BigInteger> balance,
                              List<Map<Integer, BigInteger>> assigned) {
        int taken = 0;
        for (var pick : assigned) {
            int x = pick.getOrDefault(a, ZERO).intValueExact();
            int y = pick.getOrDefault(a + 1, ZERO).intValueExact();
            if (x < 0 || y < 0 || x + y != (part.split ? 1 : part.copies) ||
                    pick.size() != Integer.signum(x) + Integer.signum(y)) throw new AssertionError(assigned);
            taken += x;
        }
        int before = part.a - part.price * taken;
        int after = part.b - 3 * (part.copies - taken);
        if (!balance.get(a).equals(valueOf(before)) || !balance.get(a + 1).equals(valueOf(after)))
            throw new AssertionError(balance);
        // Enumerate every assignment, including any debt that preceded the component.
        for (int i = 0; i <= part.copies; i++) {
            int cost = Math.max(0, part.price * i - part.a) + Math.max(0, 3 * (part.copies - i) - part.b);
            if (cost < Math.max(0, -before) + Math.max(0, -after)) throw new AssertionError(balance);
        }
    }

    private static Run run(Part prior, Part current, long allowance, long writes) {
        return run(prior, current, allowance, writes, 4L << 20);
    }

    private static Run run(Part prior, Part current, long allowance, long writes, long memory) {
        var b = new PlanningBudget(0, allowance, 32_000, writes, memory, () -> false, () -> 0L)
                .unitCompatibility((x, y) -> x.equals(y) || ((Integer) x < 2 ? prior.common : current.common));
        b.parked(need -> { throw new AssertionError("optional reuse displaced a parked search"); });
        var balance = new HashMap<Integer, BigInteger>();
        var first = new ArrayList<Map<Integer, BigInteger>>();
        var second = new ArrayList<Map<Integer, BigInteger>>();
        long start;
        boolean stopped = false;
        try (var matching = new CapturedStackMatching<>(balance, b)) {
            add(matching, prior, 0, balance, first);
            add(matching, current, 2, balance, second);
            if (matching.step()) throw new AssertionError("lost the second component");
            check(prior, 0, balance, first);
            start = b.searchWork();
            try {
                while (!matching.step()) {}
                if (matching.declined() != null) throw new AssertionError(matching.declined());
                check(current, 2, balance, second);
            } catch (PlanningBudget.Exhausted stop) {
                if (stop.limit() != PlanningBudget.Limit.SEARCH_LIMIT) throw stop;
                stopped = true;
            }
        }
        if (b.reservedBytes() != 0) throw new AssertionError("retained component memory");
        boolean hit = b.diagnostics().contains("stack_assignment@");
        if (hit && b.cacheAccessWork() == 0) throw new AssertionError("unaccounted lookup");
        return new Run(start, b.searchWork() - start, b.compilationWork(), hit, stopped);
    }

    private static void compare(Part prior, Part current, boolean equivalent) {
        var cold = run(prior, current, 32_000, 0);
        var warm = run(prior, current, 32_000, 8_192);
        if (cold.reused || cold.stopped || warm.stopped || warm.reused != equivalent ||
                warm.first != cold.first || warm.compiled != cold.compiled || warm.compiled == 0)
            throw new AssertionError(cold + " " + warm);
        if (!equivalent) {
            if (warm.second != cold.second) throw new AssertionError("a near miss changed paid search");
            return;
        }
        // Both edges are visited. Each selected member in these fixtures needs one physical debit.
        long restore = 2L + (current.split ? current.copies : 1);
        if (warm.second != restore || warm.second >= cold.second)
            throw new AssertionError("settled cost was recomputed " + cold + " " + warm);
        long tight = cold.first + restore;
        if (!run(prior, current, tight, 0).stopped || run(prior, current, tight, 8_192).stopped ||
                !run(prior, current, tight - 1, 8_192).stopped)
            throw new AssertionError("the physical debit must be charged exactly once");
    }

    private static CapturedEdgeCounts<Integer> component(int key, Map<Integer, BigInteger> balance, PlanningBudget b) {
        balance.put(key, TWO);
        balance.put(key + 1, ZERO);
        var row = new CapturedStackMatching.Row<>(List.of(key, key + 1), ONE, ONE, new HashMap<>(),
                Map.of(key, TWO, key + 1, valueOf(3)));
        return new CapturedEdgeCounts<>(List.of(row), balance, b);
    }

    private static void foreign(boolean otherOrder) {
        var before = new PlanningBudget(0, 32_000, 4L << 20, () -> false, () -> 0L);
        var after = otherOrder ? new PlanningBudget(0, 32_000, 4L << 20, () -> false, () -> 0L) : before;
        var old = new HashMap<Integer, BigInteger>();
        var current = otherOrder ? old : new HashMap<Integer, BigInteger>();
        try (var prior = component(0, old, before); var next = component(2, current, after)) {
            if (!prior.step(null) || !prior.settled() || !next.step(prior) || !next.settled() ||
                    after.diagnostics().contains("stack_assignment@") || current.get(2).signum() != 0)
                throw new AssertionError("a different order or ledger borrowed a private component");
        }
        if (before.reservedBytes() != 0 || after.reservedBytes() != 0)
            throw new AssertionError("cross-order reservation");
    }

    public static void main(String[] args) {
        foreign(false);
        foreign(true);
        var funded = new Part(2, 0, 2, 1, false, true);
        var shortfall = new Part(1, 0, 2, 1, false, true);
        var units = new Part(2, 0, 2, 1, false, false);
        var pair = new Part(2, 0, 2, 2, false, true);
        compare(funded, funded, true);
        compare(shortfall, shortfall, true);
        compare(units, units, true);
        compare(pair, new Part(2, 0, 2, 2, true, true), true);
        compare(funded, new Part(2, -7, 2, 1, false, true), true);
        compare(funded, shortfall, false);
        compare(funded, pair, false);
        compare(funded, units, false);
        compare(funded, new Part(2, 0, 4, 1, false, true), false);
        compare(funded, new Part(0, 2, 2, 1, false, true), false);
        // The first cap fits either component alone. The second fits both
        // but leaves insufficient space for the alias table.
        for (long memory : new long[]{3_600, 6_100}) {
            var cold = run(funded, funded, 32_000, 0, memory);
            var warm = run(funded, funded, 32_000, 8_192, memory);
            if (warm.stopped || warm.reused || !cold.equals(warm)) throw new AssertionError(warm);
        }
    }
}
