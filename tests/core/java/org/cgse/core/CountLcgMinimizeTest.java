// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.*;

/** Independent finite-box equivalence oracle for learned integer-bound minimization. */
public final class CountLcgMinimizeTest {
    private static int models, handoffs, checked;

    public static void main(String[] args) throws Exception {
        trajectories();
        for (var origin : List.of(BigInteger.ZERO, BigInteger.ONE.shiftLeft(90), BigInteger.ONE.shiftLeft(90).negate())) {
            for (int direction : new int[]{-1, 1})
                for (int threshold = 1; threshold <= 3; threshold++)
                    for (long memory : new long[]{1, 8192, 4L << 20}) chain(origin, direction, threshold, memory);
        }
        wide();
        check(checked > 0 && handoffs > 0, "Missing exclusions or worker handoffs");
        System.out.println("Enumerated models=" + models + ", checked exclusions=" + checked + ", handoffs=" + handoffs);
    }

    // A <= B <= C, and the reflected system. Unequal thresholds exercise
    // both stronger and weaker implications. Enumerate the original box.
    private static void chain(BigInteger origin, int direction, int threshold, long memory) {
        var a = BigInteger.valueOf(direction);
        var rows = List.of(row(Map.of(0, a, 1, a.negate()), 0), row(Map.of(1, a, 2, a.negate()), 0),
                new ExactLinearProgram.Constraint(Map.of(0, a.negate(), 3, a.negate()),
                        origin.multiply(a).multiply(BigInteger.TWO).negate().subtract(BigInteger.valueOf(threshold))),
                new ExactLinearProgram.Constraint(Map.of(2, a, 3, a),
                        origin.multiply(a).multiply(BigInteger.TWO).add(BigInteger.valueOf(2))));
        var low = new BigInteger[4];
        var high = new BigInteger[4];
        Arrays.fill(low, origin.subtract(BigInteger.TWO));
        Arrays.fill(high, origin.add(BigInteger.TWO));
        var budget = new PlanningBudget(0, 2_000_000, memory, () -> false, System::nanoTime);
        try (var search = new CountLcg(rows, low, high, budget, true).minimizeIntegerConflicts()) {
            while (!search.step()) {}
            boolean exists = false;
            for (int i = 0; i < 625; i++) {
                var point = low.clone();
                for (int j = 0, v = i; j < point.length; j++, v /= 5) point[j] = point[j].add(BigInteger.valueOf(v % 5));
                if (!satisfies(rows, point)) continue;
                exists = true;
                exclusions(search.certificate(), point);
            }
            check(!exists || !search.infeasible(), "A true point was removed");
            if (search.counts() != null) check(satisfies(rows, search.counts()), "Infeasible result");
            if (memory == 4L << 20) {
                check(exists == (search.counts() != null) && exists != search.infeasible(), "Wrong chain conclusion");
                replay(search.certificate());
            }
        }
        check(budget.reservedBytes() == 0, "Retained a partial conflict under pressure");
    }

    private static void exclusions(CountProof.Certificate proof, BigInteger[] point) {
        if (proof == null) return;
        outer: for (var clause : proof.forbidden()) {
            checked++;
            for (var row : clause) {
                BigInteger sum = BigInteger.ZERO;
                for (var term : row.terms().entrySet()) sum = sum.add(term.getValue().multiply(point[term.getKey()]));
                if (sum.compareTo(row.upper()) > 0) continue outer;
            }
            throw new AssertionError("A learned exclusion removed a feasible point");
        }
    }

    private static void replay(CountProof.Certificate proof) {
        check(CountProof.verify(proof, 4_000_000) == CountProof.Verdict.VERIFIED, "Proof did not replay");
    }

    // Propagate across 100 links and a wide inequality. Interrupt at different
    // points. No open derivation may be returned as a contradiction.
    private static void wide() {
        int n = 129;
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        Map<Integer, BigInteger> terms = new LinkedHashMap<>();
        for (int i = 0; i < n - 1; i++) {
            if (i < 100) rows.add(row(Map.of(i, BigInteger.ONE, i + 1, BigInteger.ONE.negate()), 0));
            terms.put(i, BigInteger.ONE);
        }
        terms.put(n - 1, BigInteger.ONE.negate());
        rows.add(row(terms, 0));
        rows.add(row(Map.of(0, BigInteger.ONE.negate()), -1));
        var low = new BigInteger[n];
        var high = new BigInteger[n];
        Arrays.fill(low, BigInteger.ZERO);
        Arrays.fill(high, BigInteger.ONE);
        high[n - 1] = BigInteger.valueOf(n - 1);
        for (long cap : new long[]{64, 1024, 4096, 2_000_000}) {
            var budget = new PlanningBudget(0, cap, 4L << 20, () -> false, System::nanoTime);
            try (var search = new CountLcg(rows, low, high, budget, true).minimizeIntegerConflicts()) {
                try {
                    while (!search.step()) {}
                    check(search.counts() != null && satisfies(rows, search.counts()), "Wide witness missing");
                } catch (PlanningBudget.Exhausted cut) {
                    check(cap < 2_000_000 && !search.infeasible(), "A partial reason closed the box");
                }
            }
            check(budget.reservedBytes() == 0, "Leaked wide row");
        }
    }

