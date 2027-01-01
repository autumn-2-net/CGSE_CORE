// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Exhaustive tiny-domain oracle for reversible sparse capacity propagation. */
public final class CountDemandAllocationTest {
    private static int checks;
    public static void main(String[] args) {
        var random = new Random(0xCA9AC17L);
        for (int sample = 0; sample < 1200; sample++) {
            int variables = 2 + sample % 2;
            var rows = new ArrayList<ExactLinearProgram.Constraint>();
            for (int i = 0; i < variables; i++) rows.add(row(Map.of(i, 1), 4));
            for (int r = 0; r < 4; r++) {
                var terms = new LinkedHashMap<Integer, Integer>();
                for (int i = 0; i < variables; i++) { int a = random.nextInt(7) - 3; if (a != 0) terms.put(i, a); }
                rows.add(row(terms, random.nextInt(17) - 8));
            }
            boolean expected = enumerate(rows, new BigInteger[variables], 0);
            var answer = solve(variables, rows, 16L << 20);
            check((answer != null) == expected, "Tiny finite domain disagrees with exhaustive oracle, sample=" + sample);
            if (answer != null) check(valid(rows, answer), "Allocation escaped an original constraint");
        }
        var a = BigInteger.ONE.shiftLeft(90).add(BigInteger.valueOf(7));
        var b = BigInteger.ONE.shiftLeft(88).add(BigInteger.valueOf(11));
        var exact = List.of(new ExactLinearProgram.Constraint(Map.of(0, BigInteger.ONE), a),
                new ExactLinearProgram.Constraint(Map.of(1, BigInteger.ONE), b),
                new ExactLinearProgram.Constraint(Map.of(0, BigInteger.ONE.negate(), 1, BigInteger.ONE.negate()), a.add(b).negate()));
        var counts = solve(2, exact, 16L << 20);
        check(counts != null && counts[0].equals(a) && counts[1].equals(b), "Capacity split lost exact quantities above long");
        check(solve(2, exact, 16) == null, "Optional memory refusal invented counts");
        repeatedFeedbackRollback();
        anchoredFeedback();
        reversibleSources();
        fundedDemand();
        System.out.println("CountDemandAllocationTest PASS: checks=" + checks);
    }

