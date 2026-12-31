// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Exhaust every original assignment to check SAT/UNSAT across learning and undo. */
public final class CountDomainLearningTest {
    public static void main(String[] args) {
        allocationRefusal();
        crossEquationReason(false);
        crossEquationReason(true);
        int sat = 0, unsat = 0, cases = 0;
        var random = new Random(2026102043L);
        for (int seed = 0; seed < 384; seed++) {
            boolean expanded = seed >= 256;
            int n = 5 + seed % (expanded ? 3 : 2);
            BigInteger offset = seed % 7 == 0 ? BigInteger.ONE.shiftLeft(90).negate() : BigInteger.valueOf(-2);
            var lo = new BigInteger[n]; var hi = new BigInteger[n]; var planted = new BigInteger[n];
            Arrays.fill(lo, offset); Arrays.fill(hi, offset.add(BigInteger.valueOf(3)));
            for (int i = 0; i < n; i++) planted[i] = offset.add(BigInteger.valueOf(random.nextInt(4)));
            var rows = new ArrayList<ExactLinearProgram.Constraint>();
            for (int r = 0; r < 3; r++) {
                var terms = new LinkedHashMap<Integer, BigInteger>();
                while (terms.size() < (expanded ? n : 3 + seed % 2)) {
                    int a = random.nextInt(11) - 5;
                    if (a != 0) terms.put(random.nextInt(n), BigInteger.valueOf(a));
                }
                // Ensure that every model admits the optional weighted analysis.
                int first = terms.keySet().iterator().next(); terms.put(first, BigInteger.TWO);
                BigInteger rhs = sum(terms, planted);
                if ((seed & 1) == 1 && r == 0) rhs = rhs.add(BigInteger.ONE);
                rows.addAll(CountEqualitySupportTest.pair(terms, rhs));
            }
            var witnesses = new ArrayList<BigInteger[]>();
            for (int encoded = 0; encoded < (1 << (2 * n)); encoded++) {
                var point = new BigInteger[n];
                for (int i = 0; i < n; i++) point[i] = offset.add(BigInteger.valueOf((encoded >>> (2 * i)) & 3));
                if (valid(rows, point)) witnesses.add(point);
            }
            boolean expected = !witnesses.isEmpty();
            for (int order = 0; order < 3; order++) {
                var ordered = new ArrayList<>(rows);
                if (order != 0) Collections.shuffle(ordered, new Random(seed * 7L + order));
                checkSearch(ordered, lo, hi, expanded, witnesses, -1, "seed=" + seed + "; order=" + order);
                if (expected) sat++;
                else unsat++;
                cases++;
            }
        }
        check(sat > 0 && unsat > 0, "Missing finite coverage");
        System.out.println("Domain learning: cases=" + cases + "; SAT=" + sat + "; UNSAT=" + unsat);
    }

    private static void checkSearch(List<ExactLinearProgram.Constraint> rows,
                                    BigInteger[] lo, BigInteger[] hi, boolean expanded,
                                    List<BigInteger[]> witnesses, int priority, String detail) {
        var budget = new PlanningBudget(0, 4_000_000, 32L << 20, () -> false, System::nanoTime);
        try (var support = CountEqualityQueries.create(rows, lo, hi, budget);
             var search = new CountLcg(rows, lo, hi, budget)) {
            check(support != null, "No equality support");
            search.supportEqualities(support);
            check(search.supportDomains(), "No equality domains");
            if (expanded) while (!search.expandEqualityDomains()) {}
            if (priority >= 0) search.lowFirstRange(priority, priority + 1);
            long version = -1;
            var checked = new HashSet<CountConflict>();
            boolean done;
            do {
                done = CountFrontierChecks.visit(budget, 31, search::step);
                // All endpoints and conflicts available to other branches must
                // hold for every original solution, even after backtracking.
                if (version != search.rootVersion()) {
                    var box = search.rootBox();
                    for (var point : witnesses) for (int i = 0; i < point.length; i++) {
                        check(box.lower(i).compareTo(point[i]) <= 0 && box.upper(i).compareTo(point[i]) >= 0,
                                "Shared endpoint excludes an original witness: " + detail);
                    }
                    version = box.version();
                }
                for (var conflict : search.learnedConflicts()) if (checked.add(conflict))
                    for (var point : witnesses) check(!valid(conflict.assumptions(), point),
                            "Shared conflict lost a local premise: " + detail);
            } while (!done);
            var counts = search.counts();
            check(search.infeasible() == witnesses.isEmpty(), "Exhaustive completion mismatch: " + detail);
            check((counts == null) == witnesses.isEmpty(), "Missing or spurious solution: " + detail);
            if (counts != null) check(witnesses.stream().anyMatch(p -> Arrays.equals(p, counts)),
                    "Witness outside the original box: " + detail);
        }
        check(budget.reservedBytes() == 0, "Domain trail leaked");
    }