    private static void trajectories() throws Exception {
        var random = new Random(202610104L);
        var journal = new CountProof.Journal(16L << 20);
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            for (int sample = 0; sample < 120; sample++) {
                int n = 6, width = 4;
                var rows = new ArrayList<ExactLinearProgram.Constraint>();
                var low = new BigInteger[n];
                var high = new BigInteger[n];
                BigInteger offset = sample % 3 == 0 ? BigInteger.ONE.shiftLeft(90).negate() : BigInteger.ZERO;
                Arrays.fill(low, offset);
                Arrays.fill(high, offset.add(BigInteger.valueOf(width - 1)));
                int[] plant = random.ints(n, 0, width).toArray();
                for (int r = 0; r < 8; r++) {
                    var terms = new LinkedHashMap<Integer, BigInteger>();
                    BigInteger rhs = BigInteger.valueOf(sample % 2 == 0 ? random.nextInt(5) : random.nextInt(9) - 8);
                    for (int i = 0; i < n; i++) {
                        int a = random.nextInt(11) - 5;
                        if (a == 0) continue;
                        terms.put(i, BigInteger.valueOf(a));
                        rhs = rhs.add(offset.multiply(BigInteger.valueOf(a)));
                        if (sample % 2 == 0) rhs = rhs.add(BigInteger.valueOf((long) plant[i] * a));
                    }
                    rows.add(new ExactLinearProgram.Constraint(terms, rhs));
                }
                Collections.shuffle(rows, random);
                boolean exists = false;
                for (int value = 0; value < 4096; value++) {
                    var point = low.clone();
                    for (int i = 0, rest = value; i < n; i++, rest /= width)
                        point[i] = point[i].add(BigInteger.valueOf(rest % width));
                    exists |= satisfies(rows, point);
                }
                var budget = new PlanningBudget(0, 4_000_000, 16L << 20, () -> false, System::nanoTime);
                try (var search = new CountLcg(rows, low, high, budget, true).minimizeIntegerConflicts()) {
                    boolean done;
                    do {
                        done = worker.submit(() -> {
                            for (int step = 0; step < 17; step++) if (search.step()) return true;
                            return false;
                        }).get();
                        if (!done) handoffs++;
                    } while (!done && !search.step());
                    check((search.counts() != null) == exists && search.infeasible() != exists, "Wrong finite-domain conclusion");
                    if (exists) check(satisfies(rows, search.counts()), "Wrong finite-domain witness");
                    check(CountProof.verify(search.certificate(), 4_000_000) == CountProof.Verdict.VERIFIED, "Invalid minimized proof");
                    if (exists) for (int code = 0; code < 4096; code++) {
                        var point = low.clone();
                        for (int i = 0, rest = code; i < n; i++, rest /= width)
                            point[i] = point[i].add(BigInteger.valueOf(rest % width));
                        if (satisfies(rows, point)) exclusions(search.certificate(), point);
                    }
                    journal.add(search.certificate());
                }
                check(budget.reservedBytes() == 0, "Thread handoff retained minimization memory");
                models++;
            }
        } finally {
            worker.shutdownNow();
        }
        var archive = Files.createTempFile("cgse-integer-minimization-", ".bin");
        try {
            journal.write(archive);
            var replay = CountProof.read(archive);
            check(replay.entries().size() == 120, "Missing integer proof archive records");
            for (var proof : replay.entries())
                check(CountProof.verify(proof, 4_000_000) == CountProof.Verdict.VERIFIED, "Integer proof archive replay failed");
        } finally {
            Files.delete(archive);
        }
    }

    private static boolean satisfies(List<ExactLinearProgram.Constraint> rows, BigInteger[] point) {
        for (var row : rows) {
            BigInteger sum = BigInteger.ZERO;
            for (var term : row.terms().entrySet()) sum = sum.add(term.getValue().multiply(point[term.getKey()]));
            if (sum.compareTo(row.upper()) > 0) return false;
        }
        return true;
    }

    private static ExactLinearProgram.Constraint row(Map<Integer, BigInteger> terms, int rhs) {
        return new ExactLinearProgram.Constraint(terms, BigInteger.valueOf(rhs));
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