    private static void repeatedFeedbackRollback() {
        // Choose x or y in each of two independent demand rows. Choosing
        // both x's makes a >= b + 1 and b >= a, so finite capacity proves
        // that combination impossible. The other three source combinations
        // have explicit zero-a/b oracles.
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        for (int variable : new int[] {0, 1, 4, 5}) rows.add(row(Map.of(variable, 1), 1));
        rows.add(row(Map.of(2, 1), 40_000));
        rows.add(row(Map.of(3, 1), 40_000));
        rows.add(row(new TreeMap<>(Map.of(0, -1, 1, -1)), -1));
        rows.add(row(new TreeMap<>(Map.of(4, -1, 5, -1)), -1));
        rows.add(row(new TreeMap<>(Map.of(0, 1, 4, 1, 3, 1, 2, -1)), 1));
        rows.add(row(new TreeMap<>(Map.of(2, 1, 3, -1)), 0));
        var expected = new HashSet<List<BigInteger>>();
        for (int[] word : new int[][] {{1, 0, 0, 0, 0, 1}, {0, 1, 0, 0, 1, 0}, {0, 1, 0, 0, 0, 1}}) {
            var values = Arrays.stream(word).mapToObj(BigInteger::valueOf).toArray(BigInteger[]::new);
            check(valid(rows, values), "Independent feedback boundary oracle is invalid");
            expected.add(List.of(values));
        }
        var producers = new ArrayList<int[]>();
        for (var row : rows) producers.add(row.terms().entrySet().stream().filter(e -> e.getValue().signum() < 0)
                .mapToInt(Map.Entry::getKey).sorted().toArray());
        var budget = new PlanningBudget(0, 2_000_000, 128L << 10, () -> false, System::nanoTime);
        int first = 0;
        try (var search = new CountDemandAllocation(6, rows, producers, budget)) {
            do {
                while (!search.step()) if (expected.size() == 3) first++;
                var result = search.result();
                check(result != null && valid(rows, result), "Feedback rollback lost an executable source choice");
                check(expected.remove(List.of(result)), "Rollback repeated or invented a source allocation");
            } while (search.reject());
            check(expected.isEmpty(), "Nested rollback failed to restore a sibling's bounds");
        }
        check(budget.reservedBytes() == 0, "Coalesced rollback retained its trail");
        check(first > 1, "No interruptible feedback path");
        for (int stop : new int[] {1, first / 2, first}) {
            var cancelled = new java.util.concurrent.atomic.AtomicBoolean();
            var interrupted = new PlanningBudget(0, 2_000_000, 128L << 10, cancelled::get, System::nanoTime);
            try (var search = new CountDemandAllocation(6, rows, producers, interrupted)) {
                for (int step = 0; step < stop; step++) check(!search.step(), "Feedback probe ended before cancellation");
                cancelled.set(true);
                try { search.step(); throw new AssertionError("Cancellation was swallowed during feedback propagation"); }
                catch (java.util.concurrent.CancellationException expectedCancellation) { checks++; }
                check(search.result() == null, "Interrupted propagation published unfinished counts");
            }
            check(interrupted.reservedBytes() == 0, "Interrupted feedback retained its coalesced trail");
        }
        var limited = new PlanningBudget(0, 2_000_000, 128L << 10, () -> false, System::nanoTime);
        long occupied;
        try (var search = new CountDemandAllocation(6, rows, producers, limited)) {
            while (limited.reservedBytes() == 0)
                check(!search.step(), "Memory control did not reach the allocation phase");
            long base = limited.reservedBytes();
            while (limited.reservedBytes() == base)
                check(!search.step(), "Memory control did not enter a reversible decision");
            occupied = limited.availableBytes();
            limited.reserve(occupied);
            while (!search.step()) {}
            check(search.result() == null, "Trail memory refusal published unfinished counts");
        }
        limited.release(occupied);
        check(limited.reservedBytes() == 0, "Trail memory refusal retained reservations");
    }

    private static void reversibleSources() {
        // An unbounded producer opens exactly the same debt after its
        // return cycle. The second producer makes a direct delivery.
        var loop = List.of(row(new TreeMap<>(Map.of(0, -1, 1, 1, 2, -1)), -1), row(Map.of(0, 1, 1, -1), 0));
        var witness = solve(3, loop, 128L << 10);
        check(witness != null && valid(loop, witness) && witness[2].signum() > 0,
                "A neutral return path starved the productive sibling");
        var surplus = new ArrayList<>(loop);
        surplus.add(row(Map.of(0, -1), 0));
        var withOutput = solve(3, surplus, 128L << 10);
        check(withOutput != null && valid(surplus, withOutput) && withOutput[2].signum() > 0,
                "Unused coproducts made a neutral source appear productive");
        var many = new ArrayList<ExactLinearProgram.Constraint>();
        for (int pair = 0; pair < 97; pair++)
            many.add(row(Map.of(2 * pair, -1, 2 * pair + 1, -1), -1));
        var point = solve(194, many, 1L << 20);
        check(point != null && valid(many, point), "Independent feasible sources abandoned a deep trail");
    }

    private static void anchoredFeedback() {
        // x >= y+1 and q*y >= (q-1)*x imply x>=q, y>=q-1. Ensure
        // jumping over the slow interval preserves the exact lower endpoint.
        var q = BigInteger.ONE.shiftLeft(180).add(BigInteger.valueOf(7));
        for (int anchor : new int[]{-1, 0, 1}) for (boolean reverse : List.of(false, true)) {
            var rows = new ArrayList<ExactLinearProgram.Constraint>();
            rows.add(row(Map.of(0, -1, 1, 1), -1));
            rows.add(new ExactLinearProgram.Constraint(Map.of(0, q.subtract(BigInteger.ONE), 1, q.negate()),
                    BigInteger.ZERO));
            if (anchor != 1) rows.add(new ExactLinearProgram.Constraint(Map.of(0, BigInteger.ONE),
                    q.add(BigInteger.valueOf(anchor))));
            if (reverse) Collections.reverse(rows);
            var x = solve(2, rows, 128L << 10);
            if (anchor < 0) check(x == null, "Exceeded a strict anchor");
            else check(x != null && valid(rows, x) && x[0].equals(q) && x[1].equals(q.subtract(BigInteger.ONE)),
                    "Missed the least exact feedback pair");
        }
    }