    private static void allocationRefusal() {
        BigInteger[] lo = {BigInteger.ZERO, BigInteger.ZERO, BigInteger.ZERO};
        BigInteger[] hi = {BigInteger.valueOf(3), BigInteger.ONE, BigInteger.ONE};
        var rows = CountEqualitySupportTest.pair(Map.of(0, BigInteger.ONE, 1, BigInteger.TWO, 2, BigInteger.valueOf(3)), BigInteger.valueOf(3));
        var budget = new PlanningBudget(0, 4_000_000, 32L << 20, () -> false, System::nanoTime);
        try (var support = CountEqualityQueries.create(rows, lo, hi, budget);
             var search = new CountLcg(rows, lo, hi, budget)) {
            search.supportEqualities(support);
            long lease = budget.availableBytes() - 1;
            check(budget.tryReserve(lease), "Failed to prepare domain-specific refusal");
            long before = budget.reservedBytes();
            check(!search.supportDomains() && budget.reservedBytes() == before, "Partial domain allocation on refusal");
            budget.release(lease);
            check(search.supportDomains(), "Refusal corrupted fresh candidate");
            while (!search.step()) {}
            check(search.counts() != null, "Refusal lost feasible model");
        }
        check(budget.reservedBytes() == 0, "Refused domain workspace leaked");
    }
    private static void crossEquationReason(boolean expanded) {
        // At t=0, A removes x=2 without changing x's hull. B cannot see t,
        // but consumes that hole to force x=0. Its reason MUST retain t=0:
        // the original model also has the witness (x,y,z,t,u,v)=(2,1,0,1,0,0).
        int n = expanded ? 8 : 6;
        BigInteger[] lo = new BigInteger[n], hi = new BigInteger[n];
        Arrays.fill(lo, BigInteger.ZERO); Arrays.fill(hi, BigInteger.ONE); hi[0] = BigInteger.valueOf(3);
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        rows.addAll(CountEqualitySupportTest.pair(Map.of(0, BigInteger.ONE, 1, BigInteger.TWO,
                2, BigInteger.valueOf(3), 3, BigInteger.ONE.negate()), BigInteger.valueOf(3)));
        var second = new LinkedHashMap<>(Map.of(0, BigInteger.ONE, 4, BigInteger.TWO, 5, BigInteger.valueOf(3)));
        if (expanded) {
            second.put(6, BigInteger.valueOf(4));
            second.put(7, BigInteger.valueOf(4));
        }
        rows.addAll(CountEqualitySupportTest.pair(second, BigInteger.TWO));
        for (int variant = 0; variant < 4; variant++) {
            var original = new ArrayList<>(rows);
            var low = Arrays.copyOf(lo, n + 1);
            var high = Arrays.copyOf(hi, n + 1);
            low[n] = BigInteger.ZERO;
            high[n] = BigInteger.ONE;
            if (variant == 1) high[3] = BigInteger.ZERO;
            if (variant == 2) low[0] = BigInteger.TWO;
            if (variant == 3) {
                // x = 0 now forces the same bit both ways. Prefer t = 0
                // first and require the opposite branch's surviving solution.
                original.add(new ExactLinearProgram.Constraint(Map.of(0, BigInteger.ONE.negate(),
                        n, BigInteger.ONE.negate()), BigInteger.ONE.negate()));
                original.add(new ExactLinearProgram.Constraint(Map.of(0, BigInteger.ONE.negate(),
                        n, BigInteger.ONE), BigInteger.ZERO));
            }
            var witnesses = new ArrayList<BigInteger[]>();
            for (int encoded = 0; encoded < (1 << (n + 2)); encoded++) {
                var point = new BigInteger[n + 1];
                point[0] = BigInteger.valueOf(encoded & 3);
                for (int i = 1; i <= n; i++) point[i] = BigInteger.valueOf((encoded >>> (i + 1)) & 1);
                if (point[0].compareTo(low[0]) < 0 || point[3].compareTo(high[3]) > 0) continue;
                if (valid(original, point)) witnesses.add(point);
            }
            check(!witnesses.isEmpty(), "Missing cross-equation control");
            if (variant >= 2) for (var point : witnesses)
                check(point[0].equals(BigInteger.TWO) && point[3].equals(BigInteger.ONE), "Invalid late escape");
            checkSearch(original, low, high, expanded, witnesses, 3, "cross-equation " + expanded + "/" + variant);
        }
    }

    private static BigInteger sum(Map<Integer, BigInteger> terms, BigInteger[] point) {
        BigInteger sum = BigInteger.ZERO;
        for (var term : terms.entrySet()) sum = sum.add(term.getValue().multiply(point[term.getKey()]));
        return sum;
    }
    private static boolean valid(List<ExactLinearProgram.Constraint> rows, BigInteger[] point) {
        for (var row : rows) if (sum(row.terms(), point).compareTo(row.upper()) > 0) return false;
        return true;
    }
    private static void check(boolean condition, String message) { if (!condition) throw new AssertionError(message); }
}