    private static void fundedDemand() {
        var finish = recipe("finish", "A", 2, "goal", 1);
        var back = recipe("back", "A", 1, "B", 1);
        for (boolean preserve : List.of(false, true)) for (boolean raw : List.of(false, true))
            for (int gain : new int[]{1, 2}) for (long held : new long[]{1, 2, 3}) {
                var recipes = new ArrayList<>(List.of(finish, recipe("source", "B", 1, "A", gain), back));
                if (raw) recipes.add(recipe("feed", "ore", 1, "A", 1));
                var stock = raw ? Map.of("ore", 1L, "A", held) : Map.of("A", held);
                var budget = new PlanningBudget(0, 100_000, 16L << 20, () -> false, System::nanoTime);
                try (var demand = new CountDemandSearch<>(new GraphCompiler<>(recipes), "goal", 1, stock,
                        Set.of(), Map.of("A", 1L), Set.of(), preserve, true, budget, System.nanoTime())) {
                    while (!demand.step()) {}
                    var answer = demand.result();
                    // With no net gain, finish and the final reserve require
                    // three original A units including the optional ore.
                    boolean funded = gain > 1 || held + (raw ? 1 : 0) >= 3;
                    check(funded == (answer != null), "Incorrect return loop proposal for " + stock + "/" + gain);
                    if (answer == null) continue;
                    check(answer.status().executable() && answer.seeds().equals(Map.of("A", 1L)) &&
                            answer.missingExact().isEmpty(), "Lost a mandatory reserve or borrowed material");
                    answer.initialExact().forEach((key, n) -> check(
                            n.compareTo(BigInteger.valueOf(stock.getOrDefault(key, 0L))) <= 0, "Unfunded input"));
                    PlanVerifier.verify(answer);
                    PlanVerifier.verifyRuntimeInventory(answer);
                } finally { check(budget.reservedBytes() == 0, "Return loop retained workspace"); }
            }
    }

    private static GraphRecipe<String> recipe(String id, String input, long take, String output, long amount) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(input, take)), Map.of(output, amount));
    }

    private static BigInteger[] solve(int variables, List<ExactLinearProgram.Constraint> rows, long memory) {
        var producers = new ArrayList<int[]>();
        for (var row : rows) producers.add(row.terms().entrySet().stream().filter(e -> e.getValue().signum() < 0)
                .mapToInt(Map.Entry::getKey).toArray());
        var budget = new PlanningBudget(0, 2_000_000, memory, () -> false, System::nanoTime);
        BigInteger[] result;
        try (var search = new CountDemandAllocation(variables, rows, producers, budget)) {
            while (!search.step()) {}
            result = search.result();
        }
        check(budget.reservedBytes() == 0, "Capacity branch or rollback leaked reservations");
        return result;
    }

    private static boolean enumerate(List<ExactLinearProgram.Constraint> rows, BigInteger[] values, int at) {
        if (at == values.length) return valid(rows, values);
        for (int value = 0; value <= 4; value++) {
            values[at] = BigInteger.valueOf(value);
            if (enumerate(rows, values, at + 1)) return true;
        }
        return false;
    }
    private static boolean valid(List<ExactLinearProgram.Constraint> rows, BigInteger[] values) {
        for (var row : rows) {
            BigInteger sum = BigInteger.ZERO;
            for (var term : row.terms().entrySet()) sum = sum.add(values[term.getKey()].multiply(term.getValue()));
            if (sum.compareTo(row.upper()) > 0) return false;
        }
        return true;
    }
    private static ExactLinearProgram.Constraint row(Map<Integer, Integer> terms, long upper) {
        var exact = new LinkedHashMap<Integer, BigInteger>(); terms.forEach((k, v) -> exact.put(k, BigInteger.valueOf(v)));
        return new ExactLinearProgram.Constraint(exact, BigInteger.valueOf(upper));
    }
    private static void check(boolean value, String message) { checks++; if (!value) throw new AssertionError(message); }
}
